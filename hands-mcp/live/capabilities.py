"""Opt-in provider and model capability registry for live mobile video control."""

from __future__ import annotations

from dataclasses import asdict, dataclass
import importlib.util
import re
from typing import Any


@dataclass(frozen=True)
class CapabilityResolution:
    provider: str
    model: str
    live_active: bool
    mode: str  # "live_stream" | "screenshot_turn_based"
    adapter: str | None
    phone_codec: str | None
    recommended_fps: int
    max_edge: int
    bitrate_kbps: int
    reason: str

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


_OPENAI_VIDEO_PATTERNS = (
    re.compile(r"^gpt-6(\.\d+)?-astra", re.I),
    re.compile(r"^gpt-realtime", re.I),
    re.compile(r"^gpt-4o-realtime", re.I),
    re.compile(r"^gpt-5(\.\d+)?-realtime", re.I),
)

_GEMINI_LIVE_PATTERNS = (
    re.compile(r"^models/gemini-.*-live", re.I),
    re.compile(r"^gemini-.*-live", re.I),
    re.compile(r"^gemini-live", re.I),
    re.compile(r"^models/gemini-2\.5-flash-native-audio", re.I),
    re.compile(r"^gemini-2\.5-flash-native-audio", re.I),
    re.compile(r"^gemini-2\.0-flash-exp", re.I),
    re.compile(r"^gemini-2\.0-flash-live", re.I),
    re.compile(r"^gemini-3.*-live", re.I),
)

_GENERIC_WS_VIDEO_PATTERNS = (
    re.compile(r"^qwen.*omni.*realtime", re.I),
    re.compile(r"^vllm-live", re.I),
    re.compile(r"^sglang-live", re.I),
)


def list_supported_video_models() -> list[dict[str, Any]]:
    return [
        {
            "provider": "openai",
            "models": ["gpt-6.3-astra", "gpt-realtime", "gpt-4o-realtime-preview"],
            "adapter": "openai_realtime_webrtc",
            "phone_codec": "h264",
            "recommended_fps": 10,
            "max_edge": 1080,
            "optional_python_deps": ["aiortc", "av"],
        },
        {
            "provider": "gemini",
            "models": [
                "gemini-2.5-flash-native-audio-preview",
                "gemini-2.0-flash-live-001",
                "gemini-3-flash-live",
            ],
            "adapter": "gemini_live_ws",
            "phone_codec": "jpeg",
            "recommended_fps": 2,
            "max_edge": 768,
            "optional_python_deps": ["websockets"],
        },
        {
            "provider": "generic_ws",
            "models": ["qwen-omni-realtime", "vllm-live", "sglang-live"],
            "adapter": "generic_ws_jpeg",
            "phone_codec": "jpeg",
            "recommended_fps": 2,
            "max_edge": 768,
            "optional_python_deps": ["websockets"],
        },
    ]


def probe_installed_modules() -> set[str]:
    found: set[str] = set()
    for mod in ("aiortc", "av", "websockets"):
        if importlib.util.find_spec(mod) is not None:
            found.add(mod)
    return found


def resolve_live_capability(
    provider: str,
    model: str,
    *,
    live_enabled: bool,
    installed_modules: set[str] | None = None,
) -> CapabilityResolution:
    norm_provider = provider.strip().lower()
    norm_model = model.strip()
    modules = probe_installed_modules() if installed_modules is None else installed_modules

    if not live_enabled:
        return CapabilityResolution(
            norm_provider, norm_model, False, "screenshot_turn_based", None, None, 0, 0, 0, "live_video_disabled"
        )

    if norm_provider in {"openai", "azure_openai"} and any(p.search(norm_model) for p in _OPENAI_VIDEO_PATTERNS):
        if {"aiortc", "av"} <= modules:
            return CapabilityResolution(
                norm_provider, norm_model, True, "live_stream", "openai_realtime_webrtc", "h264", 10, 1080, 1800, "ok"
            )
        return CapabilityResolution(
            norm_provider,
            norm_model,
            False,
            "screenshot_turn_based",
            None,
            None,
            0,
            0,
            0,
            "missing_optional_deps_aiortc_av",
        )

    if norm_provider in {"gemini", "google", "vertex_ai"} and any(p.search(norm_model) for p in _GEMINI_LIVE_PATTERNS):
        if "websockets" in modules:
            return CapabilityResolution(
                norm_provider, norm_model, True, "live_stream", "gemini_live_ws", "jpeg", 2, 768, 0, "ok"
            )
        return CapabilityResolution(
            norm_provider, norm_model, False, "screenshot_turn_based", None, None, 0, 0, 0, "missing_optional_dep_websockets"
        )

    if norm_provider in {"generic_ws", "qwen", "vllm", "sglang"} and any(
        p.search(norm_model) for p in _GENERIC_WS_VIDEO_PATTERNS
    ):
        if "websockets" in modules:
            return CapabilityResolution(
                norm_provider, norm_model, True, "live_stream", "generic_ws_jpeg", "jpeg", 2, 768, 0, "ok"
            )
        return CapabilityResolution(
            norm_provider, norm_model, False, "screenshot_turn_based", None, None, 0, 0, 0, "missing_optional_dep_websockets"
        )

    return CapabilityResolution(
        norm_provider, norm_model, False, "screenshot_turn_based", None, None, 0, 0, 0, "model_not_video_native"
    )
