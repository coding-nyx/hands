import asyncio
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import hands_mcp as hands
from live.openai_webrtc import OpenAIRealtimeDataChannelController
from live.orchestrator import run_mcp_live_session


class FakeDataChannel:
    def __init__(self):
        self.sent = []

    def send(self, payload: str):
        self.sent.append(json.loads(payload))


class FakePhoneControl:
    def __init__(self):
        self.commands = []

    async def send_control(self, command):
        self.commands.append(command)
        return {"op": "input.ack", "cmd_id": command["cmd_id"], "exec_ms": 1.1, "display_generation": 3}


class DummyHandsClient:
    endpoint = "http://127.0.0.1:8765"
    token = "tok"
    lease_id = "lease-1"
    controller_id = "ctrl-1"
    server_fingerprint = None


class OpenAIRealtimeWebRTCTest(unittest.TestCase):
    def test_oai_events_controller_configures_tools_scales_coords_and_bridges_calls(self):
        async def scenario():
            dc = FakeDataChannel()
            phone = FakePhoneControl()
            ctrl = OpenAIRealtimeDataChannelController(
                channel=dc,
                phone=phone,
                model="gpt-6.3-astra",
                goal="Launch Settings and open Connections",
                frame_width=540,
                frame_height=960,
                source_width=1080,
                source_height=1920,
            )
            ctrl.latest_generation = 3
            ctrl.latest_frame_id = 77
            ctrl.latest_captured_ms = 1765972000888

            await ctrl.on_channel_open()
            self.assertEqual(dc.sent[0]["type"], "session.update")
            self.assertEqual(phone.commands[0]["op"], "stream.keyframe")

            await ctrl.on_event({
                "type": "response.function_call_arguments.done",
                "call_id": "call_astra_1",
                "name": "mobile_tap",
                "arguments": json.dumps({"x": 200, "y": 400}),
            })

            self.assertEqual(phone.commands[1]["op"], "input.tap")
            self.assertAlmostEqual(phone.commands[1]["x"], 400.0, places=2)
            self.assertAlmostEqual(phone.commands[1]["y"], 800.0, places=2)
            self.assertEqual(dc.sent[-2]["type"], "conversation.item.create")
            self.assertEqual(dc.sent[-2]["item"]["call_id"], "call_astra_1")
            self.assertEqual(dc.sent[-1]["type"], "response.create")

            await ctrl.on_event({
                "type": "response.function_call_arguments.done",
                "call_id": "call_astra_done",
                "name": "mobile_task_complete",
                "arguments": json.dumps({"summary": "Opened Connections"}),
            })
            self.assertEqual(ctrl.completed_summary, "Opened Connections")

        asyncio.run(scenario())

    def test_mcp_server_exposes_live_session_only_when_opted_in_and_reports_fallback(self):
        default_srv = hands.McpServer(DummyHandsClient())  # type: ignore[arg-type]
        default_srv.handle({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {
            "protocolVersion": "2025-11-25", "capabilities": {}, "clientInfo": {"name": "t", "version": "1"}
        }})
        default_srv.handle({"jsonrpc": "2.0", "method": "notifications/initialized"})
        default_tools = {t["name"] for t in default_srv.handle({"jsonrpc": "2.0", "id": 2, "method": "tools/list"})["result"]["tools"]}
        self.assertNotIn("mobile_live_session", default_tools)

        optin_srv = hands.McpServer(DummyHandsClient(), enable_live_video=True)  # type: ignore[arg-type]
        optin_srv.handle({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {
            "protocolVersion": "2025-11-25", "capabilities": {}, "clientInfo": {"name": "t", "version": "1"}
        }})
        optin_srv.handle({"jsonrpc": "2.0", "method": "notifications/initialized"})
        optin_tools = {t["name"] for t in optin_srv.handle({"jsonrpc": "2.0", "id": 2, "method": "tools/list"})["result"]["tools"]}
        self.assertIn("mobile_live_session", optin_tools)

        fallback_res = run_mcp_live_session(
            DummyHandsClient(),
            {"provider": "anthropic", "model": "claude-sonnet-4-6", "goal": "Open Settings"},
            live_enabled=True,
        )
        self.assertFalse(fallback_res["ok"])
        self.assertEqual(fallback_res["error"]["fallback"], "screenshot_turn_based")

        dry_res = run_mcp_live_session(
            DummyHandsClient(),
            {"provider": "openai", "model": "gpt-6.3-astra", "goal": "Open Settings", "dry_run": True},
            live_enabled=True,
            installed_modules={"aiortc", "av"},
        )
        self.assertTrue(dry_res["ok"])
        self.assertEqual(dry_res["result"]["capability"]["adapter"], "openai_realtime_webrtc")

    def test_generic_ws_fails_closed_without_endpoint_and_clamps_malformed_webrtc_args(self):
        import os

        old_url = os.environ.pop("HANDS_LIVE_WS_URL", None)
        try:
            res = run_mcp_live_session(
                DummyHandsClient(),
                {"provider": "generic_ws", "model": "qwen-omni-realtime", "goal": "Test"},
                live_enabled=True,
                installed_modules={"websockets"},
            )
            self.assertFalse(res["ok"])
            self.assertEqual(res["error"]["code"], "missing_live_ws_url")
            self.assertEqual(res["error"]["fallback"], "screenshot_turn_based")
        finally:
            if old_url is not None:
                os.environ["HANDS_LIVE_WS_URL"] = old_url

        async def scenario():
            dc = FakeDataChannel()
            phone = FakePhoneControl()
            ctrl = OpenAIRealtimeDataChannelController(
                channel=dc,
                phone=phone,
                model="gpt-6.3-astra",
                goal="Bounds",
                frame_width=540,
                frame_height=960,
                source_width=1080,
                source_height=1920,
            )
            await ctrl.on_event({
                "type": "response.function_call_arguments.done",
                "call_id": "bad_json",
                "name": "mobile_tap",
                "arguments": "{not-valid-json",
            })
            bad_out = json.loads(dc.sent[0]["item"]["output"])
            self.assertFalse(bad_out["ok"])
            self.assertEqual(bad_out["error"], "invalid_tool_arguments")

            await ctrl.on_event({
                "type": "response.function_call_arguments.done",
                "call_id": "clamp_1",
                "name": "mobile_tap",
                "arguments": json.dumps({"x": 9999, "y": -20}),
            })
            self.assertEqual(phone.commands[0]["x"], 1079.0)
            self.assertEqual(phone.commands[0]["y"], 0.0)

        asyncio.run(scenario())

    def test_mcp_server_catches_unexpected_live_session_exceptions(self):
        class BrokenClient(DummyHandsClient):
            def call(self, name, arguments):
                raise RuntimeError("boom-secret-internal")

        srv = hands.McpServer(BrokenClient(), enable_live_video=True)  # type: ignore[arg-type]
        srv.handle({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {
            "protocolVersion": "2025-11-25", "capabilities": {}, "clientInfo": {"name": "t", "version": "1"}
        }})
        srv.handle({"jsonrpc": "2.0", "method": "notifications/initialized"})
        reply = srv.handle({
            "jsonrpc": "2.0",
            "id": 9,
            "method": "tools/call",
            "params": {
                "name": "mobile_live_session",
                "arguments": {"provider": "gemini", "model": "gemini-2.0-flash-live-001", "goal": "Test"},
            },
        })
        self.assertIsNotNone(reply)
        assert reply is not None
        self.assertTrue(reply["result"]["isError"])
        self.assertEqual(reply["result"]["structuredContent"]["ok"], False)


if __name__ == "__main__":
    unittest.main()
