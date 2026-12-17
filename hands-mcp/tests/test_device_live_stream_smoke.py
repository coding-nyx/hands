import unittest
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
sys.path.insert(0, str(Path(__file__).resolve().parent))

import device_live_stream_smoke as smoke


class DeviceLiveStreamSmokeUnitTest(unittest.TestCase):
    def test_extract_h264_nal_types_parses_4byte_and_3byte_annex_b_start_codes(self):
        payload = (
            b"\x00\x00\x00\x01\x67\x42\x00\x1f"  # SPS (NAL type 7)
            + b"\x00\x00\x00\x01\x68\xce\x06\xe2"  # PPS (NAL type 8)
            + b"\x00\x00\x01\x65\x88\x84\x00"  # IDR slice (NAL type 5)
            + b"\x00\x00\x00\x01\x41\x9a\x22"  # Non-IDR P-slice (NAL type 1)
        )
        self.assertEqual(smoke.extract_h264_nal_types(payload), [7, 8, 5, 1])

    def test_sanitize_report_strips_credentials_and_preserves_metrics(self):
        secret = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-ABCDE"
        raw = {
            "ok": True,
            "endpoint": "https://100.127.95.16:8766",
            "note": f"Bearer {secret} used for lease",
            "checks": [{"name": "jpeg_stream", "ok": True, "exec_ms": 2.4}],
        }
        cleaned = smoke.sanitize_report(raw, secret)
        self.assertNotIn(secret, str(cleaned))
        self.assertIn("[REDACTED]", cleaned["note"])
        self.assertEqual(cleaned["checks"][0]["exec_ms"], 2.4)


if __name__ == "__main__":
    unittest.main()
