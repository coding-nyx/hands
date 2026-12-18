"""Host-to-phone streaming APK/bundle upload and installation helper for hands-mcp."""

from __future__ import annotations

import hashlib
import http.client
import os
from pathlib import Path
import stat
import urllib.error
import urllib.request
from typing import Any


MAX_UPLOAD_BYTES = 512 * 1024 * 1024  # 512 MiB
ALLOWED_EXTENSIONS = (".apk", ".apks", ".xapk", ".apkm", ".zip")
HASH_CHUNK_BYTES = 262_144


class AppInstallError(Exception):
    def __init__(self, code: str, message: str, hint: str | None = None):
        super().__init__(message)
        self.code, self.message, self.hint = code, message, hint


def _validate_host_file(raw_path: str) -> tuple[Path, int, str]:
    path = Path(raw_path).expanduser()
    if not path.is_absolute():
        raise AppInstallError(
            "invalid_arguments",
            "local_path / local_paths must be explicit absolute file paths",
        )
    if path.is_symlink():
        raise AppInstallError(
            "not_a_file",
            f"Upload source must be a regular file, not a symlink: {path}",
        )
    lower = path.name.lower()
    if not any(lower.endswith(ext) for ext in ALLOWED_EXTENSIONS):
        raise AppInstallError(
            "invalid_arguments",
            f"Unsupported app package extension for {path.name} (expected .apk, .apks, .xapk, .apkm, or .zip)",
        )
    try:
        fd = os.open(path, os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0))
    except OSError as exc:
        raise AppInstallError("file_not_found", f"Could not open host APK at {path}: {exc.strerror or exc}") from None
    digest = hashlib.sha256()
    size = 0
    try:
        with os.fdopen(fd, "rb") as source:
            before = os.fstat(source.fileno())
            if not stat.S_ISREG(before.st_mode) or before.st_size <= 0 or before.st_size > MAX_UPLOAD_BYTES:
                raise AppInstallError(
                    "upload_too_large",
                    f"Host file {path.name} must be a non-empty regular file up to {MAX_UPLOAD_BYTES} bytes",
                )
            while True:
                chunk = source.read(HASH_CHUNK_BYTES)
                if not chunk:
                    break
                size += len(chunk)
                if size > MAX_UPLOAD_BYTES:
                    raise AppInstallError("upload_too_large", f"Host file {path.name} exceeded {MAX_UPLOAD_BYTES} bytes")
                digest.update(chunk)
            after = os.fstat(source.fileno())
            if (before.st_size, before.st_mtime_ns) != (after.st_size, after.st_mtime_ns) or size != before.st_size:
                raise AppInstallError("file_changed", f"Host file changed while reading: {path.name}")
    except AppInstallError:
        raise
    except OSError as exc:
        raise AppInstallError("upload_failed", f"Failed reading host file {path.name}: {exc}") from None
    return path, size, digest.hexdigest()


