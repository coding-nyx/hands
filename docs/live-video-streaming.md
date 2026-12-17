# Optional Live Video Streaming & Multimodal Control

Hands includes an **optional, fail-closed live video streaming pipeline** modeled on desktop real-time control systems (such as ChatGPT Skydive) and designed for video-native multimodal models. When enabled, supported models watch a continuous hardware-accelerated video stream of the Android phone's isolated virtual display (`Display N`) or primary display (`Display 0`) and inject sub-2ms touch, drag, and key events over a single pinned-TLS duplex socket—eliminating constant screenshot round-trips.

Live video streaming to external providers is **disabled by default** and never alters `hands-mcp`'s zero-dependency Python standard-library core.

---

## 1. Architecture Overview

```
┌──────────────────────────────────────────────────────────────────────────┐
│  Video-Native Model Provider                                             │
│  - OpenAI Realtime / GPT-6.3 Astra (WebRTC RTP H.264 + oai-events SCTP)  │
│  - Google Gemini Live (BidiGenerateContent WS JPEG + toolCall/Response)  │
└────────────────────────────────────▲─────────────────────────────────────┘
                                     │
┌────────────────────────────────────┴─────────────────────────────────────┐
│  Hands Live Bridge (hands-mcp/live/ — Opt-In via --enable-live-video)    │
│  - ModelCapabilityRegistry (automatic fallback to screenshot_turn_based) │
│  - Picture-pixel -> Source-display coordinate scaler                     │
│  - HandsDuplexStreamClient (Pinned-TLS TCP_NODELAY HLS1 reader/writer)   │
└────────────────────────────────────▲─────────────────────────────────────┘
                                     │  GET /v1/stream (HLS1 30-byte frames
                                     │  outbound + JSON control inbound)
┌────────────────────────────────────┴─────────────────────────────────────┐
│  Hands Android Runtime & Shizuku Engine (:8766 TLS / :8765 Loopback)     │
│  - DisplayStreamEncoder: Low-latency MediaCodec H.264 (0 B-frames)       │
│    or dirty-deduplicated JPEG + optional cyan touch reticle overlay      │
│  - StreamSafetyGate: Instant pause/blank on protected apps & privacy     │
│  - StreamActionFence: display_generation + frame age + operator touch    │
│    quiet-period arbitration with automatic input.nack & pointer release  │
│  - DirectInputInjector: <2ms Shizuku InputManager multi-display touch    │
└──────────────────────────────────────────────────────────────────────────┘
```

---

## 2. Supported Providers, Models & Automatic Fallback

`live/capabilities.py` dynamically negotiates the optimal transport and phone codec per provider and model, falling back to Hands' standard `mobile_snapshot` / `mobile_screenshot` MCP tools whenever live video is disabled, optional Python packages are absent, or a non-video model is used:

| Provider | Supported Models | Adapter | Phone Codec | Recommended Cadence | Optional Python Extras |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`openai`** | `gpt-6.3-astra`, `gpt-realtime`, `gpt-4o-realtime-preview` | `openai_realtime_webrtc` | `h264` (Annex-B, 0 B-frames) | `10 FPS`, `max_edge=1080` | `pip install aiortc av` *(falls back cleanly to `screenshot_turn_based` if absent)* |
| **`gemini`** | `gemini-2.5-flash-native-audio-preview`, `gemini-2.0-flash-live-001`, `gemini-3-flash-live` | `gemini_live_ws` | `jpeg` (perceptual dHash deduplicated) | `2 FPS` (+ 1 Hz heartbeat), `max_edge=768` | `pip install websockets` |
| **`generic_ws`** | `qwen-omni-realtime`, `vllm-live`, `sglang-live` | `generic_ws_jpeg` | `jpeg` | `2 FPS`, `max_edge=768` | `pip install websockets` + `HANDS_LIVE_WS_URL` |
| *Any other model* | `claude-sonnet-4-6`, `gpt-5.4`, `o3`, etc. | `None` | — | — | Automatic `screenshot_turn_based` fallback |

