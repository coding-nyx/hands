"""Google Gemini Live API (BidiGenerateContent) continuous video + fast-control bridge."""

from __future__ import annotations

import asyncio
import base64
import json
import math
import urllib.parse
import uuid
from typing import Any, Callable

from live.protocol import TYPE_JPEG, HandsStreamFrame

GEMINI_BIDI_ENDPOINT = (
    "wss://generativelanguage.googleapis.com/ws/"
    "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
)

MOBILE_FUNCTION_DECLARATIONS: list[dict[str, Any]] = [
    {
        "name": "mobile_tap",
        "description": "Tap exact picture pixel coordinates (x, y) observed on the live mobile video stream.",
        "parameters": {
            "type": "OBJECT",
            "properties": {"x": {"type": "NUMBER"}, "y": {"type": "NUMBER"}},
            "required": ["x", "y"],
        },
    },
    {
        "name": "mobile_touch",
        "description": "Perform stateful touch phase (down, move, up, cancel) at picture coordinates (x, y).",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "phase": {"type": "STRING"},
                "x": {"type": "NUMBER"},
                "y": {"type": "NUMBER"},
            },
            "required": ["phase"],
        },
    },
    {
        "name": "mobile_swipe",
        "description": "Swipe/drag smoothly from picture coordinates (x1, y1) to (x2, y2) over duration_ms.",
        "parameters": {
            "type": "OBJECT",
            "properties": {
                "x1": {"type": "NUMBER"},
                "y1": {"type": "NUMBER"},
                "x2": {"type": "NUMBER"},
                "y2": {"type": "NUMBER"},
                "duration_ms": {"type": "INTEGER"},
            },
            "required": ["x1", "y1", "x2", "y2"],
        },
    },
    {
        "name": "mobile_scroll",
        "description": "Scroll the active mobile screen (up, down, left, right).",
        "parameters": {
            "type": "OBJECT",
            "properties": {"direction": {"type": "STRING"}},
            "required": ["direction"],
        },
    },
    {
        "name": "mobile_type",
        "description": "Type ASCII text into the focused Android input field.",
        "parameters": {
            "type": "OBJECT",
            "properties": {"text": {"type": "STRING"}},
            "required": ["text"],
        },
    },
    {
        "name": "mobile_press",
        "description": "Press an Android navigation/system key (back, enter, delete, tab, escape).",
        "parameters": {
            "type": "OBJECT",
            "properties": {"key": {"type": "STRING"}},
            "required": ["key"],
        },
    },
    {
        "name": "mobile_open_app",
        "description": "Launch an installed Android package on the target display (e.g. com.android.settings).",
        "parameters": {
            "type": "OBJECT",
            "properties": {"package": {"type": "STRING"}},
            "required": ["package"],
        },
    },
    {
        "name": "mobile_task_complete",
        "description": "Finish the live control session once the user's goal is visibly complete.",
        "parameters": {
            "type": "OBJECT",
            "properties": {"summary": {"type": "STRING"}},
            "required": ["summary"],
        },
    },
]


