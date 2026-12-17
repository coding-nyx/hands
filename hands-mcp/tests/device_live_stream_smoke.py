#!/usr/bin/env python3
"""Opt-in on-device live video streaming (/v1/stream) and duplex control E2E smoke test.

Verifies MCP discovery (151 default tools vs 152 with --enable-live-video), Shizuku +
Virtual Agent Screen (Display N) arming, DirectInputInjector mobile_touch phases,
GET /v1/stream security gates (401 / 403 Origin), live HLS1 JPEG + duplex control +
StreamActionFence input.nack, live HLS1 hardware H.264 Annex-B SPS/PPS/IDR keyframes,
and guaranteed disarm cleanup. Never logs tokens or contacts external LLM APIs.
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import os
from pathlib import Path
import queue
import socket
import ssl
import subprocess
import sys
import threading
import time
import urllib.parse
from typing import Any, Callable

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

import hands_mcp as hands
from live.protocol import (
    FLAG_CURSOR_COMPOSITED,
    HandsDuplexStreamClient,
    HandsStreamFrame,
    TYPE_H264,
    TYPE_JPEG,
)


class LiveSmokeFailure(Exception):
    def __init__(self, stage: str, detail: str):
        super().__init__(f"{stage}: {detail}")
        self.stage = stage
        self.detail = detail


def extract_h264_nal_types(payload: bytes) -> list[int]:
    """Extract H.264 NAL unit types (5 low bits of NAL header) from an Annex-B byte stream."""
    nal_types: list[int] = []
    n = len(payload)
    i = 0
    while i < n - 3:
        if payload[i:i + 4] == b"\x00\x00\x00\x01":
            if i + 4 < n:
                nal_types.append(payload[i + 4] & 0x1F)
            i += 4
        elif payload[i:i + 3] == b"\x00\x00\x01":
            if i + 3 < n:
                nal_types.append(payload[i + 3] & 0x1F)
            i += 3
        else:
            i += 1
    return nal_types


def sanitize_report(obj: Any, secret: str) -> Any:
    if isinstance(obj, str):
        return obj.replace(secret, "[REDACTED]") if secret else obj
    if isinstance(obj, list):
        return [sanitize_report(item, secret) for item in obj]
    if isinstance(obj, dict):
        return {k: sanitize_report(v, secret) for k, v in obj.items()}
    return obj


def _raw_http_status(
    endpoint: str,
    path: str,
    headers: dict[str, str],
    server_fingerprint: str | None = None,
    timeout: float = 8.0,
) -> int:
    parsed = urllib.parse.urlsplit(endpoint)
    host = parsed.hostname or "127.0.0.1"
    port = parsed.port or (8766 if parsed.scheme == "https" else 8765)
    raw_sock = socket.create_connection((host, port), timeout=timeout)
    sock: socket.socket = raw_sock
    try:
        if parsed.scheme == "https":
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
            ctx.minimum_version = ssl.TLSVersion.TLSv1_2
            fp = server_fingerprint.replace(":", "").replace(" ", "").lower() if server_fingerprint else None
            if fp:
                ctx.check_hostname = False
                ctx.verify_mode = ssl.CERT_NONE
            else:
                ctx.load_default_certs()
            sock = ctx.wrap_socket(raw_sock, server_hostname=host)
            if fp:
                der = sock.getpeercert(binary_form=True)
                digest = hashlib.sha256(der or b"").hexdigest().lower()
                if not der or not hmac.compare_digest(digest, fp):
                    raise ssl.SSLError("TLS pin mismatch")
        host_hdr = f"[{host}]:{port}" if ":" in host else f"{host}:{port}"
        hdr_lines = [f"GET {path} HTTP/1.1", f"Host: {host_hdr}"]
        for k, v in headers.items():
            hdr_lines.append(f"{k}: {v}")
        hdr_lines.append("Connection: close\r\n")
        sock.sendall("\r\n".join(hdr_lines).encode("ascii"))
        buf = bytearray()
        while b"\r\n" not in buf:
            chunk = sock.recv(1024)
            if not chunk:
                break
            buf.extend(chunk)
        first_line = bytes(buf).split(b"\r\n", 1)[0].decode("ascii", errors="replace")
        parts = first_line.split()
        return int(parts[1]) if len(parts) >= 2 and parts[1].isdigit() else 0
    finally:
        try:
            sock.close()
        except OSError:
            pass
        if sock is not raw_sock:
            try:
                raw_sock.close()
            except OSError:
                pass


def _stdio_discovery_check(
    endpoint: str,
    token_file: Path,
    server_fingerprint: str | None,
    enable_live: bool,
) -> tuple[list[str], dict[str, Any] | None]:
    bridge = ROOT / "hands_mcp.py"
    cmd = [sys.executable, str(bridge), "--endpoint", endpoint, "--token-file", str(token_file), "--timeout", "15"]
    if server_fingerprint:
        cmd.extend(["--server-fingerprint", server_fingerprint])
    if enable_live:
        cmd.append("--enable-live-video")
    env = {k: v for k, v in os.environ.items() if k != "HANDS_LIVE_VIDEO"}
    env["PYTHONDONTWRITEBYTECODE"] = "1"
    proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=env)
    try:
        assert proc.stdin is not None and proc.stdout is not None
        reqs = [
            {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {
                "protocolVersion": "2025-11-25", "capabilities": {}, "clientInfo": {"name": "live-smoke", "version": "1.0"}
            }},
            {"jsonrpc": "2.0", "method": "notifications/initialized"},
            {"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}},
        ]
        if enable_live:
            reqs.append({
                "jsonrpc": "2.0",
                "id": 3,
                "method": "tools/call",
                "params": {
                    "name": "mobile_live_session",
                    "arguments": {"provider": "anthropic", "model": "claude-sonnet-4-6", "goal": "Check fallback"},
                },
            })
        for r in reqs:
            proc.stdin.write(json.dumps(r, separators=(",", ":")).encode("utf-8") + b"\n")
        proc.stdin.flush()
        proc.stdin.close()

        replies: dict[int, Any] = {}
        for raw in proc.stdout:
            msg = json.loads(raw.decode("utf-8"))
            if isinstance(msg.get("id"), int):
                replies[msg["id"]] = msg
        tools = [t["name"] for t in replies[2]["result"]["tools"]]
        fallback = replies[3]["result"].get("structuredContent") if enable_live and 3 in replies else None
        return tools, fallback
    finally:
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
        if proc.stdout:
            proc.stdout.close()
        if proc.stderr:
            proc.stderr.close()


def run_live_smoke(
    *,
    endpoint: str,
    token_file: Path,
    server_fingerprint: str | None,
    artifacts_dir: Path,
) -> dict[str, Any]:
    artifacts_dir.mkdir(parents=True, exist_ok=True)
    token = hands.read_token(str(token_file))
    report: dict[str, Any] = {
        "ok": False,
        "endpoint": endpoint,
        "checks": [],
        "metrics": {},
        "artifacts": {},
    }

    def check(name: str, fn: Callable[[], dict[str, Any] | None]) -> dict[str, Any]:
        t0 = time.monotonic()
        details = fn() or {}
        elapsed_ms = round((time.monotonic() - t0) * 1000, 1)
        entry = {"name": name, "ok": True, "duration_ms": elapsed_ms, **details}
        report["checks"].append(entry)
        return details

    # Stage 1: MCP stdio discovery (default vs opt-in --enable-live-video)
    def stage_mcp_discovery() -> dict[str, Any]:
        default_tools, _ = _stdio_discovery_check(endpoint, token_file, server_fingerprint, enable_live=False)
        if len(default_tools) != 151 or "mobile_live_session" in default_tools:
            raise LiveSmokeFailure("mcp_discovery", f"Expected 151 default tools without mobile_live_session, got {len(default_tools)}")
        for expected in ("mobile_touch", "mobile_stream_status", "mobile_stream_start", "mobile_stream_stop"):
            if expected not in default_tools:
                raise LiveSmokeFailure("mcp_discovery", f"Missing {expected} in default catalog")
        live_tools, fallback = _stdio_discovery_check(endpoint, token_file, server_fingerprint, enable_live=True)
        if len(live_tools) != 152 or "mobile_live_session" not in live_tools:
            raise LiveSmokeFailure("mcp_discovery", f"Expected 152 opt-in tools with mobile_live_session, got {len(live_tools)}")
        if (
            not isinstance(fallback, dict)
            or fallback.get("ok") is not False
            or fallback.get("error", {}).get("fallback") != "screenshot_turn_based"
        ):
            raise LiveSmokeFailure(
                "mcp_discovery",
                f"Non-video model did not return fallback='screenshot_turn_based': {fallback}",
            )
        return {"default_tools": len(default_tools), "opt_in_tools": len(live_tools)}

    check("mcp_discovery_and_opt_in_gate", stage_mcp_discovery)

    client = hands.HandsClient(endpoint, token, timeout=30.0, server_fingerprint=server_fingerprint)
    lease_used: str | None = None
    controller_used = client.controller_id
    try:
        # Stage 2: Shizuku + Virtual Agent Screen (Display N) arming & Settings launch
        def stage_arm_and_agent_screen() -> dict[str, Any]:
            nonlocal lease_used
            st = client.call("mobile_status", {})
            if st.get("ok") is not True:
                raise LiveSmokeFailure("status", f"mobile_status failed: {st.get('error')}")
            shz = client.call("mobile_shizuku_connect", {})
            if shz.get("ok") is not True or not shz["result"].get("bound"):
                raise LiveSmokeFailure("shizuku", f"Shizuku not bound: {shz}")
            arm = client.call("mobile_arm", {"duration_seconds": 300})
            if arm.get("ok") is not True:
                raise LiveSmokeFailure("arm", f"mobile_arm refused: {arm.get('error')}")
            lease_used = client.lease_id
            opened = client.call("mobile_open_app", {"package": "com.android.settings", "target": "agent"})
            if opened.get("ok") is not True:
                raise LiveSmokeFailure("open_app", f"mobile_open_app on agent failed: {opened.get('error')}")
            disp_id = opened["result"].get("display_id", -1)
            if not isinstance(disp_id, int) or disp_id <= 0:
                raise LiveSmokeFailure("open_app", f"Expected virtual display_id > 0, got {disp_id}")
            time.sleep(0.8)
            snap = client.call("mobile_snapshot", {"target": "agent"})
            if snap.get("ok") is not True:
                raise LiveSmokeFailure("snapshot", f"mobile_snapshot on agent failed: {snap.get('error')}")
            return {
                "display_id": disp_id,
                "foreground_app": snap["result"].get("app"),
                "node_count": len(snap["result"].get("nodes", [])),
                "display_size": snap["result"].get("size"),
            }

        agent_info = check("shizuku_and_virtual_agent_screen", stage_arm_and_agent_screen)
        disp_size = agent_info.get("display_size") or {"w": 720, "h": 1280}
        mid_x = int(disp_size.get("w", 720)) // 2
        mid_y = int(disp_size.get("h", 1280)) // 2

        # Stage 3: DirectInputInjector mobile_touch phases via MCP
        def stage_mobile_touch() -> dict[str, Any]:
            for phase, coords in (
                ("down", {"x": mid_x, "y": int(mid_y * 1.25)}),
                ("move", {"x": mid_x, "y": int(mid_y * 0.95)}),
                ("up", {"x": mid_x, "y": int(mid_y * 0.95)}),
                ("cancel", {}),
            ):
                res = client.call("mobile_touch", {"phase": phase, **coords})
                if res.get("ok") is not True:
                    raise LiveSmokeFailure("mobile_touch", f"phase={phase} failed: {res.get('error')}")
            return {"phases_verified": ["down", "move", "up", "cancel"]}

        check("direct_input_injector_mobile_touch", stage_mobile_touch)

        # Stage 4: /v1/stream HTTP security gates (401 unauthenticated, 403 browser Origin)
        def stage_stream_http_gates() -> dict[str, Any]:
            code_no_auth = _raw_http_status(endpoint, "/v1/stream?codec=jpeg", {}, server_fingerprint)
            code_origin = _raw_http_status(
                endpoint,
                "/v1/stream?codec=jpeg",
                {"Authorization": f"Bearer {token}", "Origin": "https://attacker.example"},
                server_fingerprint,
            )
            if code_no_auth != 401:
                raise LiveSmokeFailure("http_gates", f"Expected 401 without Bearer, got {code_no_auth}")
            if code_origin != 403:
                raise LiveSmokeFailure("http_gates", f"Expected 403 with browser Origin, got {code_origin}")
            return {"unauthenticated_status": code_no_auth, "origin_header_status": code_origin}

        check("stream_http_security_gates", stage_stream_http_gates)

        # Stage 5: Live HLS1 JPEG stream + duplex control + cursor reticle + StreamActionFence nack
        def stage_jpeg_stream_and_duplex() -> dict[str, Any]:
            assert lease_used is not None
            prep = client.call("mobile_stream_start", {
                "codec": "jpeg",
                "max_edge": 768,
                "fps": 6,
                "jpeg_quality": 75,
                "composite_cursor": True,
                "dedupe_static_frames": True,
            })
            if prep.get("ok") is not True:
                raise LiveSmokeFailure("jpeg_stream", f"mobile_stream_start failed: {prep.get('error')}")

            frames: queue.Queue[HandsStreamFrame] = queue.Queue()
            events: queue.Queue[dict[str, Any]] = queue.Queue()
            stream = HandsDuplexStreamClient(
                endpoint=endpoint,
                token=token,
                lease_id=lease_used,
                controller_id=controller_used,
                codec="jpeg",
                fps=6,
                max_edge=768,
                server_fingerprint=server_fingerprint,
                on_frame=frames.put,
                on_event=events.put,
            )
            stream.connect(timeout=10.0)
            try:
                # Wait for stream.meta and initial JPEG frame
                first_frame = frames.get(timeout=8.0)
                if first_frame.frame_type != TYPE_JPEG or not first_frame.payload.startswith(b"\xff\xd8"):
                    raise LiveSmokeFailure("jpeg_stream", "First frame was not a valid SOI JPEG")
                initial_path = artifacts_dir / "jpeg_initial.jpg"
                initial_path.write_bytes(first_frame.payload)
                report["artifacts"]["jpeg_initial"] = str(initial_path)

                t_ping = time.monotonic()
                pong = stream.send_control_sync({"op": "stream.ping"}, timeout=5.0)
                ping_rtt_ms = round((time.monotonic() - t_ping) * 1000, 2)
                if pong.get("op") != "stream.pong":
                    raise LiveSmokeFailure("jpeg_stream", f"Unexpected ping reply: {pong}")

                gen = first_frame.display_generation
                now_ms = int(time.time() * 1000)

                # Duplex swipe to scroll Settings & composite cursor reticle
                swipe_ack = stream.send_control_sync({
                    "op": "input.swipe",
                    "x1": mid_x,
                    "y1": int(disp_size.get("h", 1280) * 0.78),
                    "x2": mid_x,
                    "y2": int(disp_size.get("h", 1280) * 0.25),
                    "duration_ms": 260,
                    "display_generation": gen,
                }, timeout=6.0)
                if swipe_ack.get("op") != "input.ack":
                    raise LiveSmokeFailure("jpeg_stream", f"Duplex swipe nacked: {swipe_ack}")

                # Duplex stateful touch sequence over /v1/stream
                touch_exec_ms: list[float] = []
                for phase, ty in (("down", int(mid_y * 1.1)), ("move", int(mid_y * 0.9)), ("up", int(mid_y * 0.9))):
                    ack = stream.send_control_sync({
                        "op": "input.touch",
                        "phase": phase,
                        "x": mid_x,
                        "y": ty,
                        "display_generation": gen,
                    }, timeout=5.0)
                    if ack.get("op") != "input.ack":
                        raise LiveSmokeFailure("jpeg_stream", f"Duplex touch {phase} nacked: {ack}")
                    touch_exec_ms.append(round(float(ack.get("exec_ms", 0.0)), 2))

                # Collect post-scroll frame with cursor composited
                post_frame: HandsStreamFrame | None = None
                deadline = time.monotonic() + 6.0
                while time.monotonic() < deadline:
                    try:
                        cand = frames.get(timeout=1.5)
                    except queue.Empty:
                        continue
                    if cand.frame_type == TYPE_JPEG and (cand.flags & FLAG_CURSOR_COMPOSITED):
                        post_frame = cand
                        if hashlib.sha256(cand.payload).hexdigest() != hashlib.sha256(first_frame.payload).hexdigest():
                            break
                if post_frame is None:
                    raise LiveSmokeFailure("jpeg_stream", "Did not receive post-input JPEG frame with composited cursor flag")
                after_path = artifacts_dir / "jpeg_after_scroll.jpg"
                after_path.write_bytes(post_frame.payload)
                report["artifacts"]["jpeg_after_scroll"] = str(after_path)

                # StreamActionFence fail-closed checks (stale_generation & stale_frame)
                stale_gen_nack = stream.send_control_sync({
                    "op": "input.tap",
                    "x": mid_x,
                    "y": mid_y,
                    "display_generation": gen + 999,
                }, timeout=5.0)
                if stale_gen_nack.get("op") != "input.nack" or stale_gen_nack.get("reason") != "stale_generation":
                    raise LiveSmokeFailure("action_fence", f"Expected stale_generation nack, got {stale_gen_nack}")

                stale_age_nack = stream.send_control_sync({
                    "op": "input.tap",
                    "x": mid_x,
                    "y": mid_y,
                    "display_generation": gen,
                    "frame_captured_at_ms": now_ms - 20_000,
                    "max_frame_age_ms": 2_000,
                }, timeout=5.0)
                if stale_age_nack.get("op") != "input.nack" or stale_age_nack.get("reason") != "stale_frame":
                    raise LiveSmokeFailure("action_fence", f"Expected stale_frame nack, got {stale_age_nack}")

                metrics = {
                    "jpeg_width": first_frame.width,
                    "jpeg_height": first_frame.height,
                    "jpeg_initial_bytes": len(first_frame.payload),
                    "jpeg_after_scroll_bytes": len(post_frame.payload),
                    "ping_rtt_ms": ping_rtt_ms,
                    "swipe_exec_ms": round(float(swipe_ack.get("exec_ms", 0.0)), 2),
                    "touch_phases_exec_ms": touch_exec_ms,
                }
                report["metrics"]["jpeg"] = metrics
                return metrics
            finally:
                stream.close()

        check("live_hls1_jpeg_stream_duplex_and_fence", stage_jpeg_stream_and_duplex)

        # Stage 6: Live HLS1 hardware H.264 Annex-B stream + SPS/PPS/IDR + forced keyframe
        def stage_h264_stream() -> dict[str, Any]:
            assert lease_used is not None
            frames: queue.Queue[HandsStreamFrame] = queue.Queue()
            stream = HandsDuplexStreamClient(
                endpoint=endpoint,
                token=token,
                lease_id=lease_used,
                controller_id=controller_used,
                codec="h264",
                fps=10,
                max_edge=768,
                bitrate_kbps=1500,
                server_fingerprint=server_fingerprint,
                on_frame=frames.put,
            )
            stream.connect(timeout=10.0)
            try:
                keyframe: HandsStreamFrame | None = None
                deadline = time.monotonic() + 8.0
                while time.monotonic() < deadline:
                    try:
                        pkt = frames.get(timeout=2.0)
                    except queue.Empty:
                        continue
                    if pkt.frame_type == TYPE_H264 and pkt.is_keyframe:
                        keyframe = pkt
                        break
                if keyframe is None:
                    raise LiveSmokeFailure("h264_stream", "Did not receive initial H.264 IDR keyframe")
                nals = extract_h264_nal_types(keyframe.payload)
                if not ({7, 8, 5} <= set(nals)):
                    raise LiveSmokeFailure("h264_stream", f"Expected SPS(7), PPS(8), IDR(5) in keyframe NALs, got {nals}")
                h264_path = artifacts_dir / "h264_initial_keyframe.h264"
                h264_path.write_bytes(keyframe.payload)
                report["artifacts"]["h264_keyframe"] = str(h264_path)

                # Request explicit sync frame & trigger scroll to observe follow-up frames
                kf_ack = stream.send_control_sync({"op": "stream.keyframe"}, timeout=5.0)
                if kf_ack.get("op") != "stream.keyframe_ack":
                    raise LiveSmokeFailure("h264_stream", f"Expected stream.keyframe_ack, got {kf_ack}")
                scroll_ack = stream.send_control_sync({
                    "op": "input.scroll",
                    "direction": "down",
                    "display_generation": keyframe.display_generation,
                }, timeout=6.0)
                if scroll_ack.get("op") != "input.ack":
                    raise LiveSmokeFailure("h264_stream", f"H.264 duplex scroll nacked: {scroll_ack}")

                total_h264_packets = 1
                forced_idr_seen = False
                end_wait = time.monotonic() + 3.0
                while time.monotonic() < end_wait:
                    try:
                        pkt = frames.get(timeout=0.8)
                    except queue.Empty:
                        break
                    if pkt.frame_type == TYPE_H264:
                        total_h264_packets += 1
                        if pkt.is_keyframe and 5 in extract_h264_nal_types(pkt.payload):
                            forced_idr_seen = True
                        if total_h264_packets >= 4 and forced_idr_seen:
                            break
                if not forced_idr_seen:
                    raise LiveSmokeFailure("h264_stream", "Forced stream.keyframe did not emit a subsequent IDR keyframe")

                metrics = {
                    "h264_width": keyframe.width,
                    "h264_height": keyframe.height,
                    "initial_keyframe_bytes": len(keyframe.payload),
                    "initial_nal_types": nals,
                    "packets_sampled": total_h264_packets,
                    "forced_idr_verified": forced_idr_seen,
                }
                report["metrics"]["h264"] = metrics
                return metrics
            finally:
                stream.close()

        check("live_hls1_hardware_h264_stream", stage_h264_stream)
    finally:
        try:
            client.call("mobile_stream_stop", {})
        except Exception:
            pass
        try:
            client.call("mobile_disarm", {})
        except Exception:
            pass
        client.close()

    # Stage 7: Verify post-disarm virtual display teardown & /v1/stream lease rejection
    verify_client = hands.HandsClient(endpoint, token, timeout=15.0, server_fingerprint=server_fingerprint)
    try:
        def stage_post_disarm() -> dict[str, Any]:
            st = verify_client.call("mobile_status", {})
            if st.get("ok") is not True:
                raise LiveSmokeFailure("teardown", f"post-disarm status failed: {st}")
            if st["result"].get("armed") is not False:
                raise LiveSmokeFailure("teardown", f"Device remained armed after mobile_disarm: {st['result']}")
            rejected_code = _raw_http_status(
                endpoint,
                f"/v1/stream?lease_id={urllib.parse.quote(lease_used or 'expired')}&controller_id={urllib.parse.quote(controller_used)}&codec=jpeg",
                {"Authorization": f"Bearer {token}"},
                server_fingerprint,
            )
            if rejected_code != 403:
                raise LiveSmokeFailure("teardown", f"Expected 403 for disarmed lease on /v1/stream, got {rejected_code}")
            return {"armed": False, "disarmed_stream_status": rejected_code}

        check("clean_disarm_and_lease_revocation", stage_post_disarm)
    finally:
        verify_client.close()

    report["ok"] = True
    cleaned = sanitize_report(report, token)
    (artifacts_dir / "live_smoke_report.json").write_text(json.dumps(cleaned, indent=2) + "\n", encoding="utf-8")
    return cleaned


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--endpoint", default="http://127.0.0.1:8765")
    parser.add_argument("--token-file", required=True)
    parser.add_argument("--server-fingerprint", default=None)
    parser.add_argument("--artifacts-dir", required=True)
    args = parser.parse_args(argv)
    try:
        summary = run_live_smoke(
            endpoint=args.endpoint,
            token_file=Path(args.token_file).expanduser(),
            server_fingerprint=args.server_fingerprint,
            artifacts_dir=Path(args.artifacts_dir).expanduser(),
        )
        print(json.dumps(summary, indent=2))
        return 0
    except LiveSmokeFailure as exc:
        print(json.dumps({"ok": False, "stage": exc.stage, "detail": exc.detail}, indent=2), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
