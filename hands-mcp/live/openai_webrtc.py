"""OpenAI Realtime API / GPT-6.3 Astra WebRTC video track + oai-events DataChannel adapter."""

from __future__ import annotations

import asyncio
import fractions
import json
import math
import time
import urllib.parse
import urllib.request
import uuid
from typing import Any, Callable

from live.protocol import TYPE_H264, HandsStreamFrame

OPENAI_REALTIME_CALLS_URL = "https://api.openai.com/v1/realtime/calls"

OPENAI_REALTIME_TOOLS: list[dict[str, Any]] = [
    {
        "type": "function",
        "name": "mobile_tap",
        "description": "Tap picture pixel coordinates (x, y) observed on the live Android video track.",
        "parameters": {
            "type": "object",
            "properties": {"x": {"type": "number"}, "y": {"type": "number"}},
            "required": ["x", "y"],
        },
    },
    {
        "type": "function",
        "name": "mobile_touch",
        "description": "Stateful touch phase (down, move, up, cancel) at picture coordinates (x, y).",
        "parameters": {
            "type": "object",
            "properties": {
                "phase": {"type": "string", "enum": ["down", "move", "up", "cancel"]},
                "x": {"type": "number"},
                "y": {"type": "number"},
            },
            "required": ["phase"],
        },
    },
    {
        "type": "function",
        "name": "mobile_swipe",
        "description": "Swipe/drag smoothly from picture coordinates (x1, y1) to (x2, y2) over duration_ms.",
        "parameters": {
            "type": "object",
            "properties": {
                "x1": {"type": "number"},
                "y1": {"type": "number"},
                "x2": {"type": "number"},
                "y2": {"type": "number"},
                "duration_ms": {"type": "integer"},
            },
            "required": ["x1", "y1", "x2", "y2"],
        },
    },
    {
        "type": "function",
        "name": "mobile_scroll",
        "description": "Scroll the active mobile screen (up, down, left, right).",
        "parameters": {
            "type": "object",
            "properties": {"direction": {"type": "string", "enum": ["up", "down", "left", "right"]}},
            "required": ["direction"],
        },
    },
    {
        "type": "function",
        "name": "mobile_type",
        "description": "Type ASCII text into the focused Android input field.",
        "parameters": {
            "type": "object",
            "properties": {"text": {"type": "string"}},
            "required": ["text"],
        },
    },
    {
        "type": "function",
        "name": "mobile_press",
        "description": "Press an Android system/navigation key (back, enter, delete, tab, escape).",
        "parameters": {
            "type": "object",
            "properties": {"key": {"type": "string"}},
            "required": ["key"],
        },
    },
    {
        "type": "function",
        "name": "mobile_open_app",
        "description": "Launch an installed Android package on the target display (e.g. com.android.settings).",
        "parameters": {
            "type": "object",
            "properties": {"package": {"type": "string"}},
            "required": ["package"],
        },
    },
    {
        "type": "function",
        "name": "mobile_task_complete",
        "description": "Complete the live session when the requested mobile workflow is visibly finished.",
        "parameters": {
            "type": "object",
            "properties": {"summary": {"type": "string"}},
            "required": ["summary"],
        },
    },
]


