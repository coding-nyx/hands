# Hands MCP Setup Guide

Hands comes with a first-class **Model Context Protocol (MCP)** server that exposes all 151 mobile tools to any MCP-compliant AI assistant, such as **Claude Desktop**, **Antigravity**, **Cursor**, or **Hermes Agent**, plus an optional `--enable-live-video` (`HANDS_LIVE_VIDEO=1`) live video streaming mode for supported video-native models.

---

## 1. Prerequisites

- Python 3.10+
- Network connectivity to the phone running Hands (Local Wi-Fi, WireGuard, or Tailscale)
- Hands Client Token (obtained from the Hands phone app UI under **Clients** tab)

---

## 2. Server Configuration

The MCP server entry point is located in `hands-mcp/hands_mcp.py`.

### Configuration Options
- `--endpoint`: The Hands HTTPS endpoint (e.g. `https://100.105.213.54:8766`) or loopback HTTP (`http://127.0.0.1:8765`).
- `--token-file`: Path to a private `0600` file containing the pairing token (or set the `HANDS_TOKEN` environment variable).
- `--server-fingerprint`: Phone's locally verified SHA-256 TLS certificate fingerprint (required for `--pair` and pinned self-signed HTTPS).
- `--pair`: Pair directly over pinned HTTPS (`--endpoint`, `--server-fingerprint`, `--client-name`, `--token-file`) and exit.
- `--enable-live-video` (or `HANDS_LIVE_VIDEO=1`): Opt in to `mobile_live_session` for low-latency live video streaming (`gpt-6.3-astra`, `gpt-realtime`, Gemini Live `BidiGenerateContent`); see [Live Video Streaming](live-video-streaming.md).

---

## 3. Integrating with MCP Clients

### Claude Desktop
Add the following to your `claude_desktop_config.json`:

```json
{
  "mcpServers": {
    "hands": {
      "command": "python3",
      "args": [
        "/path/to/hands/hands-mcp/hands_mcp.py",
        "--endpoint", "https://100.105.213.54:8766",
        "--server-fingerprint", "<phone-sha256-fingerprint>",
        "--token-file", "/Users/yourname/.config/hands/token"
      ]
    }
  }
}
```

### Hermes Agent Gateway
Add to your `~/.hermes/config.yaml`:

```yaml
mcp_servers:
  hands:
    command: python3
    args:
      - /path/to/hands/hands-mcp/hands_mcp.py
      - --endpoint
      - https://100.105.213.54:8766
      - --server-fingerprint
      - <phone-sha256-fingerprint>
      - --token-file
      - ~/.config/hands/token
```

### Direct CLI / Stdio Testing
You can run the MCP server interactively or test device smoke directly:

```bash
# Run standalone device smoke test (over pinned HTTPS)
python3 hands-mcp/tests/device_smoke.py \
  --endpoint https://100.105.213.54:8766 \
  --server-fingerprint "<phone-sha256-fingerprint>" \
  --token-file ~/.config/hands/token

# Run optional live video streaming (/v1/stream) & duplex control E2E smoke test
python3 hands-mcp/tests/device_live_stream_smoke.py \
  --endpoint https://100.105.213.54:8766 \
  --server-fingerprint "<phone-sha256-fingerprint>" \
  --token-file ~/.config/hands/token
```

---

## 4. Available MCP Tools

The Hands MCP catalog exports **151 phone-native tools** (plus opt-in `mobile_live_session` when `--enable-live-video` is set):
- **Lifecycle**: `mobile_arm`, `mobile_disarm`, `mobile_status`
- **Vision & Navigation**: `mobile_snapshot`, `mobile_screenshot`, `mobile_open_app`, `mobile_apps`
- **Interaction & Live Stream**: `mobile_click`, `mobile_touch`, `mobile_swipe`, `mobile_scroll`, `mobile_type`, `mobile_press`, `mobile_stream_status`, `mobile_stream_start`, `mobile_stream_stop`
- **Privileged Controls**: `mobile_shizuku_connect`, `mobile_shell`, `mobile_power_wake`, `mobile_keyguard_dismiss`
- **Communication & PIM**: `mobile_sms_list`, `mobile_sms_send`, `mobile_calls_log`, `mobile_calls_dial`, `mobile_contacts_search`, `mobile_calendar_list`, `mobile_calendar_add`
- **Device Management**: `mobile_battery`, `mobile_thermal`, `mobile_audio_volume_set`, `mobile_audio_ringer`, `mobile_brightness_set`, `mobile_dnd_set`
- **Notifications**: `mobile_notifications`, `mobile_notifications_stream`, `mobile_notification_reply`, `mobile_notification_dismiss`