---

## 3. Fail-Closed Security, Privacy & Freshness Guarantees

1. **Arm-First Lease Binding:** `GET /v1/stream` requires a valid `Bearer` client token, passes `HostAuthority` and browser `Origin` CSRF checks, and verifies ownership of an active screen-capable `ControlLease`.
2. **Instant Protected-App & Private-Entry Blanking (`StreamSafetyGate`):** Before encoding every frame and executing every inbound fast-control command, Hands checks `DevicePrivacy.active`, `pairingBoundary.isProtected`, `ScreenCapture.containsSecureLayers`, and `foregroundPackage(displayId)` against `protectedPackages + "app.hermes.hands"`. When triggered, pixel transmission stops immediately, active touch pointers are cancelled, and a `{"op":"stream.paused","reason":"..."}` event is emitted.
3. **Frame-Generation Fencing & Human Arbitration (`StreamActionFence`):** Every `HLS1` frame header carries `display_generation`, `frame_id`, and `captured_at_ms`. Fast-control commands carrying a stale `display_generation`, an expired `frame_captured_at_ms`, or arriving during the operator's physical touch quiet period (`400 ms`) are rejected with `{"op":"input.nack","reason":"stale_generation|stale_frame|user_interrupt"}` and all held pointers are released via `ACTION_CANCEL`.

---

## 4. Usage

### A. Opting In via Hands MCP Server

Pass `--enable-live-video` (or set `HANDS_LIVE_VIDEO=1`) to expose `mobile_live_session` alongside the 151 phone-native MCP tools:

```json
{
  "mcpServers": {
    "hands": {
      "command": "python3",
      "args": [
        "/path/to/hands/hands-mcp/hands_mcp.py",
        "--endpoint", "https://100.105.213.54:8766",
        "--server-fingerprint", "<phone-sha256-fingerprint>",
        "--token-file", "/Users/yourname/.config/hands/token",
        "--enable-live-video"
      ],
      "env": {
        "OPENAI_API_KEY": "sk-...",
        "GEMINI_API_KEY": "AIza..."
      }
    }
  }
}
```

### B. Standalone Live Control CLI

```bash
# Dry-run capability resolution check
python3 hands-mcp/live/orchestrator.py \
  --endpoint https://100.105.213.54:8766 \
  --server-fingerprint "<phone-sha256-fingerprint>" \
  --token-file ~/.config/hands/token \
  --provider openai \
  --model gpt-6.3-astra \
  --goal "Open Settings and check Wi-Fi status" \
  --dry-run

# Live execution with Gemini Live over BidiGenerateContent WebSocket
GEMINI_API_KEY="..." python3 hands-mcp/live/orchestrator.py \
  --endpoint https://100.105.213.54:8766 \
  --server-fingerprint "<phone-sha256-fingerprint>" \
  --token-file ~/.config/hands/token \
  --provider gemini \
  --model gemini-2.5-flash-native-audio-preview \
  --goal "Open Settings and navigate to Connections"
```

### C. Direct Phone Stream Protocol (`HLS1`)

Custom local viewers or agent runtimes can also consume `GET /v1/stream` directly after calling `device.arm` and `device.stream.start`:
- **Handshake:** 4 ASCII bytes `HLS1` (`0x48 0x4C 0x53 0x31`).
- **Outbound Packets:** Big-endian 30-byte header (`>BBHHIqqI`: `type`, `flags`, `width`, `height`, `display_generation`, `frame_id`, `captured_at_ms`, `payload_length`) followed by `payload_length` bytes (`type=1` H.264 Annex-B AU, `type=2` JPEG frame, `type=3` UTF-8 JSON event).
- **Inbound Fast-Control:** Single-line UTF-8 JSON commands (`input.tap`, `input.touch`, `input.swipe`, `input.scroll`, `input.type`, `input.press`, `stream.keyframe`, `stream.ping`) terminated by `\n`.
