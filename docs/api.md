# Hands REST API & Capabilities Specification

Hands provides a secure, encrypted HTTPS REST API on port `8766` (and optional plaintext HTTP on `8765` for localhost).

## 1. Authentication & Protocol Basics

- **Base URL**: `https://<device-ip>:8766`
- **Headers**:
  ```http
  Authorization: Bearer <client_token>
  Content-Type: application/json
  ```
- **Error Format**:
  All errors return a structured JSON response:
  ```json
  {
    "ok": false,
    "error": {
      "code": "disarmed",
      "message": "The phone is disarmed. Acquire an arming lease before sending commands."
    }
  }
  ```

---

## 2. API Endpoints

### `GET /v1/status`
Retrieves real-time status of the device, arm state, work screen target, battery, and capabilities.

#### Response Example:
```json
{
  "ok": true,
  "result": {
    "service": "hermes-hands",
    "protocol_version": 1,
    "armed": false,
    "backend": "hybrid",
    "target": "auto",
    "effective_target": "agent",
    "screen_control_available": true,
    "lanes": "l0+l1",
    "agent_screen": {
      "active": false,
      "display_id": -1
    },
    "stream": {
      "streaming": false,
      "prepared": false,
      "codec": "jpeg",
      "fps": 5,
      "max_edge": 768,
      "display_generation": 1,
      "stream_path": "/v1/stream"
    },
    "app_install": {
      "ready": true,
      "silent_available": true,
      "silent_updates_available": true,
      "mode": "shizuku_session",
      "unknown_sources_granted": true,
      "supported_formats": ["apk", "apks", "xapk", "apkm", "split_apks"],
      "supported_sources": ["path", "paths", "url", "urls", "upload", "fdroid", "github", "play_store"],
      "upload_path": "/v1/install/upload",
      "max_upload_bytes": 536870912
    },
    "shizuku": {
      "installed": true,
      "running": true,
      "permission_granted": true,
      "bound": true,
      "message": "Shizuku backend connected"
    },
    "keep_awake": {
      "enabled": false,
      "screen_on": false,
      "screen_locked": true
    },
    "capabilities": [
      "device.arm", "device.disarm", "device.snapshot", "device.screenshot",
      "device.click", "device.swipe", "device.type", "device.open_app", ...
    ]
  }
}
```

---

### `POST /v1/commands`
Submits a command to Hands. Requires a top-level `controller_id` and action-specific arguments.

#### Generic Request Body:
```json
{
  "controller_id": "agent-primary",
  "lease_id": "optional-lease-uuid",
  "action": "device.action_name",
  "arguments": {}
}
```

---

### `POST /v1/install/upload`
Streams a binary `.apk`, `.apks`, `.xapk`, `.apkm`, or `.zip` package directly from a host machine into Hands' private cache staging directory (up to 512 MiB, no `MANAGE_EXTERNAL_STORAGE` required) and returns an `upload_id` for `device.apps.install`.
- **Headers**:
  - `Authorization: Bearer <client_token>`
  - `Content-Type: application/octet-stream` (or `application/vnd.android.package-archive`)
  - `Content-Length: <bytes>` (1 .. 536,870,912)
  - `X-Hands-Lease-Id: <active_lease_id>`
  - `X-Hands-Controller-Id: <controller_id>`
  - `X-Hands-Filename: <basename.apk|apks|xapk|apkm|zip>`
  - `X-Hands-Sha256: <optional_64_hex_sha256>`
- **Response**:
  ```json
  {
    "ok": true,
    "result": {
      "upload_id": "2c8d1f7c-...",
      "filename": "app-debug.apk",
      "bytes": 14820352,
      "sha256": "..."
    }
  }
  ```

---

