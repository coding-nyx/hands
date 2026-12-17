"""Zero-dependency stdlib client for Hands HLS1 pinned-TLS duplex /v1/stream."""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
import hashlib
import hmac
import ipaddress
import json
import re
import socket
import ssl
import struct
import threading
import urllib.parse
import uuid
from typing import Any, BinaryIO, Callable

_HEX64_RE = re.compile(r"^[0-9a-f]{64}$")


def _validate_stream_endpoint(raw: str) -> str:
    parsed = urllib.parse.urlsplit(raw)
    if parsed.scheme not in {"http", "https"} or not parsed.hostname or parsed.username or parsed.password:
        raise ValueError("Invalid Hands stream endpoint")
    if parsed.query or parsed.fragment or parsed.path not in {"", "/"}:
        raise ValueError("Hands stream endpoint must not include path, query, or fragment")
    if parsed.scheme == "http":
        host = parsed.hostname.lower()
        is_loopback = host == "localhost"
        if not is_loopback:
            try:
                is_loopback = ipaddress.ip_address(host).is_loopback
            except ValueError:
                is_loopback = False
        if not is_loopback:
            raise ValueError("Plaintext HTTP /v1/stream is only permitted on loopback; use HTTPS with --server-fingerprint")
    return raw.rstrip("/")


def _normalize_fingerprint(raw: str | None) -> str | None:
    if raw is None:
        return None
    cleaned = raw.replace(":", "").replace(" ", "").lower()
    if not _HEX64_RE.match(cleaned):
        raise ValueError("Invalid SHA-256 server fingerprint (expected 64 hex characters)")
    return cleaned

STREAM_MAGIC = b"HLS1"
HEADER_STRUCT = struct.Struct(">BBHHIqqI")  # 30 bytes exact
MAX_FRAME_PAYLOAD = 4_194_304

TYPE_H264 = 1
TYPE_JPEG = 2
TYPE_EVENT = 3

FLAG_KEYFRAME = 1 << 0
FLAG_CURSOR_COMPOSITED = 1 << 1
FLAG_CODEC_CONFIG = 1 << 2


@dataclass(frozen=True)
class HandsStreamFrame:
    frame_type: int
    flags: int
    width: int
    height: int
    display_generation: int
    frame_id: int
    captured_at_ms: int
    payload: bytes

    @property
    def is_keyframe(self) -> bool:
        return bool(self.flags & FLAG_KEYFRAME)

    @property
    def cursor_composited(self) -> bool:
        return bool(self.flags & FLAG_CURSOR_COMPOSITED)

    def as_event(self) -> dict[str, Any]:
        if self.frame_type != TYPE_EVENT:
            raise ValueError("Frame is not TYPE_EVENT")
        return json.loads(self.payload.decode("utf-8"))


def pack_stream_frame(
    frame_type: int,
    flags: int,
    width: int,
    height: int,
    display_generation: int,
    frame_id: int,
    captured_at_ms: int,
    payload: bytes,
) -> bytes:
    if len(payload) > MAX_FRAME_PAYLOAD:
        raise ValueError("Payload exceeds MAX_FRAME_PAYLOAD")
    return HEADER_STRUCT.pack(
        frame_type,
        flags & 0xFF,
        width & 0xFFFF,
        height & 0xFFFF,
        display_generation,
        frame_id,
        captured_at_ms,
        len(payload),
    ) + payload


def _read_exact(stream: BinaryIO, count: int) -> bytes:
    chunks = bytearray()
    while len(chunks) < count:
        part = stream.read(count - len(chunks))
        if not part:
            if not chunks:
                return b""
            raise EOFError("Truncated HLS1 stream frame")
        chunks.extend(part)
    return bytes(chunks)


def verify_stream_magic(stream: BinaryIO) -> None:
    magic = _read_exact(stream, 4)
    if magic != STREAM_MAGIC:
        raise ValueError(f"Expected HLS1 stream magic, got {magic!r}")


def read_stream_frame(stream: BinaryIO) -> HandsStreamFrame | None:
    header = _read_exact(stream, HEADER_STRUCT.size)
    if not header:
        return None
    ftype, flags, width, height, gen, frame_id, captured_ms, length = HEADER_STRUCT.unpack(header)
    if not 0 <= length <= MAX_FRAME_PAYLOAD:
        raise ValueError(f"Frame payload exceeds limit: {length}")
    payload = _read_exact(stream, length) if length else b""
    return HandsStreamFrame(ftype, flags, width, height, gen, frame_id, captured_ms, payload)


