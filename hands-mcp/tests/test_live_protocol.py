import io
import json
from pathlib import Path
import socket
import sys
import threading
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from live.protocol import (
    FLAG_CURSOR_COMPOSITED,
    FLAG_KEYFRAME,
    HEADER_STRUCT,
    STREAM_MAGIC,
    TYPE_EVENT,
    TYPE_H264,
    TYPE_JPEG,
    HandsDuplexStreamClient,
    HandsStreamFrame,
    encode_control_line,
    pack_stream_frame,
    read_stream_frame,
    verify_stream_magic,
)


class LiveProtocolTest(unittest.TestCase):
    def test_parses_hls1_magic_and_30_byte_binary_frames(self):
        payload = b"\xff\xd8\xff\xe0mock-jpeg"
        raw = io.BytesIO(
            STREAM_MAGIC
            + HEADER_STRUCT.pack(
                TYPE_JPEG,
                FLAG_KEYFRAME | FLAG_CURSOR_COMPOSITED,
                720,
                1280,
                4,
                99,
                1765972000555,
                len(payload),
            )
            + payload
        )
        verify_stream_magic(raw)
        frame = read_stream_frame(raw)
        self.assertIsNotNone(frame)
        assert frame is not None
        self.assertEqual(frame.frame_type, TYPE_JPEG)
        self.assertTrue(frame.is_keyframe)
        self.assertTrue(frame.cursor_composited)
        self.assertEqual((frame.width, frame.height), (720, 1280))
        self.assertEqual(frame.display_generation, 4)
        self.assertEqual(frame.frame_id, 99)
        self.assertEqual(frame.payload, payload)

    def test_decodes_server_ack_and_nack_event_frames(self):
        event_bytes = json.dumps({"op": "input.nack", "cmd_id": "c1", "reason": "stale_generation"}).encode("utf-8")
        raw = io.BytesIO(pack_stream_frame(TYPE_EVENT, 0, 0, 0, 5, 100, 1765972000999, event_bytes))
        frame = read_stream_frame(raw)
        assert frame is not None
        self.assertEqual(frame.as_event()["reason"], "stale_generation")

    def test_encodes_compact_single_line_control_json(self):
        line = encode_control_line({"op": "input.tap", "cmd_id": "c2", "x": 300, "y": 500, "display_generation": 4})
        self.assertTrue(line.endswith(b"\n"))
        self.assertNotIn(b"\n", line[:-1])
        self.assertEqual(json.loads(line.decode("utf-8"))["op"], "input.tap")

    def test_duplex_client_receives_frames_and_correlates_control_acks_over_socket(self):
        received_frames: list[HandsStreamFrame] = []
        server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server.bind(("127.0.0.1", 0))
        server.listen(1)
        port = server.getsockname()[1]

        def fake_phone():
            conn, _ = server.accept()
            with conn:
                req = b""
                while b"\r\n\r\n" not in req:
                    req += conn.recv(4096)
                self.assertIn(b"GET /v1/stream?", req)
                self.assertIn(b"Authorization: Bearer tok-123\r\n", req)
                conn.sendall(
                    b"HTTP/1.1 200 OK\r\nContent-Type: application/vnd.hands.stream-v1\r\n\r\n"
                    + STREAM_MAGIC
                    + pack_stream_frame(
                        TYPE_EVENT, 0, 0, 0, 2, 0, 999,
                        json.dumps({"op": "stream.meta", "source_width": 1080, "source_height": 2340, "width": 496, "height": 1080}).encode("utf-8"),
                    )
                    + pack_stream_frame(TYPE_H264, FLAG_KEYFRAME, 496, 1080, 2, 1, 1000, b"\x00\x00\x00\x01\x65")
                )
                line = conn.makefile("rb").readline()
                cmd = json.loads(line.decode("utf-8"))
                ack = json.dumps({"op": "input.ack", "cmd_id": cmd["cmd_id"], "exec_ms": 1.2, "display_generation": 2}).encode("utf-8")
                conn.sendall(pack_stream_frame(TYPE_EVENT, 0, 0, 0, 2, 0, 1005, ack))

        worker = threading.Thread(target=fake_phone, daemon=True)
        worker.start()
        try:
            client = HandsDuplexStreamClient(
                endpoint=f"http://127.0.0.1:{port}",
                token="tok-123",
                lease_id="lease-abc",
                controller_id="ctrl-1",
                codec="h264",
                fps=10,
                max_edge=1080,
                on_frame=received_frames.append,
            )
            client.connect()
            try:
                meta = client.wait_for_meta(timeout=3.0)
                self.assertEqual(meta.get("source_width"), 1080)
                self.assertEqual(meta.get("source_height"), 2340)
                reply = client.send_control_sync({"op": "input.tap", "x": 120, "y": 240, "display_generation": 2}, timeout=3.0)
                self.assertEqual(reply["op"], "input.ack")
                self.assertEqual(len(received_frames), 1)
                self.assertEqual(received_frames[0].frame_type, TYPE_H264)
            finally:
                client.close()
        finally:
            server.close()
            worker.join(timeout=2.0)

    def test_rejects_non_loopback_http_and_invalid_fingerprint(self):
        with self.assertRaises(ValueError):
            HandsDuplexStreamClient(
                endpoint="http://192.168.1.50:8765",
                token="tok",
                lease_id="l1",
                controller_id="c1",
            )
        with self.assertRaises(ValueError):
            HandsDuplexStreamClient(
                endpoint="https://192.168.1.50:8766",
                token="tok",
                lease_id="l1",
                controller_id="c1",
                server_fingerprint="not-a-sha256",
            )

    def test_hands_client_open_stream_preserves_token_and_server_fingerprint(self):
        import hands_mcp as hands

        fp = "aa:" * 31 + "bb"
        client = hands.HandsClient("https://192.168.1.50:8766", "secret-tok", server_fingerprint=fp)
        client.lease_id = "lease-99"
        try:
            stream = client.open_stream(codec="h264", fps=10, max_edge=1080)
            self.assertEqual(stream.token, "secret-tok")
            self.assertEqual(stream.server_fingerprint, "aa" * 31 + "bb")
            self.assertEqual(stream.lease_id, "lease-99")
        finally:
            client.close()


if __name__ == "__main__":
    unittest.main()