class OpenAIRealtimeDataChannelController:
    def __init__(
        self,
        *,
        channel: Any,
        phone: Any,
        model: str,
        goal: str,
        frame_width: int = 720,
        frame_height: int = 1280,
        source_width: int = 720,
        source_height: int = 1280,
        open_app_fn: Callable[[str], dict[str, Any]] | None = None,
    ):
        self.channel = channel
        self.phone = phone
        self.model = model
        self.goal = goal
        self.frame_width = max(1, frame_width)
        self.frame_height = max(1, frame_height)
        self.source_width = max(1, source_width)
        self.source_height = max(1, source_height)
        self.open_app_fn = open_app_fn
        self.latest_generation = 1
        self.latest_frame_id = 0
        self.latest_captured_ms = 0
        self.actions_executed = 0
        self.completed_summary: str | None = None
        self._dispatch_lock = asyncio.Lock()

    def _scale_xy(self, x: Any, y: Any) -> tuple[float, float]:
        fx = float(x)
        fy = float(y)
        if not (math.isfinite(fx) and math.isfinite(fy)):
            raise ValueError("Coordinates must be finite numbers")
        sx = fx * self.source_width / max(1, self.frame_width)
        sy = fy * self.source_height / max(1, self.frame_height)
        sx = max(0.0, min(float(self.source_width - 1), sx))
        sy = max(0.0, min(float(self.source_height - 1), sy))
        return sx, sy

    def update_source_dimensions(self, width: int, height: int) -> None:
        if width > 0 and height > 0:
            self.source_width = width
            self.source_height = height

    async def on_channel_open(self) -> None:
        await self.phone.send_control({"op": "stream.keyframe", "cmd_id": str(uuid.uuid4())})
        instructions = (
            f"You are watching a live {self.frame_width}x{self.frame_height} video track of an Android device via Hands. "
            "Origin (0,0) is top-left. Use picture pixel coordinates for mobile_tap, mobile_touch, and mobile_swipe. "
            "Execute actions precisely, verify visual changes on the live stream, never blindly repeat a NACKed command "
            "without checking the updated video frame, and call mobile_task_complete when done. "
            f"Goal: {self.goal}"
        )
        self.channel.send(json.dumps({
            "type": "session.update",
            "session": {
                "model": self.model,
                "instructions": instructions,
                "tools": OPENAI_REALTIME_TOOLS,
                "tool_choice": "auto",
            },
        }))
        self.channel.send(json.dumps({
            "type": "conversation.item.create",
            "item": {
                "type": "message",
                "role": "user",
                "content": [{"type": "input_text", "text": self.goal}],
            },
        }))
        self.channel.send(json.dumps({"type": "response.create"}))

    async def on_event(self, event: dict[str, Any]) -> None:
        if event.get("type") != "response.function_call_arguments.done":
            return
        async with self._dispatch_lock:
            call_id = event.get("call_id")
            name = event.get("name")
            if not isinstance(call_id, str) or not isinstance(name, str):
                return
            try:
                raw_args = event.get("arguments")
                args = json.loads(raw_args) if isinstance(raw_args, str) and raw_args.strip() else {}
                if not isinstance(args, dict):
                    raise ValueError("Tool arguments must be a JSON object")
            except (ValueError, TypeError):
                result: dict[str, Any] = {"ok": False, "error": "invalid_tool_arguments"}
            else:
                result = await self._dispatch_tool(name, args)
            self.channel.send(json.dumps({
                "type": "conversation.item.create",
                "item": {
                    "type": "function_call_output",
                    "call_id": call_id,
                    "output": json.dumps(result, separators=(",", ":")),
                },
            }))
            if self.completed_summary is None:
                self.channel.send(json.dumps({"type": "response.create"}))

    async def _dispatch_tool(self, name: str, args: dict[str, Any]) -> dict[str, Any]:
        if name == "mobile_task_complete":
            self.completed_summary = str(args.get("summary", "Completed"))
            return {"ok": True, "completed": True, "summary": self.completed_summary}
        if name == "mobile_open_app":
            pkg = str(args.get("package", ""))
            if not pkg:
                return {"ok": False, "error": "invalid_tool_arguments"}
            if self.open_app_fn is not None:
                res = await asyncio.to_thread(self.open_app_fn, pkg)
                self.actions_executed += 1
                return res
            return {"ok": False, "error": "open_app_unavailable"}

        control_args: dict[str, Any] = {}
        try:
            if name == "mobile_tap":
                op = "input.tap"
                sx, sy = self._scale_xy(args["x"], args["y"])
                control_args = {"x": sx, "y": sy}
            elif name == "mobile_touch":
                op = "input.touch"
                phase = str(args["phase"])
                control_args = {"phase": phase}
                if phase != "cancel":
                    sx, sy = self._scale_xy(args["x"], args["y"])
                    control_args.update({"x": sx, "y": sy})
            elif name == "mobile_swipe":
                op = "input.swipe"
                x1, y1 = self._scale_xy(args["x1"], args["y1"])
                x2, y2 = self._scale_xy(args["x2"], args["y2"])
                control_args = {
                    "x1": x1,
                    "y1": y1,
                    "x2": x2,
                    "y2": y2,
                    "duration_ms": max(50, min(2000, int(args.get("duration_ms", 300)))),
                }
            elif name == "mobile_scroll":
                op = "input.scroll"
                control_args = {"direction": str(args["direction"])}
            elif name == "mobile_type":
                op = "input.type"
                control_args = {"text": str(args["text"])}
            elif name == "mobile_press":
                op = "input.press"
                control_args = {"key": str(args["key"])}
            else:
                return {"ok": False, "error": f"Unknown tool {name}"}
        except (KeyError, TypeError, ValueError):
            return {"ok": False, "error": "invalid_tool_arguments"}

        reply = await self.phone.send_control({
            "op": op,
            "cmd_id": str(uuid.uuid4()),
            "display_generation": self.latest_generation,
            "frame_captured_at_ms": self.latest_captured_ms,
            **control_args,
        })
        if reply.get("op") == "input.nack":
            self.latest_generation = int(reply.get("display_generation", self.latest_generation))
            return {
                "ok": False,
                "nack_reason": reply.get("reason"),
                "hint": "Command NACKed due to stale display state or user touch. Check the live video stream first.",
            }
        self.actions_executed += 1
        self.latest_generation = int(reply.get("display_generation", self.latest_generation))
        return {"ok": True, "observed_frame_id": self.latest_frame_id, "exec_ms": reply.get("exec_ms")}


def exchange_realtime_sdp(
    *,
    offer_sdp: str,
    api_key: str,
    model: str,
    calls_url: str = OPENAI_REALTIME_CALLS_URL,
) -> str:
    url = f"{calls_url}?model={urllib.parse.quote(model)}" if "?" not in calls_url else calls_url
    req = urllib.request.Request(
        url,
        data=offer_sdp.encode("utf-8"),
        headers={
            "Authorization": f"Bearer {api_key}",
            "Content-Type": "application/sdp",
        },
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=15.0) as resp:
        return resp.read().decode("utf-8")


