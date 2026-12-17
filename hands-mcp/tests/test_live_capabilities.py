from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from live.capabilities import list_supported_video_models, resolve_live_capability


class LiveCapabilitiesTest(unittest.TestCase):
    def test_disabled_by_default_falls_back_to_turn_based_screenshots(self):
        cap = resolve_live_capability("openai", "gpt-6.3-astra", live_enabled=False, installed_modules={"aiortc", "av"})
        self.assertFalse(cap.live_active)
        self.assertEqual(cap.mode, "screenshot_turn_based")
        self.assertEqual(cap.reason, "live_video_disabled")

    def test_gpt_6_3_astra_selects_webrtc_h264_when_enabled_and_aiortc_present(self):
        cap = resolve_live_capability("openai", "gpt-6.3-astra", live_enabled=True, installed_modules={"aiortc", "av"})
        self.assertTrue(cap.live_active)
        self.assertEqual(cap.adapter, "openai_realtime_webrtc")
        self.assertEqual(cap.phone_codec, "h264")
        self.assertEqual(cap.recommended_fps, 10)
        self.assertEqual(cap.max_edge, 1080)

    def test_gpt_6_3_astra_falls_back_to_turn_based_when_aiortc_missing(self):
        cap = resolve_live_capability("openai", "gpt-6.3-astra", live_enabled=True, installed_modules={"websockets"})
        self.assertFalse(cap.live_active)
        self.assertEqual(cap.mode, "screenshot_turn_based")
        self.assertIsNone(cap.adapter)
        self.assertEqual(cap.reason, "missing_optional_deps_aiortc_av")

    def test_gemini_live_selects_bidi_websocket_jpeg_profile(self):
        cap = resolve_live_capability(
            "gemini",
            "gemini-2.5-flash-native-audio-preview",
            live_enabled=True,
            installed_modules={"websockets"},
        )
        self.assertTrue(cap.live_active)
        self.assertEqual(cap.adapter, "gemini_live_ws")
        self.assertEqual(cap.phone_codec, "jpeg")
        self.assertEqual(cap.recommended_fps, 2)
        self.assertEqual(cap.max_edge, 768)

    def test_non_video_model_falls_back_cleanly_to_turn_based(self):
        cap = resolve_live_capability("anthropic", "claude-sonnet-4-6", live_enabled=True, installed_modules={"websockets", "aiortc"})
        self.assertFalse(cap.live_active)
        self.assertEqual(cap.mode, "screenshot_turn_based")
        self.assertEqual(cap.reason, "model_not_video_native")

    def test_lists_supported_provider_profiles_for_discovery(self):
        profiles = list_supported_video_models()
        providers = {row["provider"] for row in profiles}
        self.assertIn("openai", providers)
        self.assertIn("gemini", providers)


if __name__ == "__main__":
    unittest.main()