def encode_control_line(command: dict[str, Any]) -> bytes:
    encoded = json.dumps(command, ensure_ascii=False, allow_nan=False, separators=(",", ":")).encode("utf-8")
    if len(encoded) > 16_384 or b"\n" in encoded:
        raise ValueError("Invalid control frame size or newline")
    return encoded + b"\n"


class _BufferedSocketReader:
    def __init__(self, sock: socket.socket, initial: bytes = b""):
        self._sock = sock
        self._buf = bytearray(initial)

    def read(self, count: int) -> bytes:
        while len(self._buf) < count:
            chunk = self._sock.recv(max(4096, count - len(self._buf)))
            if not chunk:
                break
            self._buf.extend(chunk)
        out = bytes(self._buf[:count])
        del self._buf[:count]
        return out


class HandsDuplexStreamClient:
    """Authenticated pinned-TLS or loopback duplex client for GET /v1/stream."""

    def __init__(
        self,
        *,
        endpoint: str,
        token: str,
        lease_id: str,
        controller_id: str,
        codec: str = "jpeg",
        fps: int = 5,
        max_edge: int = 768,
        bitrate_kbps: int = 1500,
        server_fingerprint: str | None = None,
        on_frame: Callable[[HandsStreamFrame], None] | None = None,
        on_event: Callable[[dict[str, Any]], None] | None = None,
        on_close: Callable[[BaseException | None], None] | None = None,
    ):
        self.endpoint = _validate_stream_endpoint(endpoint)
        self.token = token
        self.lease_id = lease_id
        self.controller_id = controller_id
        self.codec = codec
        self.fps = fps
        self.max_edge = max_edge
        self.bitrate_kbps = bitrate_kbps
        self.server_fingerprint = _normalize_fingerprint(server_fingerprint)
        self.on_frame = on_frame
        self.on_event = on_event
        self.on_close = on_close

        self._sock: socket.socket | None = None
        self._write_lock = threading.Lock()
        self._waiters_lock = threading.Lock()
        self._waiters: dict[str, tuple[threading.Event, list[dict[str, Any]]]] = {}
        self._reader_thread: threading.Thread | None = None
        self._closed = False
        self._meta_ready = threading.Event()
        self._closed_event = threading.Event()
        self.close_error: BaseException | None = None
        self.stream_meta: dict[str, Any] = {}

    def connect(self, timeout: float = 10.0) -> None:
        parsed = urllib.parse.urlsplit(self.endpoint)
        host = parsed.hostname or "127.0.0.1"
        port = parsed.port or (8766 if parsed.scheme == "https" else 8765)
        raw_sock = socket.create_connection((host, port), timeout=timeout)
        sock: socket.socket = raw_sock
        try:
            raw_sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)

            if parsed.scheme == "https":
                ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
                ctx.minimum_version = ssl.TLSVersion.TLSv1_2
                if self.server_fingerprint:
                    ctx.check_hostname = False
                    ctx.verify_mode = ssl.CERT_NONE
                else:
                    ctx.load_default_certs()
                tls_sock = ctx.wrap_socket(raw_sock, server_hostname=host)
                sock = tls_sock
                if self.server_fingerprint:
                    der = tls_sock.getpeercert(binary_form=True)
                    digest = hashlib.sha256(der or b"").hexdigest().lower()
                    if not der or not hmac.compare_digest(digest, self.server_fingerprint):
                        raise ssl.SSLError("Server TLS certificate pin mismatch on /v1/stream")

            query = urllib.parse.urlencode({
                "lease_id": self.lease_id,
                "controller_id": self.controller_id,
                "codec": self.codec,
                "fps": str(self.fps),
                "max_edge": str(self.max_edge),
                "bitrate_kbps": str(self.bitrate_kbps),
            })
            host_hdr = f"[{host}]:{port}" if ":" in host else f"{host}:{port}"
            req = (
                f"GET /v1/stream?{query} HTTP/1.1\r\n"
                f"Host: {host_hdr}\r\n"
                f"Authorization: Bearer {self.token}\r\n"
                "Connection: close\r\n\r\n"
            ).encode("ascii")
            sock.sendall(req)

            header_buf = bytearray()
            while b"\r\n\r\n" not in header_buf:
                chunk = sock.recv(4096)
                if not chunk:
                    raise ConnectionError("Hands closed /v1/stream before HTTP response headers")
                header_buf.extend(chunk)
                if len(header_buf) > 16_384:
                    raise ConnectionError("Oversized /v1/stream response headers")

            sep_idx = header_buf.index(b"\r\n\r\n")
            status_line = bytes(header_buf[:sep_idx]).split(b"\r\n", 1)[0].decode("ascii", errors="replace")
            if not status_line.startswith("HTTP/1.1 200"):
                raise ConnectionError(f"Hands refused /v1/stream upgrade: {status_line}")

            remainder = bytes(header_buf[sep_idx + 4:])
            sock.settimeout(None)
            reader = _BufferedSocketReader(sock, initial=remainder)
            verify_stream_magic(reader)  # type: ignore[arg-type]
        except Exception:
            try:
                sock.close()
            except OSError:
                pass
            if sock is not raw_sock:
                try:
                    raw_sock.close()
                except OSError:
                    pass
            raise

        self._closed = False
        self._closed_event.clear()
        self._meta_ready.clear()
        self.close_error = None
        self._sock = sock
        self._reader_thread = threading.Thread(target=self._read_loop, args=(reader,), name="hands-live-reader", daemon=True)
        self._reader_thread.start()

    def wait_for_meta(self, timeout: float = 3.0) -> dict[str, Any]:
        """Block until the phone sends its initial stream.meta event (or stream closes/times out)."""
        self._meta_ready.wait(timeout)
        return dict(self.stream_meta)

    @property
    def is_closed(self) -> bool:
        return self._closed

    def _read_loop(self, reader: _BufferedSocketReader) -> None:
        err: BaseException | None = None
        try:
            while not self._closed:
                frame = read_stream_frame(reader)  # type: ignore[arg-type]
                if frame is None:
                    break
                if frame.frame_type == TYPE_EVENT:
                    event = frame.as_event()
                    if event.get("op") == "stream.meta":
                        self.stream_meta = event
                        self._meta_ready.set()
                    cmd_id = event.get("cmd_id")
                    if isinstance(cmd_id, str) and cmd_id:
                        with self._waiters_lock:
                            waiter = self._waiters.pop(cmd_id, None)
                        if waiter is not None:
                            waiter[1].append(event)
                            waiter[0].set()
                    if self.on_event is not None:
                        self.on_event(event)
                    if event.get("op") == "stream.closed":
                        break
                elif self.on_frame is not None:
                    self.on_frame(frame)
        except Exception as exc:
            if not self._closed:
                err = exc
        finally:
            self.close_error = err
            with self._waiters_lock:
                self._closed = True
            self._meta_ready.set()
            self._closed_event.set()
            self._fail_all_waiters()
            if self.on_close is not None:
                try:
                    self.on_close(err)
                except Exception:
                    pass

    def _fail_all_waiters(self) -> None:
        with self._waiters_lock:
            pending = list(self._waiters.values())
            self._waiters.clear()
        for evt, box in pending:
            box.append({"op": "input.nack", "reason": "stream_closed"})
            evt.set()

    def send_control_sync(self, command: dict[str, Any], timeout: float = 5.0) -> dict[str, Any]:
        cmd_id = str(command.get("cmd_id") or uuid.uuid4())
        payload = encode_control_line({**command, "cmd_id": cmd_id})
        done = threading.Event()
        box: list[dict[str, Any]] = []
        with self._waiters_lock:
            sock = self._sock
            if sock is None or self._closed:
                raise ConnectionError("Stream client is not connected")
            self._waiters[cmd_id] = (done, box)
        try:
            with self._write_lock:
                sock.sendall(payload)
            if not done.wait(timeout):
                raise TimeoutError(f"Timed out waiting for control ack cmd_id={cmd_id}")
            return box[0]
        finally:
            with self._waiters_lock:
                self._waiters.pop(cmd_id, None)

    async def send_control(self, command: dict[str, Any], timeout: float = 5.0) -> dict[str, Any]:
        return await asyncio.to_thread(self.send_control_sync, command, timeout)

    def close(self) -> None:
        with self._waiters_lock:
            self._closed = True
            sock = self._sock
            self._sock = None
        if sock is not None:
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                sock.close()
            except OSError:
                pass
        self._meta_ready.set()
        self._closed_event.set()
        self._fail_all_waiters()