async def run_openai_webrtc_session(
    *,
    api_key: str,
    model: str,
    goal: str,
    stream_client: Any,
    frame_queue: asyncio.Queue[HandsStreamFrame],
    open_app_fn: Callable[[str], dict[str, Any]] | None = None,
    max_duration_seconds: float = 90.0,
    calls_url: str = OPENAI_REALTIME_CALLS_URL,
) -> dict[str, Any]:
    from aiortc import MediaStreamTrack, RTCPeerConnection, RTCSessionDescription  # Lazy optional deps
    import av

    meta = stream_client.stream_meta
    src_w = int(meta.get("source_width") or 720)
    src_h = int(meta.get("source_height") or 1280)
    frm_w = int(meta.get("width") or src_w)
    frm_h = int(meta.get("height") or src_h)

    pc = RTCPeerConnection()
    channel = pc.createDataChannel("oai-events")
    done_event = asyncio.Event()

    controller = OpenAIRealtimeDataChannelController(
        channel=channel,
        phone=stream_client,
        model=model,
        goal=goal,
        frame_width=frm_w,
        frame_height=frm_h,
        source_width=src_w,
        source_height=src_h,
        open_app_fn=open_app_fn,
    )

    class HandsH264VideoTrack(MediaStreamTrack):
        kind = "video"

        def __init__(self) -> None:
            super().__init__()
            self._decoder = av.CodecContext.create("h264", "r")
            self._start = time.monotonic()
            self._last_keyframe_req = 0.0
            self.frames_forwarded = 0

        async def recv(self) -> Any:
            while True:
                pkt = await frame_queue.get()
                if pkt.frame_type != TYPE_H264:
                    continue
                latest_meta = getattr(stream_client, "stream_meta", {})
                if latest_meta:
                    controller.update_source_dimensions(
                        int(latest_meta.get("source_width") or controller.source_width),
                        int(latest_meta.get("source_height") or controller.source_height),
                    )
                if pkt.width > 0 and pkt.height > 0:
                    controller.frame_width = pkt.width
                    controller.frame_height = pkt.height
                controller.latest_generation = pkt.display_generation
                controller.latest_frame_id = pkt.frame_id
                controller.latest_captured_ms = pkt.captured_at_ms
                try:
                    for av_pkt in self._decoder.parse(pkt.payload):
                        decoded = self._decoder.decode(av_pkt)
                        for video_frame in decoded:
                            video_frame.pts = int((time.monotonic() - self._start) * 90_000)
                            video_frame.time_base = fractions.Fraction(1, 90_000)
                            self.frames_forwarded += 1
                            return video_frame
                except Exception:
                    now = time.monotonic()
                    if now - self._last_keyframe_req >= 1.0:
                        self._last_keyframe_req = now
                        try:
                            await stream_client.send_control({"op": "stream.keyframe", "cmd_id": str(uuid.uuid4())})
                        except Exception:
                            pass

    track = HandsH264VideoTrack()
    pc.addTrack(track)
    pending_tasks: set[asyncio.Task[Any]] = set()

    def _spawn(coro: Any) -> None:
        task = asyncio.create_task(coro)
        pending_tasks.add(task)
        task.add_done_callback(pending_tasks.discard)

    @channel.on("open")
    def _on_open() -> None:
        _spawn(controller.on_channel_open())

    @channel.on("message")
    def _on_message(message: str | bytes) -> None:
        raw = message.decode("utf-8") if isinstance(message, bytes) else message
        try:
            event = json.loads(raw)
        except ValueError:
            return
        if not isinstance(event, dict):
            return

        async def _step() -> None:
            await controller.on_event(event)
            if controller.completed_summary is not None:
                done_event.set()

        _spawn(_step())

    ice_complete = asyncio.Event()

    @pc.on("icegatheringstatechange")
    def _on_ice_gathering_state_change() -> None:
        if pc.iceGatheringState == "complete":
            ice_complete.set()

    try:
        offer = await pc.createOffer()
        await pc.setLocalDescription(offer)
        if pc.iceGatheringState != "complete":
            try:
                await asyncio.wait_for(ice_complete.wait(), timeout=3.0)
            except asyncio.TimeoutError:
                pass
        answer_sdp = await asyncio.to_thread(
            exchange_realtime_sdp,
            offer_sdp=pc.localDescription.sdp,
            api_key=api_key,
            model=model,
            calls_url=calls_url,
        )
        await pc.setRemoteDescription(RTCSessionDescription(sdp=answer_sdp, type="answer"))
        try:
            await asyncio.wait_for(done_event.wait(), timeout=max_duration_seconds)
        except asyncio.TimeoutError:
            pass
    finally:
        for t in list(pending_tasks):
            t.cancel()
        if pending_tasks:
            await asyncio.gather(*pending_tasks, return_exceptions=True)
        await pc.close()

    return {
        "completed": controller.completed_summary is not None,
        "summary": controller.completed_summary or "Session reached max_duration_seconds",
        "frames_sent": track.frames_forwarded,
        "actions_executed": controller.actions_executed,
    }