### `GET /v1/stream`
Optional lease-bound, full-duplex binary video + fast-control stream over pinned TLS (`:8766`) or loopback (`:8765`).
- **Query Parameters**: `lease_id` (required), `controller_id`, `codec` (`h264` | `jpeg`), `fps` (`1..30`), `max_edge` (`256..1920`), `bitrate_kbps` (`128..8000`), `jpeg_quality` (`30..95`), `composite_cursor` (`true` | `false`), `dedupe_static_frames` (`true` | `false`).
- **Security**: Requires valid `Bearer` auth, rejects browser `Origin` headers (HTTP 403), requires an active screen-capable `ControlLease`, pauses immediately (`stream.paused`) on protected apps / `DevicePrivacy` / `FLAG_SECURE` windows, and closes immediately (`stream.closed`) if the lease or client token is revoked.
- **Framing (`HLS1`)**: Starts with 4 ASCII bytes `HLS1`, followed by 30-byte big-endian packets (`>BBHHIqqI`: `type`, `flags`, `width`, `height`, `display_generation`, `frame_id`, `captured_at_ms`, `payload_length`) + `payload` (`type=1` H.264 Annex-B, `type=2` JPEG, `type=3` UTF-8 JSON event).
- **Inbound Fast-Control**: Newline-delimited JSON commands (`input.tap`, `input.touch`, `input.swipe`, `input.scroll`, `input.type`, `input.press`, `stream.keyframe`, `stream.ping`) fenced by `display_generation`, `frame_captured_at_ms`, and operator quiet period (`input.ack` / `input.nack`).

---

## 3. Core Action Catalog

### Arming & Leases

#### `device.arm`
Acquires an exclusive control lease to execute screen automation.
- **Arguments**:
  - `duration_seconds` (*integer*, optional, default: 3600): Length of control lease.
  - `target` (*string*, optional, `"auto"` | `"agent"` | `"primary"`): Preferred display target.
- **Response**: Returns `lease_id` and updated `status`.

#### `device.arm.renew`
Renews an active lease.
- **Arguments**:
  - `duration_seconds` (*integer*): Additional lease time.

#### `device.disarm`
Releases control lease and closes the agent screen.

---

### Screen Observation & Gestures

#### `device.snapshot`
Captures the interactive accessibility / UI tree of the target display.
- **Arguments**:
  - `interactive_only` (*boolean*, optional, default: false)
- **Response**:
  ```json
  {
    "ok": true,
    "result": {
      "app": "com.android.settings",
      "display_id": 34,
      "snapshot_id": "c138fd94-f6eb-460d-85fa-848ca98dc9c7",
      "size": {"w": 720, "h": 1560},
      "nodes": [
        {
          "ref": "e1",
          "role": "TextView",
          "text": "Connections",
          "clickable": true,
          "bounds": [108, 825, 256, 862]
        }
      ]
    }
  }
  ```

#### `device.screenshot`
Takes a PNG screenshot of the target display (Display 0 or Virtual Display $N$).
- **Response**:
  ```json
  {
    "ok": true,
    "result": {
      "mime": "image/png",
      "png_b64": "<base64_encoded_png>",
      "w": 720,
      "h": 1560,
      "display_id": 34
    }
  }
  ```

#### `device.click`
Clicks a specific element reference from the latest snapshot or absolute $(x, y)$ coordinates.
- **Arguments**:
  - `ref` (*string*, e.g., `"e1"`): Element ref from the previous snapshot.
  - `snapshot_id` (*string*): Snapshot ID that provided the reference.
  - *OR* `x`, `y` (*integer* / *float*): Screen coordinates.

#### `device.touch`
Injects a stateful low-latency multi-display touch event (`down`, `move`, `up`, `cancel`) via Shizuku `DirectInputInjector`.
- **Arguments**:
  - `phase` (*string*, required): `"down"` | `"move"` | `"up"` | `"cancel"`.
  - `x`, `y` (*number*, required unless `phase="cancel"`): Target display coordinates.

#### `device.stream.status` / `device.stream.start` / `device.stream.stop`
Queries, configures, or stops the optional `GET /v1/stream` live video encoder on the phone.
- **`device.stream.start` Arguments**: `codec` (`"jpeg"` | `"h264"`), `fps` (`1..30`), `max_edge` (`256..1920`), `bitrate_kbps` (`128..8000`), `jpeg_quality` (`30..95`), `composite_cursor` (*boolean*), `dedupe_static_frames` (*boolean*).

