"""Live video streaming session orchestrator and standalone CLI for Hands."""

from __future__ import annotations

import argparse
import asyncio
import json
import os
from pathlib import Path
import sys
from typing import Any

from live.capabilities import CapabilityResolution, resolve_live_capability
from live.gemini_live import run_gemini_live_session
from live.openai_webrtc import run_openai_webrtc_session
from live.protocol import HandsDuplexStreamClient, HandsStreamFrame


def _resolve_provider_api_key(provider: str) -> str | None:
    norm = provider.strip().lower()
    if norm in {"openai", "azure_openai"}:
        return os.environ.get("OPENAI_API_KEY")
    if norm in {"gemini", "google", "vertex_ai"}:
        return os.environ.get("GEMINI_API_KEY") or os.environ.get("GOOGLE_API_KEY")
    return os.environ.get("HANDS_LIVE_API_KEY") or os.environ.get("OPENAI_API_KEY")


def run_mcp_live_session(
    client: Any,
    arguments: dict[str, Any],
    *,
    live_enabled: bool,
    installed_modules: set[str] | None = None,
) -> dict[str, Any]:
    provider = str(arguments["provider"])
    model = str(arguments["model"])
    goal = str(arguments["goal"])
    dry_run = bool(arguments.get("dry_run", False))
    max_duration = float(arguments.get("max_duration_seconds", 90))

    cap: CapabilityResolution = resolve_live_capability(
        provider,
        model,
        live_enabled=live_enabled,
        installed_modules=installed_modules,
    )
    if not cap.live_active:
        return {
            "ok": False,
            "error": {
                "code": cap.reason,
                "message": f"Live video streaming is unavailable for {provider}/{model} ({cap.reason}).",
                "fallback": cap.mode,
                "hint": "Use turn-based mobile_snapshot / mobile_screenshot + mobile_click / mobile_swipe instead.",
            },
        }

    if dry_run:
        return {"ok": True, "result": {"dry_run": True, "capability": cap.to_dict()}}

    lease_id = getattr(client, "lease_id", None)
    if not lease_id:
        return {
            "ok": False,
            "error": {
                "code": "disarmed",
                "message": "Acquire a controller lease with mobile_arm before starting a live video session.",
            },
        }

    if cap.adapter == "generic_ws_jpeg" and not os.environ.get("HANDS_LIVE_WS_URL"):
        return {
            "ok": False,
            "error": {
                "code": "missing_live_ws_url",
                "message": "Set HANDS_LIVE_WS_URL to a Bidi-compatible WebSocket endpoint for generic_ws live mode.",
                "fallback": "screenshot_turn_based",
            },
        }

    api_key = _resolve_provider_api_key(provider)
    if not api_key:
        return {
            "ok": False,
            "error": {
                "code": "missing_provider_credentials",
                "message": f"Set the provider API key environment variable for '{provider}' before running live mode.",
                "fallback": "screenshot_turn_based",
            },
        }

    try:
        return asyncio.run(
            _execute_live_session(
                client=client,
                cap=cap,
                api_key=api_key,
                goal=goal,
                max_duration_seconds=max_duration,
            )
        )
    except Exception as exc:
        msg = str(exc) or exc.__class__.__name__
        if api_key and api_key in msg:
            msg = msg.replace(api_key, "[REDACTED]")
        return {
            "ok": False,
            "error": {
                "code": "live_session_failed",
                "message": f"Live video session ended with error: {msg}",
                "fallback": "screenshot_turn_based",
            },
        }


