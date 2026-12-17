import asyncio
import base64
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from live.gemini_live import GeminiLiveBridge, MOBILE_FUNCTION_DECLARATIONS
from live.protocol import FLAG_KEYFRAME, TYPE_JPEG, HandsStreamFrame


class FakePhoneControl:
    def __init__(self, reply=None):
        self.commands = []
        self.reply = reply or {"op": "input.ack", "exec_ms": 1.5, "display_generation": 2}
        self.open_apps = []

    async def send_control(self, command):
        self.commands.append(command)
        return dict(self.reply, cmd_id=command.get("cmd_id"))

    def open_app_sync(self, package_name: str):
        self.open_apps.append(package_name)
        return {"ok": True, "result": {"package": package_name}}


class FakeWebSocket:
    def __init__(self, inbound_messages):
        self.sent = []
        self._inbound = list(inbound_messages)

    async def send(self, data):
        self.sent.append(json.loads(data))

    def __aiter__(self):
        return self

    async def __anext__(self):
        if not self._inbound:
            raise StopAsyncIteration
        return json.dumps(self._inbound.pop(0))


class GeminiLiveBridgeTest(unittest.TestCase):
    def test_streams_jpeg_frames_scales_coordinates_and_handles_cancellation(self):
        async def scenario():
            phone = FakePhoneControl()
            ws = FakeWebSocket([
                {"setupComplete": {}},
                {
                    "toolCall": {
                        "functionCalls": [
                            {"id": "call_1", "name": "mobile_tap", "args": {"x": 216, "y": 384}}
                        ]
                    }
                },
                {"toolCallCancellation": {"ids": ["call_2"]}},
            ])
            bridge = GeminiLiveBridge(
                model="models/gemini-2.5-flash-native-audio-preview",
                phone=phone,
                ws=ws,
                source_width=720,
                source_height=1280,
            )
            await bridge.send_setup(goal="Open Wi-Fi settings", frame_width=432, frame_height=768)

            frame = HandsStreamFrame(TYPE_JPEG, FLAG_KEYFRAME, 432, 768, 2, 15, 1765972000111, b"\xff\xd8jpeg")
            await bridge.push_phone_frame(frame)
            await bridge.consume_server_messages()

            self.assertIn("setup", ws.sent[0])
            self.assertEqual(ws.sent[0]["setup"]["generationConfig"]["responseModalities"], ["AUDIO"])
            self.assertEqual(len(MOBILE_FUNCTION_DECLARATIONS), len(ws.sent[0]["setup"]["tools"][0]["functionDeclarations"]))
            self.assertEqual(
                ws.sent[1]["realtimeInput"]["video"]["data"],
                base64.b64encode(b"\xff\xd8jpeg").decode("ascii"),
            )
            self.assertEqual(phone.commands[0]["op"], "input.tap")
            self.assertAlmostEqual(phone.commands[0]["x"], 360.0, places=2)
            self.assertAlmostEqual(phone.commands[0]["y"], 640.0, places=2)
            self.assertEqual(phone.commands[0]["display_generation"], 2)
            self.assertEqual(ws.sent[2]["toolResponse"]["functionResponses"][0]["id"], "call_1")
            self.assertEqual(phone.commands[1]["op"], "input.touch")
            self.assertEqual(phone.commands[1]["phase"], "cancel")

        asyncio.run(scenario())

    def test_clamps_coordinates_and_handles_malformed_args_without_crashing(self):
        async def scenario():
            phone = FakePhoneControl()
            ws = FakeWebSocket([
                {"setupComplete": {}},
                {
                    "toolCall": {
                        "functionCalls": [
                            {"id": "call_clamp", "name": "mobile_tap", "args": {"x": 99999, "y": -50}},
                            {"id": "call_bad", "name": "mobile_tap", "args": {"x": "oops"}},
                        ]
                    }
                },
            ])
            bridge = GeminiLiveBridge(model="gemini-2.0-flash-live-001", phone=phone, ws=ws, source_width=720, source_height=1280)
            await bridge.send_setup(goal="Test bounds", frame_width=720, frame_height=1280)
            self.assertEqual(ws.sent[0]["setup"]["generationConfig"]["responseModalities"], ["TEXT"])
            await bridge.consume_server_messages()
            self.assertTrue(await bridge.wait_for_setup_complete(timeout=0.1))
            self.assertEqual(phone.commands[0]["x"], 719.0)
            self.assertEqual(phone.commands[0]["y"], 0.0)
            responses = ws.sent[1]["toolResponse"]["functionResponses"]
            self.assertTrue(responses[0]["response"]["ok"])
            self.assertFalse(responses[1]["response"]["ok"])
            self.assertEqual(responses[1]["response"]["error"], "invalid_tool_arguments")

        asyncio.run(scenario())

    def test_propagates_input_nack_with_fresh_frame_guidance(self):
        async def scenario():
            phone = FakePhoneControl(reply={"op": "input.nack", "reason": "stale_generation", "display_generation": 5})
            ws = FakeWebSocket([
                {
                    "toolCall": {
                        "functionCalls": [
                            {"id": "call_nack", "name": "mobile_tap", "args": {"x": 100, "y": 200}}
                        ]
                    }
                }
            ])
            bridge = GeminiLiveBridge(model="gemini-2.0-flash-live-001", phone=phone, ws=ws, source_width=720, source_height=1280)
            await bridge.consume_server_messages()
            resp = ws.sent[0]["toolResponse"]["functionResponses"][0]["response"]
            self.assertFalse(resp["ok"])
            self.assertEqual(resp["nack_reason"], "stale_generation")

        asyncio.run(scenario())


if __name__ == "__main__":
    unittest.main()