#### `device.swipe`
Performs a swipe or drag gesture.
- **Arguments**:
  - `from_ref`, `to_ref` (*string*): References to drag between.
  - *OR* `x1`, `y1`, `x2`, `y2` (*integer*): Coordinate-based swipe.
  - `duration_ms` (*integer*, optional, default: 350)

#### `device.type`
Injects text into the currently focused input field.
- **Arguments**:
  - `text` (*string*): Text to type.

#### `device.press`
Simulates hardware key presses (`home`, `back`, `volume_up`, `volume_down`, `power`).
- **Arguments**:
  - `key` (*string*): `"home"`, `"back"`, `"recent"`, etc.

#### `device.open_app`
Launches an application by package name. On the Agent screen, launches isolated into the virtual display.
- **Arguments**:
  - `package` (*string*): E.g., `"com.android.settings"`

---

### System & Gate Operations

#### `device.shizuku.connect`
Auto-rebinds or connects to the Shizuku service.
- **Arguments**: None.

#### `device.gates.get`
Returns the state of all safety gates, active permissions, and runtime modes.

#### `device.gates.set`
Configures gates or forces auto-connect:
- **Arguments**:
  - `shizuku_connect` (*boolean*, optional)
  - `work_screen_target` (*string*, optional, `"auto"` | `"agent"` | `"primary"`)

#### `device.shell.exec` (Privileged)
Executes a shell command via Shizuku (UID 2000).
- **Arguments**:
  - `command` (*string*)
  - `timeout_ms` (*integer*, optional, default: 10000)

#### `device.power.wake`
Wakes the physical device screen.

#### `device.keyguard.dismiss`
Dismisses the lockscreen and optionally inputs a PIN.
- **Arguments**:
  - `pin` (*string*, optional)

---

### Application Lifecycle

#### `device.apps.install`
Installs an Android application (single `.apk`, split APKs, or `.apks`/`.xapk`/`.apkm` bundle). When Shizuku is connected, performs an atomic silent session install (`pm install-create` / `pm install-write` / `pm install-commit`) with zero user prompts—passing private uploaded files over Binder `ParcelFileDescriptor`s. When Shizuku is unavailable, uses Android's `PackageInstaller.Session` API (supporting split APKs, URL downloads, and Android 12+ silent updates for Hands-installed apps). Protected packages (`app.hermes.hands`, Settings, PackageInstaller, PermissionController, and owner-protected apps) are refused fail-closed across every split APK.
- **Arguments**:
  - `path` / `paths` (*string* / *string[]*, optional): On-device file path(s) to an APK, split APKs, or `.apks`/`.xapk`/`.apkm` bundle.
  - `local_path` / `local_paths` (*string* / *string[]*, optional, `hands-mcp` convenience): Host file path(s) automatically streamed via `POST /v1/install/upload` and installed.
  - `upload_id` / `upload_ids` (*string* / *string[]*, optional): Staged upload ID(s) returned by `POST /v1/install/upload`.
  - `url` / `urls` (*string* / *string[]*, optional): Remote HTTP/HTTPS URL(s) to an APK or bundle (supports cross-scheme redirects).
  - `fdroid_package` (*string*, optional): Resolve and install directly from F-Droid (optionally with `repo_url` and `version_code`).
  - `github_repo` (*string*, optional): Resolve and install the best ABI-matching APK/bundle asset from a GitHub Release (`owner/repo`, optionally with `release_tag` and `asset_pattern`).
  - `package` (*string*, optional): Package ID to open in Google Play Store on the active target/agent display (or used with `source="fdroid"`).
  - `source` (*string*, optional): `"auto"` | `"apk"` | `"bundle"` | `"fdroid"` | `"github"` | `"play_store"`.
  - `sha256` (*string*, optional): Expected 64-character hex SHA-256 checksum for verification before install.
  - `grant_permissions` (*boolean*, optional, default: true): Auto-grant runtime permissions (`-g`, Shizuku only).
  - `allow_downgrade` (*boolean*, optional, default: true): Permit installing older versions (`-d`, Shizuku only).
  - `reinstall` (*boolean*, optional, default: true): Keep existing application data during update (`-r`, Shizuku only).
  - `allow_test_packages` (*boolean*, optional, default: true): Allow installing `testOnly` debug builds (`-t`, Shizuku only).
  - `bypass_low_target_sdk` (*boolean*, optional, default: true): Pass `--bypass-low-target-sdk-block` on Android 14+ (Shizuku only).
  - `installer_package` (*string*, optional): Optional installer package attribution (`-i`, Shizuku only).
  - `require_silent` (*boolean*, optional, default: false): Abort with `user_interaction_required` if Android requires confirmation when Shizuku is unavailable.
  - `allow_primary_handoff` (*boolean*, optional, default: false): Explicitly permit non-Shizuku confirmation or Play Store handoff on the primary display when `target=agent`.
  - `timeout_ms` (*integer*, optional, default: 180000, range 15000–300000): Max download + install timeout.