def _upload_one(
    client: Any,
    lease_id: str,
    path: Path,
    size: int,
    sha256: str,
    timeout: float,
    decode_response: Any,
    transport_error: Any,
    max_response_bytes: int,
) -> str:
    try:
        fd = os.open(path, os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0))
    except OSError as exc:
        raise AppInstallError("file_not_found", f"Host file disappeared before upload: {path.name}: {exc}") from None

    with os.fdopen(fd, "rb") as stream:
        headers = {
            "Authorization": "Bearer " + client._token,
            "Content-Type": "application/octet-stream",
            "Content-Length": str(size),
            "Accept": "application/json",
            "X-Hands-Lease-Id": lease_id,
            "X-Hands-Controller-Id": client.controller_id,
            "X-Hands-Filename": path.name,
            "X-Hands-Sha256": sha256,
        }
        req = urllib.request.Request(
            client.endpoint + "/v1/install/upload",
            data=stream,
            headers=headers,
            method="POST",
        )
        try:
            with client.opener.open(req, timeout=timeout) as response:
                raw = response.read(max_response_bytes + 1)
        except urllib.error.HTTPError as exc:
            try:
                with exc:
                    raw = exc.read(max_response_bytes + 1)
            except (http.client.HTTPException, TimeoutError, OSError):
                raise AppInstallError("connection_failed", "Hands upload error response was interrupted") from None
            if exc.code == 401:
                client._drop_holders()
                raise AppInstallError(
                    "authentication_failed",
                    "Hands rejected this pairing credential",
                    "Pair this MCP client again in Hands",
                ) from None
            if 300 <= exc.code < 400:
                raise AppInstallError("redirect_rejected", "Hands endpoint redirects are not followed") from None
            try:
                parsed = decode_response(raw)
            except Exception:
                raise AppInstallError("http_error", f"Hands upload returned HTTP {exc.code}") from None
            err = parsed.get("error") if isinstance(parsed, dict) else None
            if isinstance(err, dict):
                raise AppInstallError(
                    str(err.get("code") or "upload_failed"),
                    str(err.get("message") or f"Hands upload failed (HTTP {exc.code})"),
                ) from None
            raise AppInstallError("http_error", f"Hands upload returned HTTP {exc.code}") from None
        except (urllib.error.URLError, http.client.HTTPException, TimeoutError, OSError) as exc:
            err = transport_error(exc)
            raise AppInstallError(err.code, err.message, err.hint) from None

    reply = decode_response(raw)
    if reply.get("ok") is not True:
        err = reply.get("error") if isinstance(reply.get("error"), dict) else {}
        raise AppInstallError(
            str(err.get("code") or "upload_failed"),
            str(err.get("message") or "Phone refused the APK upload"),
        )
    upload_id = reply.get("result", {}).get("upload_id")
    if not isinstance(upload_id, str) or not upload_id:
        raise AppInstallError("invalid_response", "Phone upload response did not return an upload_id")
    return upload_id


def install_local_apps(
    client: Any,
    arguments: dict[str, Any],
    lease_id: str,
    *,
    decode_response: Any,
    transport_error: Any,
    max_response_bytes: int,
) -> dict[str, Any]:
    raw_paths: list[str] = []
    if isinstance(arguments.get("local_path"), str) and arguments["local_path"].strip():
        raw_paths.append(arguments["local_path"].strip())
    if isinstance(arguments.get("local_paths"), list):
        for item in arguments["local_paths"]:
            if isinstance(item, str) and item.strip():
                raw_paths.append(item.strip())
    if not raw_paths:
        raise AppInstallError("invalid_arguments", "Supply a non-empty local_path or local_paths")

    validated = [_validate_host_file(p) for p in raw_paths]
    expected_sha = arguments.get("sha256")
    if isinstance(expected_sha, str) and expected_sha.strip():
        if len(validated) > 1:
            raise AppInstallError("invalid_arguments", "sha256 applies to a single local_path file")
        if validated[0][2] != expected_sha.strip().lower():
            raise AppInstallError(
                "checksum_mismatch",
                f"Local file SHA-256 ({validated[0][2]}) did not match expected {expected_sha.strip().lower()}",
            )

    timeout_ms = arguments.get("timeout_ms", 180_000)
    cmd_timeout = max(client.timeout, (timeout_ms / 1000.0) + 15.0, 195.0)
    upload_timeout = max(client.timeout, 300.0)

    upload_ids: list[str] = []
    for path, size, sha in validated:
        upload_ids.append(
            _upload_one(
                client,
                lease_id,
                path,
                size,
                sha,
                upload_timeout,
                decode_response,
                transport_error,
                max_response_bytes,
            )
        )

    forwarded = {
        k: v
        for k, v in arguments.items()
        if k not in {"local_path", "local_paths", "sha256"}
    }
    if len(upload_ids) == 1:
        forwarded["upload_id"] = upload_ids[0]
    else:
        forwarded["upload_ids"] = upload_ids

    payload = {
        "action": "device.apps.install",
        "arguments": forwarded,
        "controller_id": client.controller_id,
        "lease_id": lease_id,
    }
    return client._request("/v1/commands", payload, timeout=cmd_timeout)
