"""User settings (non-secret), persisted as JSON in %APPDATA%\\xMusic\\settings.json."""
from __future__ import annotations

import json
import logging
import threading
from dataclasses import dataclass, field, fields

from .paths import config_dir

log = logging.getLogger(__name__)

# Separation presets. ``overlap`` is how many model windows cover each sample (1 = no overlap, edges trimmed;
# 2/4 = periodic-Hann windows that sum to a constant, so there are no seams); ``denoise`` runs the model on the
# spectrum and on its negation and averages, which cancels the model's own noise (UVR's «Denoise Output»).
PRESETS: dict[str, dict] = {
    "light": {"overlap": 1, "denoise": False, "title": "Лёгкое"},
    "balanced": {"overlap": 2, "denoise": True, "title": "Баланс"},
    "max": {"overlap": 4, "denoise": True, "title": "Максимум"},
}


# Global hotkeys, in the order the «Горячие клавиши» tab lists them.
HOTKEY_FIELDS = ("hotkey_play_pause", "hotkey_next", "hotkey_prev", "hotkey_instrumental", "hotkey_volume_up",
                 "hotkey_volume_down")


@dataclass
class Settings:
    quality: str = "balanced"  # vocal-removal preset
    audio_quality: str = "auto"  # stream: auto (follows the connection) | high | low
    device: str = "auto"  # auto | gpu | cpu
    low_load: bool = True  # spread background work out instead of bursting
    instrumental: bool = False  # last chosen mode
    hotkey_instrumental: str = "Ctrl+Alt+V"  # Focus on/off (the name predates the «Focus» rename)
    hotkey_play_pause: str = ""
    hotkey_next: str = ""
    hotkey_prev: str = ""
    hotkey_volume_up: str = ""
    hotkey_volume_down: str = ""
    media_keys: bool = True
    developer_mode: bool = False
    discord_enabled: bool = True
    discord_client_id: str = ""
    discord_show_instrumental: bool = True
    discord_only_xmusic: bool = False
    discord_keep_custom_status: bool = True
    personalization_enabled: bool = True
    theme: str = "system"  # system | light | dark
    language: str = "system"  # system | ru | en; read at start (xmusic.i18n), a change applies after a restart
    volume: float = 0.8
    output_device: str = ""  # "" = system default
    eq_preset: str = "flat"  # a key of audio.eq.PRESETS or "custom"
    eq_custom: str = "0,0,0,0,0,0,0,0,0,0"  # dB per band, used by "custom"
    connect_url: str = "wss://xmusic.milmanart.win/v1/ws"
    connect_device_name: str = ""  # "" = system hostname
    connect_gpu_host: bool = False  # the account's one Focus host (the broker moves the role, docs §5)
    _lock: threading.RLock = field(default_factory=threading.RLock, repr=False, compare=False)

    def eq_gains(self) -> tuple[float, ...]:
        from .audio.eq import PRESETS as EQ_PRESETS, parse_gains

        return parse_gains(self.eq_custom) if self.eq_preset == "custom" else EQ_PRESETS[self.eq_preset][1]

    @property
    def preset(self) -> dict:
        return PRESETS.get(self.quality, PRESETS["balanced"])

    def _normalise_hotkeys(self, values: dict) -> None:
        """A combo that does not parse is dropped; one combo belongs to one action (the one just set keeps it)."""
        from .hotkeys import parse

        for name in HOTKEY_FIELDS:
            combo = getattr(self, name).strip()
            setattr(self, name, combo if combo and parse(combo) is not None else "")
        for name in HOTKEY_FIELDS:
            combo = getattr(self, name)
            if not combo or name not in values:
                continue
            for other in HOTKEY_FIELDS:
                if other != name and getattr(self, other).lower() == combo.lower():
                    setattr(self, other, "")

    def public(self) -> dict:
        return {f.name: getattr(self, f.name) for f in fields(self) if not f.name.startswith("_")}

    def update(self, values: dict) -> list[str]:
        changed = []
        with self._lock:
            for f in fields(self):
                if f.name.startswith("_") or f.name not in values:
                    continue
                new = values[f.name]
                old = getattr(self, f.name)
                if isinstance(old, bool):
                    new = bool(new)
                elif isinstance(old, float):
                    new = float(new)
                elif isinstance(old, str):
                    new = str(new)
                if new != old:
                    setattr(self, f.name, new)
                    changed.append(f.name)
            if self.quality not in PRESETS:
                self.quality = "balanced"
            if self.device not in ("auto", "gpu", "cpu"):
                self.device = "auto"
            if self.audio_quality not in ("auto", "high", "low"):  # «normal» of older builds → auto
                self.audio_quality = "auto"
            if self.language not in ("system", "ru", "en"):
                self.language = "system"
            self.volume = min(1.0, max(0.0, self.volume))
            self._normalise_hotkeys(values)
            from .audio.eq import PRESETS as EQ_PRESETS, parse_gains

            if self.eq_preset not in EQ_PRESETS and self.eq_preset != "custom":
                self.eq_preset = "flat"
            self.eq_custom = ",".join(f"{g:g}" for g in parse_gains(self.eq_custom))
        if changed:
            self.save()
        return changed

    @classmethod
    def load(cls) -> "Settings":
        path = config_dir() / "settings.json"
        s = cls()
        if path.is_file():
            try:
                s.update(json.loads(path.read_text(encoding="utf-8")))
            except (OSError, ValueError) as e:
                log.warning("settings unreadable, using defaults: %s", e)
        return s

    def save(self) -> None:
        path = config_dir() / "settings.json"
        with self._lock:
            payload = json.dumps(self.public(), ensure_ascii=False, indent=2)
            tmp = path.with_name(f"settings.{threading.get_ident()}.tmp")
            try:
                tmp.write_text(payload, encoding="utf-8")
                tmp.replace(path)
            except OSError as e:
                tmp.unlink(missing_ok=True)
                log.warning("could not save settings: %s", e)