#### `device.apps.install_history`
Passive read-only endpoint returning recent agent app installations recorded by Hands (`package`, `app_label`, `version_name`, `version_code`, `source`, `mode`, `client`, `success`, `silent`, `split_count`, `timestamp_ms`, and any error).
- **Arguments**:
  - `limit` (*integer*, optional, default: 20, range 1–50).

#### `device.apps.uninstall`
Uninstalls an application. When Shizuku is connected and `silent: true`, removes the package silently in background via `pm uninstall`. Otherwise, triggers the system confirmation dialog.
- **Arguments**:
  - `package` (*string*, required): Package name to remove.
  - `silent` (*boolean*, optional, default: false): Silent uninstall via Shizuku.

---

### Hardware & Peripherals

#### `device.torch`
Toggles or sets the hardware camera flashlight. Genuine L0 tool, no Android permissions required, works directly from background or screen-off.
- **Arguments**:
  - `state` (*string*, optional, `"on"` | `"off"` | `"toggle"`, default: `"toggle"`): Target flashlight state.
- **Response**:
  ```json
  {
    "ok": true,
    "result": {
      "torch": "on",
      "enabled": true,
      "camera_id": "0"
    }
  }
  ```

---

### Clock & Timer Management

#### `device.alarm.set`
Schedules an alarm in the system clock app.
- **Arguments**:
  - `hour` (*integer*, required, 0–23): Alarm hour.
  - `minute` (*integer*, required, 0–59): Alarm minute.
  - `label` (*string*, optional): Alarm description.
  - `skip_ui` (*boolean*, optional, default: true): Request clock app to stay in background.

#### `device.alarm.dismiss`
Dismisses or cancels a scheduled or currently sounding alarm via `AlarmClock.ACTION_DISMISS_ALARM`.
- **Arguments**:
  - `search_mode` (*string*, optional, `"time"` | `"label"` | `"next"` | `"all"`): Targeting criteria.
  - `hour` (*integer*, optional, 0–23): For `search_mode="time"`.
  - `minute` (*integer*, optional, 0–59): For `search_mode="time"`.
  - `label` (*string*, optional): For `search_mode="label"`.
  - `skip_ui` (*boolean*, optional, default: true)

#### `device.alarm.show`
Directly opens the system clock app to the Alarms tab.

#### `device.alarm.snooze`
Snoozes a currently ringing alarm via `AlarmClock.ACTION_SNOOZE_ALARM`.
- **Arguments**:
  - `duration_minutes` (*integer*, optional): Snooze duration in minutes.

#### `device.timer.set`
Starts a countdown timer in the clock app.
- **Arguments**:
  - `seconds` (*integer*, required): Timer length in seconds.
  - `label` (*string*, optional): Timer label.
  - `skip_ui` (*boolean*, optional, default: true)

#### `device.timer.dismiss`
Dismisses an expired countdown timer via `AlarmClock.ACTION_DISMISS_TIMER`.
- **Arguments**:
  - `skip_ui` (*boolean*, optional, default: true)

#### `device.timer.reset`
Resets an active or expired countdown timer via `android.intent.action.RESET_TIMER`.
- **Arguments**:
  - `skip_ui` (*boolean*, optional, default: true)

#### `device.timer.show`
Directly opens the system clock app to the Timers tab via `AlarmClock.ACTION_SHOW_TIMERS`.