async def _execute_live_session(
    *,
    client: Any,
    cap: CapabilityResolution,
    api_key: str,
    goal: str,
    max_duration_seconds: float,
) -> dict[str, Any]:
    assert cap.phone_codec is not None
    loop = asyncio.get_running_loop()
    frame_queue: asyncio.Queue[HandsStreamFrame] = asyncio.Queue(maxsize=4)

    def _on_frame(frame: HandsStreamFrame) -> None:
        def _enqueue() -> None:
            if frame_queue.full():
                try:
                    frame_queue.get_nowait()
                except asyncio.QueueEmpty:
                    pass
            frame_queue.put_nowait(frame)

        try:
            loop.call_soon_threadsafe(_enqueue)
        except RuntimeError:
            pass

    # Prepare stream parameters on the phone first
    prepared = await asyncio.to_thread(
        client.call,
        "mobile_stream_start",
        {
            "codec": cap.phone_codec,
            "fps": cap.recommended_fps,
            "max_edge": cap.max_edge,
            **({"bitrate_kbps": cap.bitrate_kbps} if cap.bitrate_kbps > 0 else {}),
        },
    )
    if isinstance(prepared, dict) and prepared.get("ok") is False:
        return prepared

    if callable(getattr(client, "open_stream", None)):
        stream = client.open_stream(
            codec=cap.phone_codec,
            fps=cap.recommended_fps,
            max_edge=cap.max_edge,
            bitrate_kbps=max(128, cap.bitrate_kbps or 1500),
            on_frame=_on_frame,
        )
    else:
        stream = HandsDuplexStreamClient(
            endpoint=client.endpoint,
            token=getattr(client, "_token", None) or getattr(client, "token", ""),
            lease_id=client.lease_id,
            controller_id=client.controller_id,
            codec=cap.phone_codec,
            fps=cap.recommended_fps,
            max_edge=cap.max_edge,
            bitrate_kbps=max(128, cap.bitrate_kbps or 1500),
            server_fingerprint=getattr(client, "server_fingerprint", None),
            on_frame=_on_frame,
        )

    try:
        await asyncio.to_thread(stream.connect)
        await asyncio.to_thread(stream.wait_for_meta, 3.0)

        def _open_app(pkg: str) -> dict[str, Any]:
            return client.call("mobile_open_app", {"package": pkg})

        if cap.adapter == "openai_realtime_webrtc":
            outcome = await run_openai_webrtc_session(
                api_key=api_key,
                model=cap.model,
                goal=goal,
                stream_client=stream,
                frame_queue=frame_queue,
                open_app_fn=_open_app,
                max_duration_seconds=max_duration_seconds,
            )
        elif cap.adapter == "gemini_live_ws":
            endpoint_override = os.environ.get("HANDS_LIVE_WS_URL")
            kwargs: dict[str, Any] = {}
            if endpoint_override:
                kwargs["endpoint"] = endpoint_override
            outcome = await run_gemini_live_session(
                api_key=api_key,
                model=cap.model,
                goal=goal,
                stream_client=stream,
                frame_queue=frame_queue,
                open_app_fn=_open_app,
                max_duration_seconds=max_duration_seconds,
                **kwargs,
            )
        elif cap.adapter == "generic_ws_jpeg":
            endpoint_override = os.environ.get("HANDS_LIVE_WS_URL")
            if not endpoint_override:
                return {
                    "ok": False,
                    "error": {
                        "code": "missing_live_ws_url",
                        "message": "Set HANDS_LIVE_WS_URL for generic_ws_jpeg.",
                        "fallback": "screenshot_turn_based",
                    },
                }
            outcome = await run_gemini_live_session(
                api_key=api_key,
                model=cap.model,
                goal=goal,
                stream_client=stream,
                frame_queue=frame_queue,
                open_app_fn=_open_app,
                max_duration_seconds=max_duration_seconds,
                endpoint=endpoint_override,
            )
        else:
            return {"ok": False, "error": {"code": "unsupported_adapter", "message": f"Unknown adapter {cap.adapter}"}}

        return {"ok": True, "result": {"capability": cap.to_dict(), **outcome}}
    finally:
        stream.close()
        try:
            await asyncio.to_thread(client.call, "mobile_stream_stop", {})
        except Exception:
            pass


def main(argv: list[str] | None = None) -> int:
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    import hands_mcp as hands

    parser = argparse.ArgumentParser(description="Run an optional Hands live video control session.")
    parser.add_argument("--endpoint", default="http://127.0.0.1:8765")
    parser.add_argument("--token-file", help="Path to Hands pairing token file (or HANDS_TOKEN)")
    parser.add_argument("--server-fingerprint", help="Phone SHA-256 TLS certificate fingerprint")
    parser.add_argument("--provider", required=True, help="Model provider (openai, gemini, generic_ws)")
    parser.add_argument("--model", required=True, help="Video-native model ID (e.g. gpt-6.3-astra, gemini-2.5-flash-native-audio-preview)")
    parser.add_argument("--goal", required=True, help="Mobile automation goal to accomplish live")
    parser.add_argument("--max-duration", type=int, default=90)
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args(argv)

    token = hands.read_token(args.token_file)
    client = hands.HandsClient(args.endpoint, token, server_fingerprint=args.server_fingerprint)
    try:
        if not args.dry_run:
            arm = client.call("mobile_arm", {})
            if not arm.get("ok"):
                print(json.dumps(arm, indent=2), file=sys.stderr)
                return 1
        out = run_mcp_live_session(
            client,
            {
                "provider": args.provider,
                "model": args.model,
                "goal": args.goal,
                "max_duration_seconds": args.max_duration,
                "dry_run": args.dry_run,
            },
            live_enabled=True,
        )
        print(json.dumps(out, indent=2))
        return 0 if out.get("ok") else 1
    finally:
        client.close()


if __name__ == "__main__":
    raise SystemExit(main())