class GeminiLiveBridge:
    def __init__(
        self,
        *,
        model: str,
        phone: Any,
        ws: Any,
        source_width: int = 720,
        source_height: int = 1280,
        open_app_fn: Callable[[str], dict[str, Any]] | None = None,
        response_modalities: list[str] | None = None,
    ):
        self.model = model if model.startswith("models/") else f"models/{model}"
        self.phone = phone
        self.ws = ws
        self.source_width = max(1, source_width)
        self.source_height = max(1, source_height)
        self.frame_width = self.source_width
        self.frame_height = self.source_height
        self.open_app_fn = open_app_fn
        if response_modalities is not None:
            self.response_modalities = list(response_modalities)
        elif "native-audio" in self.model.lower():
            self.response_modalities = ["AUDIO"]
        else:
            self.response_modalities = ["TEXT"]
        self.latest_generation = 1
        self.latest_frame_id = 0
        self.latest_captured_ms = 0
        self.actions_executed = 0
        self.frames_sent = 0
        self.completed_summary: str | None = None
        self._setup_complete = asyncio.Event()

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

    async def send_setup(self, *, goal: str, frame_width: int, frame_height: int) -> None:
        self.frame_width = max(1, frame_width)
        self.frame_height = max(1, frame_height)
        instructions = (
            f"You are controlling an Android display streamed live at {self.frame_width}x{self.frame_height} picture pixels. "
            "Origin (0,0) is top-left. Use picture pixel coordinates for mobile_tap, mobile_touch, and mobile_swipe. "
            "Watch the live video frames continuously, verify each action visually before proceeding, never blindly "
            "repeat a NACKed action without inspecting the updated video frame, and call mobile_task_complete when done. "
            f"Current goal: {goal}"
        )
        await self.ws.send(json.dumps({
            "setup": {
                "model": self.model,
                "generationConfig": {"responseModalities": self.response_modalities},
                "systemInstruction": {"parts": [{"text": instructions}]},
                "tools": [{"functionDeclarations": MOBILE_FUNCTION_DECLARATIONS}],
            }
        }))

    async def wait_for_setup_complete(self, timeout: float = 10.0) -> bool:
        try:
            await asyncio.wait_for(self._setup_complete.wait(), timeout=timeout)
            return True
        except asyncio.TimeoutError:
            return False

    async def send_goal_turn(self, goal: str) -> None:
        await self.ws.send(json.dumps({
            "clientContent": {
                "turns": [{"role": "user", "parts": [{"text": goal}]}],
                "turnComplete": True,
            }
        }))

    async def push_phone_frame(self, frame: HandsStreamFrame) -> None:
        if frame.frame_type != TYPE_JPEG:
            return
        if frame.width > 0 and frame.height > 0:
            self.frame_width = frame.width
            self.frame_height = frame.height
        self.latest_generation = frame.display_generation
        self.latest_frame_id = frame.frame_id
        self.latest_captured_ms = frame.captured_at_ms
        self.frames_sent += 1
        b64 = base64.b64encode(frame.payload).decode("ascii")
        await self.ws.send(json.dumps({
            "realtimeInput": {
                "video": {"mimeType": "image/jpeg", "data": b64}
            }
        }))

    async def consume_server_messages(self) -> None:
        async for raw in self.ws:
            try:
                msg = json.loads(raw)
            except (ValueError, TypeError):
                continue
            if not isinstance(msg, dict):
                continue
            if "setupComplete" in msg:
                self._setup_complete.set()
                continue
            if "toolCallCancellation" in msg:
                try:
                    await self.phone.send_control({
                        "op": "input.touch",
                        "cmd_id": str(uuid.uuid4()),
                        "phase": "cancel",
                    })
                except Exception:
                    pass
                continue
            if "toolCall" in msg:
                responses = []
                for call in msg["toolCall"].get("functionCalls", []):
                    out = await self._execute_function_call(call)
                    responses.append({"id": call.get("id", ""), "name": call.get("name", ""), "response": out})
                if responses:
                    await self.ws.send(json.dumps({"toolResponse": {"functionResponses": responses}}))
                if self.completed_summary is not None:
                    break

    async def _execute_function_call(self, call: dict[str, Any]) -> dict[str, Any]:
        name = call.get("name")
        raw_args = call.get("args")
        if raw_args is None:
            args: dict[str, Any] = {}
        elif isinstance(raw_args, dict):
            args = dict(raw_args)
        else:
            return {"ok": False, "error": "invalid_tool_arguments"}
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
                return {"ok": False, "error": f"Unsupported tool: {name}"}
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
                "hint": "Action skipped due to screen state change or user interruption. Inspect the fresh video frame before acting.",
            }
        self.actions_executed += 1
        self.latest_generation = int(reply.get("display_generation", self.latest_generation))
        return {"ok": True, "observed_frame_id": self.latest_frame_id, "exec_ms": reply.get("exec_ms")}


async def run_gemini_live_session(
    *,
    api_key: str,
    model: str,
    goal: str,
    stream_client: Any,
    frame_queue: asyncio.Queue[HandsStreamFrame],
    open_app_fn: Callable[[str], dict[str, Any]] | None = None,
    max_duration_seconds: float = 90.0,
    endpoint: str = GEMINI_BIDI_ENDPOINT,
) -> dict[str, Any]:
    import websockets  # Lazy optional dependency

    ws_url = f"{endpoint}?key={urllib.parse.quote(api_key)}"
    meta = stream_client.stream_meta
    src_w = int(meta.get("source_width") or 720)
    src_h = int(meta.get("source_height") or 1280)
    frm_w = int(meta.get("width") or src_w)
    frm_h = int(meta.get("height") or src_h)

    async with websockets.connect(ws_url, max_size=8_388_608) as ws:
        bridge = GeminiLiveBridge(
            model=model,
            phone=stream_client,
            ws=ws,
            source_width=src_w,
            source_height=src_h,
            open_app_fn=open_app_fn,
        )
        await bridge.send_setup(goal=goal, frame_width=frm_w, frame_height=frm_h)

        async def pump_frames() -> None:
            await bridge.wait_for_setup_complete(timeout=min(10.0, max_duration_seconds))
            sent_initial_prompt = False
            while bridge.completed_summary is None:
                frame = await frame_queue.get()
                latest_meta = getattr(stream_client, "stream_meta", {})
                if latest_meta:
                    bridge.update_source_dimensions(
                        int(latest_meta.get("source_width") or bridge.source_width),
                        int(latest_meta.get("source_height") or bridge.source_height),
                    )
                await bridge.push_phone_frame(frame)
                if not sent_initial_prompt:
                    sent_initial_prompt = True
                    await bridge.send_goal_turn(goal)

        pump_task = asyncio.create_task(pump_frames())
        try:
            await asyncio.wait_for(bridge.consume_server_messages(), timeout=max_duration_seconds)
        except asyncio.TimeoutError:
            pass
        finally:
            pump_task.cancel()
            await asyncio.gather(pump_task, return_exceptions=True)

        return {
            "completed": bridge.completed_summary is not None,
            "summary": bridge.completed_summary or "Session reached max_duration_seconds",
            "frames_sent": bridge.frames_sent,
            "actions_executed": bridge.actions_executed,
        }
