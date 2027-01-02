#!/usr/bin/env python3
"""ADB-driven smoke/UI tests for the xMusic Android debug APK on an emulator.

The script is intentionally dependency-free (stdlib only) so it can run on a clean
GitHub-hosted runner. It installs the APK, launches MainActivity, drives the main
navigation through UI Automator, records screenshots/UI dumps/logcat and fails on
crashes or missing screens.
"""

import argparse
import os
import re
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

PACKAGE = "win.milmanart.xmusic"
ACTIVITY = "win.milmanart.xmusic/.app.MainActivity"

NAV_LABELS = {
    "home": ["Home", "Главная"],
    "search": ["Search", "Поиск"],
    "library": ["Library", "Библиотека"],
    "settings": ["Settings", "Настройки"],
}


class AdbTester:
    def __init__(self, apk: Path, out_dir: Path, adb: str) -> None:
        self.apk = apk
        self.out_dir = out_dir
        self.adb = adb
        self.steps: list[str] = []
        self.command_log: list[str] = []
        self.out_dir.mkdir(parents=True, exist_ok=True)

    def log(self, message: str) -> None:
        line = f"[{time.strftime('%H:%M:%S')}] {message}"
        print(line, flush=True)
        self.steps.append(line)
        self.write_summary()

    def write_summary(self) -> None:
        (self.out_dir / "summary.txt").write_text("\n".join(self.steps) + "\n", encoding="utf-8")

    @staticmethod
    def _is_transient_transport_error(text: str) -> bool:
        lowered = text.casefold()
        return any(
            marker in lowered
            for marker in (
                "device offline",
                "device not found",
                "no devices/emulators found",
                "device still authorizing",
                "protocol fault",
                "connection reset",
                "closed",
            )
        )

    def _recover_adb_transport(self, attempt: int, timeout: int = 30) -> bool:
        """Waits briefly for a temporarily offline/restarting emulator ADB transport."""
        self.log(f"ADB transport unavailable; waiting for device (retry {attempt})")
        try:
            proc = subprocess.run([self.adb, "wait-for-device"], capture_output=True, timeout=timeout)
            ok = proc.returncode == 0
        except subprocess.TimeoutExpired:
            ok = False
        if ok:
            time.sleep(1.5)
        return ok

    def run(self, *args: str, timeout: int = 120, binary: bool = False, check: bool = True, attempts: int = 4):
        cmd = [self.adb, *args]
        for attempt in range(1, attempts + 1):
            self.command_log.append("$ " + " ".join(cmd))
            try:
                proc = subprocess.run(cmd, capture_output=True, timeout=timeout)
            except subprocess.TimeoutExpired as exc:
                self.command_log.append(f"TIMEOUT after {timeout}s: {' '.join(cmd)}")
                (self.out_dir / "adb-commands.log").write_text("\n".join(self.command_log) + "\n", encoding="utf-8")
                raise RuntimeError(f"ADB command timed out after {timeout}s: {' '.join(cmd)}") from exc
            if binary:
                out = proc.stdout
                tail = proc.stderr.decode("utf-8", "replace")[-1000:]
                text_stderr = proc.stderr.decode("utf-8", "replace")
                text_stdout = ""
            else:
                out = proc.stdout.decode("utf-8", "replace")
                tail = proc.stderr.decode("utf-8", "replace")[-1000:]
                text_stderr = proc.stderr.decode("utf-8", "replace")
                text_stdout = out
            if proc.returncode != 0:
                self.command_log.append(
                    f"exit={proc.returncode} stdout={out[-1500:] if not binary else '<binary>'} stderr={tail}"
                )
            (self.out_dir / "adb-commands.log").write_text("\n".join(self.command_log) + "\n", encoding="utf-8")
            transient = self._is_transient_transport_error(text_stderr + "\n" + text_stdout)
            if transient and attempt < attempts:
                if self._recover_adb_transport(attempt):
                    continue
                time.sleep(2.0)
                continue
            if check and proc.returncode != 0:
                raise RuntimeError(
                    f"ADB command failed ({proc.returncode}): {' '.join(cmd)}\n"
                    f"stdout: {out[-1500:] if not binary else '<binary>'}\nstderr: {tail}"
                )
            return out
        raise AssertionError("unreachable")

    def shell(self, *args: str, timeout: int = 60, check: bool = True) -> str:
        return self.run("shell", *args, timeout=timeout, check=check).strip()

    def wait_for_boot(self, timeout_s: int = 600) -> None:
        self.log("Waiting for emulator boot")
        self.run("wait-for-device", timeout=180)
        deadline = time.time() + timeout_s
        while time.time() < deadline:
            boot = self.shell("getprop", "sys.boot_completed", check=False)
            if boot == "1":
                pm = self.shell("pm", "path", "android", check=False)
                if pm:
                    break
            time.sleep(3)
        else:
            raise RuntimeError("Emulator did not report sys.boot_completed=1 in time")
        self.shell("input", "keyevent", "82", check=False)
        for key in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
            self.shell("settings", "put", "global", key, "0", check=False)
        # A cold emulator can surface "System UI isn't responding" ANR dialogs over the app; suppress them.
        self.shell("settings", "put", "global", "hide_error_dialogs", "1", check=False)
        self.shell("settings", "put", "secure", "anr_show_background", "0", check=False)
        # The emulator has a hardware keyboard; never raise the soft IME (SearchPage autofocus) because it
        # overlays/insets the bottom rail, and sending BACK to dismiss it on API 36 closes MainActivity.
        self.shell("settings", "put", "secure", "show_ime_with_hard_keyboard", "0", check=False)
        # Belt and braces: disable every installed IME so autofocus cannot open a soft keyboard overlay.
        ime_ids = [
            line.strip()
            for line in self.shell("ime", "list", "-s", check=False).splitlines()
            if line.strip()
        ]
        for ime_id in ime_ids:
            self.shell("ime", "disable", ime_id, check=False)
        self.log("Disabled IMEs: " + (", ".join(ime_ids) if ime_ids else "none listed"))
        self.shell("wm", "dismiss-keyguard", check=False)
        self.shell("svc", "power", "stayon", "true", check=False)
        self.log("Emulator booted: " + self.shell("getprop", "ro.build.version.release", check=False))

    def install(self) -> None:
        if not self.apk.is_file():
            raise RuntimeError(f"APK not found: {self.apk}")
        self.log(f"Installing APK ({self.apk.stat().st_size} bytes): {self.apk}")
        out = self.run("install", "-r", "-t", str(self.apk), timeout=240)
        self.log("Install result: " + " ".join(out.split())[-400:])
        if "Success" not in out:
            raise RuntimeError(f"APK install did not report Success: {out[-1000:]}")

    @staticmethod
    def _resumed_lines(dump: str) -> list[str]:
        return [
            line for line in dump.splitlines()
            if "mResumedActivity:" in line or "topResumedActivity=" in line or "topResumedActivity:" in line
        ]

    @staticmethod
    def _main_activity_resumed(resumed: list[str]) -> bool:
        exact_component = re.compile(r"(?:^|\s)win\.milmanart\.xmusic/\.app\.MainActivity(?:[\s}]|$)")
        return any(exact_component.search(line) for line in resumed)

    @staticmethod
    def _system_gms_overlay(resumed: list[str]) -> bool:
        return any(
            "com.google.android.gms" in line or "com.google.android.gsf" in line for line in resumed
        )

    def launch(self) -> None:
        self.log("Launching MainActivity")
        self.run("logcat", "-c", check=False)
        # Do not rely on `am start -W` Status: on a cold emulator the first launch can exceed its
        # built-in wait and report Status: timeout even though the activity is coming up normally.
        out = self.shell("am", "start", "-n", ACTIVITY, timeout=90, check=False)
        self.log("Launch output: " + " | ".join(line.strip() for line in out.splitlines() if line.strip()))
        deadline = time.time() + 60
        resumed: list[str] = []
        while time.time() < deadline:
            dump = self.shell("dumpsys", "activity", "activities", check=False)
            resumed = self._resumed_lines(dump)
            if self._main_activity_resumed(resumed):
                break
            if self._system_gms_overlay(resumed):
                # A cold google_apis emulator can raise the GMS sign-in overlay over a freshly started app.
                # Dismiss it and bring MainActivity back instead of failing the smoke run.
                self.log("System Google overlay during launch; dismissing and restoring xMusic")
                self.shell("input", "keyevent", "4", check=False)
                time.sleep(1.0)
                dump = self.shell("dumpsys", "activity", "activities", check=False)
                resumed = self._resumed_lines(dump)
                if self._main_activity_resumed(resumed):
                    break
                self.shell("am", "force-stop", "com.google.android.gms", check=False)
                self.shell("am", "start", "-n", ACTIVITY, timeout=60, check=False)
            time.sleep(1.5)
        else:
            raise RuntimeError(f"MainActivity did not become the resumed activity: {resumed[:5]}")
        time.sleep(2.0)
        self.assert_process_alive()

    def pid(self) -> str:
        return self.shell("pidof", PACKAGE, check=False)

    def assert_process_alive(self) -> None:
        pid = self.pid()
        if not pid or not all(part.isdigit() for part in pid.split()):
            raise RuntimeError(f"xMusic process is not running ({PACKAGE})")
        self.log(f"Process alive: {PACKAGE} pid={pid}")

    def screenshot(self, name: str) -> None:
        data = self.run("exec-out", "screencap", "-p", timeout=60, binary=True)
        if not data.startswith(b"\x89PNG\r\n\x1a\n"):
            raise RuntimeError(f"screencap did not return a PNG for {name} (got {len(data)} bytes)")
        path = self.out_dir / f"{name}.png"
        path.write_bytes(data)
        if len(data) < 10_000:
            raise RuntimeError(f"Screenshot {name} is unexpectedly small ({len(data)} bytes)")
        self.log(f"Screenshot saved: {path.name} ({len(data)} bytes)")

    def dump_ui(self, name: str, attempts: int = 8) -> list[dict]:
        last_error = ""
        for attempt in range(1, attempts + 1):
            out = self.shell("uiautomator", "dump", "/sdcard/window.xml", timeout=45, check=False)
            if "dumped" in out.lower() and "error" not in out.lower():
                xml = self.run("exec-out", "cat", "/sdcard/window.xml", timeout=45, binary=True, check=False)
                try:
                    root = ET.fromstring(xml)
                    nodes = self._parse_nodes(root)
                    if nodes:
                        (self.out_dir / f"ui-{name}.xml").write_bytes(xml)
                        lines = []
                        for n in nodes:
                            lines.append(
                                f"{n['class']} text={n['text']!r} desc={n['content-desc']!r} "
                                f"id={n['resource-id']!r} bounds={n['bounds']}"
                            )
                        (self.out_dir / f"ui-{name}.txt").write_text("\n".join(lines) + "\n", encoding="utf-8")
                        return nodes
                    last_error = "UI dump had no nodes"
                except ET.ParseError as exc:
                    last_error = f"XML parse error: {exc}"
            else:
                last_error = out
            time.sleep(1.0)
        raise RuntimeError(f"uiautomator dump {name} failed after {attempts} attempts: {last_error}")

    @staticmethod
    def _parse_nodes(root: ET.Element) -> list[dict]:
        nodes = []
        for element in root.iter("node"):
            attrs = element.attrib
            text = (attrs.get("text") or "").strip()
            desc = (attrs.get("content-desc") or "").strip()
            rid = (attrs.get("resource-id") or "").strip()
            cls = (attrs.get("class") or "").strip()
            bounds = (attrs.get("bounds") or "").strip()
            match = re.fullmatch(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", bounds)
            box = tuple(int(v) for v in match.groups()) if match else None
            if text or desc or rid:
                nodes.append(
                    {
                        "text": text,
                        "content-desc": desc,
                        "resource-id": rid,
                        "class": cls,
                        "bounds": bounds,
                        "box": box,
                    }
                )
        return nodes

    @staticmethod
    def _find_by_labels(nodes: list[dict], labels: list[str]) -> dict | None:
        wanted = {label.casefold() for label in labels}
        for node in nodes:
            if not node["box"]:
                continue
            for field in ("text", "content-desc"):
                value = node[field].strip()
                if not value:
                    continue
                folded = value.casefold()
                if folded in wanted:
                    return node
                # Compose bottom navigation can expose "Search, tab 2 of 4".
                if any(folded.startswith(label.casefold() + ",") for label in labels):
                    return node
        return None

    def keyboard_shown(self) -> bool:
        out = self.shell("dumpsys", "input_method", check=False)
        return any(marker in out for marker in ("mInputShown=true", "mIsInputViewShown=true"))

    def hide_keyboard(self) -> None:
        for _ in range(3):
            if not self.keyboard_shown():
                return
            self.shell("input", "keyevent", "4")
            time.sleep(0.6)
        if self.keyboard_shown():
            raise RuntimeError("Soft keyboard did not hide")

    def tap_node(self, node: dict, label: str) -> None:
        left, top, right, bottom = node["box"]
        x = (left + right) // 2
        y = (top + bottom) // 2
        self.log(f"Tapping {label} at ({x},{y}) box={node['bounds']}")
        self.shell("input", "tap", str(x), str(y))
        time.sleep(1.5)
        if self.keyboard_shown():
            self.log("WARNING: soft keyboard is visible after tap (nav taps may be obscured)")
        self.assert_process_alive()

    def dismiss_first_run_dialog(self, nodes: list[dict] | None = None) -> bool:
        if nodes is None:
            nodes = self.dump_ui("launch")
        all_text = " ".join((n["text"] + " " + n["content-desc"]) for n in nodes)
        if "noise cancelling" not in all_text.casefold() and "шумоподавление" not in all_text.casefold():
            return False
        self.log("First-run Focus module dialog detected; answering No")
        button = self._find_by_labels(nodes, ["No", "Нет"])
        if button is None:
            raise RuntimeError("Focus module dialog is shown but its No button was not found")
        self.tap_node(button, "Focus dialog No")
        return True

    def dismiss_system_anr_dialog(self, nodes: list[dict]) -> bool:
        all_text = " ".join(n["text"] + " " + n["content-desc"] for n in nodes).casefold()
        if not any(marker in all_text for marker in ("isn't responding", "not responding", "не отвечает")):
            return False
        button = self._find_by_labels(nodes, ["Wait", "Ожидать"])
        if button is None or not button["box"]:
            return False
        left, top, right, bottom = button["box"]
        x, y = (left + right) // 2, (top + bottom) // 2
        self.log(f"Dismissing system ANR dialog via Wait at ({x},{y})")
        self.shell("input", "tap", str(x), str(y))
        time.sleep(1.5)
        return True

    def recover_system_overlay(self, name: str) -> bool:
        """Dismiss a GMS sign-in/setup overlay that can steal focus from xMusic on a cold google_apis emulator."""
        dump = self.shell("dumpsys", "activity", "activities", check=False)
        resumed = self._resumed_lines(dump)
        if self._main_activity_resumed(resumed):
            return False
        if not any("com.google.android.gms" in line or "com.google.android.gsf" in line for line in resumed):
            return False
        self.log(f"System Google overlay over app ({name}); dismissing and restoring xMusic")
        self.shell("input", "keyevent", "4", check=False)
        time.sleep(1.0)
        dump = self.shell("dumpsys", "activity", "activities", check=False)
        resumed = self._resumed_lines(dump)
        if self._main_activity_resumed(resumed):
            return True
        self.shell("am", "force-stop", "com.google.android.gms", check=False)
        self.shell("am", "start", "-n", ACTIVITY, timeout=60, check=False)
        deadline = time.time() + 20
        while time.time() < deadline:
            time.sleep(1.0)
            dump = self.shell("dumpsys", "activity", "activities", check=False)
            resumed = self._resumed_lines(dump)
            if self._main_activity_resumed(resumed):
                return True
        return True

    def wait_for_nav(self, timeout_s: int = 30) -> list[dict]:
        deadline = time.time() + timeout_s
        last_nodes: list[dict] = []
        while time.time() < deadline:
            if self.recover_system_overlay("nav"):
                time.sleep(1.0)
                continue
            nodes = self.dump_ui("ready")
            last_nodes = nodes
            if self.dismiss_system_anr_dialog(nodes):
                continue
            # A GMS-overlay recovery or a cold-start timing race can present the first-run dialog after the
            # initial launch step; dismiss it here instead of failing the navigation wait.
            if self.dismiss_first_run_dialog(nodes):
                continue
            labels_found = sum(1 for labels in NAV_LABELS.values() if self._find_by_labels(nodes, labels))
            if labels_found >= 3:
                return nodes
            time.sleep(1.0)
        texts = sorted({(n["text"], n["content-desc"]) for n in last_nodes if n["text"] or n["content-desc"]})
        raise RuntimeError(f"Main navigation not found in UI dump. Visible nodes: {texts[:80]}")

    def tap_nav(self, key: str, name: str) -> None:
        labels = NAV_LABELS[key]
        nodes = self.dump_ui(name)
        node = self._find_by_labels(nodes, labels)
        if node is None:
            # Retry once after a short idle period; Compose may still be settling.
            time.sleep(2.0)
            nodes = self.dump_ui(name)
            node = self._find_by_labels(nodes, labels)
        if node is None:
            texts = sorted({(n["text"], n["content-desc"]) for n in nodes if n["text"] or n["content-desc"]})
            raise RuntimeError(f"Navigation item {labels} not found. Visible nodes: {texts[:80]}")
        self.tap_node(node, "/".join(labels))

    def check_focus(self, name: str) -> None:
        dump = self.shell("dumpsys", "activity", "activities", check=False)
        resumed = self._resumed_lines(dump)
        # A cold google_apis emulator can spontaneously raise the system Google Sign-In credential
        # overlay over the app. It is not part of xMusic and belongs to GMS; dismiss it and bring
        # the still-running MainActivity back to the foreground instead of failing the smoke run.
        if not self._main_activity_resumed(resumed) and any(
            "com.google.android.gms" in line or "com.google.android.gsf" in line for line in resumed
        ):
            self.log(f"System Google sign-in overlay over app ({name}); dismissing and restoring xMusic")
            self.shell("input", "keyevent", "4", check=False)
            time.sleep(1.0)
            dump = self.shell("dumpsys", "activity", "activities", check=False)
            resumed = self._resumed_lines(dump)
            if not self._main_activity_resumed(resumed):
                self.shell("am", "force-stop", "com.google.android.gms", check=False)
                self.shell("am", "start", "-n", ACTIVITY, timeout=60, check=False)
                deadline = time.time() + 15
                while time.time() < deadline:
                    time.sleep(1.0)
                    dump = self.shell("dumpsys", "activity", "activities", check=False)
                    resumed = self._resumed_lines(dump)
                    if self._main_activity_resumed(resumed):
                        break
        (self.out_dir / f"activities-{name}.txt").write_text(dump, encoding="utf-8")
        if not self._main_activity_resumed(resumed):
            raise RuntimeError(
                f"MainActivity is not the resumed activity ({name}). Resumed lines: {resumed[:5]}"
            )
        # Only xMusic's own ANR matters here. A cold emulator can surface "Application Not Responding"
        # dialogs for system packages (systemui, gms, phone) that appear in the same activity dump.
        if "ANR in win.milmanart.xmusic" in dump or "Application Not Responding: win.milmanart.xmusic" in dump:
            raise RuntimeError("ANR detected for xMusic")

    def assert_page_markers(self, name: str, required_any: list[list[str]]) -> None:
        nodes = self.dump_ui(f"page-{name}")
        all_text = " \n ".join((n["text"] + " " + n["content-desc"]) for n in nodes)
        missing = []
        for labels in required_any:
            if not any(label.casefold() in all_text.casefold() for label in labels):
                missing.append("/".join(labels))
        if missing:
            raise RuntimeError(f"Page {name} missing expected markers {missing}; visible text: {all_text[:1500]!r}")

    def _wait_cookie_probe_lines(self, markers: list[str], timeout_s: int = 30) -> dict[str, str]:
        deadline = time.time() + timeout_s
        found: dict[str, str] = {}
        last = ""
        while time.time() < deadline:
            last = self.run("logcat", "-d", "-v", "brief", timeout=30, check=False)
            for line in last.splitlines():
                if "cookie_probe:" not in line:
                    continue
                for marker in markers:
                    if marker in line and marker not in found:
                        found[marker] = line
            if len(found) == len(markers):
                return found
            time.sleep(0.5)
        raise RuntimeError(
            f"Cookie probe markers not found {markers}; last logcat tail: {last[-2500:]!r}"
        )

    @staticmethod
    def _parse_probe_fields(line: str) -> dict[str, str]:
        if "cookie_probe:" not in line:
            raise RuntimeError(f"Not a cookie probe line: {line}")
        body = line.split("cookie_probe:", 1)[1]
        fields: dict[str, str] = {}
        for match in re.finditer(r"(?:^|\s)([A-Za-z_][A-Za-z0-9_]*)=([^\s]+)", body):
            key, value = match.group(1), match.group(2)
            if key in fields:
                raise RuntimeError(f"Duplicate cookie probe field {key!r}: {line}")
            fields[key] = value
        return fields

    @classmethod
    def _require_probe_tokens(cls, line: str, tokens: list[str]) -> None:
        fields = cls._parse_probe_fields(line)
        mismatched: list[str] = []
        for token in tokens:
            if "=" not in token:
                raise RuntimeError(f"Expected key=value probe token, got {token!r}")
            key, expected = token.split("=", 1)
            actual = fields.get(key)
            if actual != expected:
                mismatched.append(f"{token} (got {key}={actual!r})")
        if mismatched:
            raise RuntimeError(f"Cookie probe line mismatched {mismatched}: {line}")

    def _wait_log_lines(self, markers: list[str], timeout_s: int, name: str) -> str:
        deadline = time.time() + timeout_s
        last = ""
        while time.time() < deadline:
            last = self.run("logcat", "-d", "-v", "threadtime", timeout=30, check=False)
            if all(marker in last for marker in markers):
                (self.out_dir / f"logcat-{name}.txt").write_text(last, encoding="utf-8")
                return last
            time.sleep(0.75)
        (self.out_dir / f"logcat-{name}-timeout.txt").write_text(last, encoding="utf-8")
        raise RuntimeError(
            f"Log markers not found {markers} within {timeout_s}s; logcat tail: {last[-2500:]!r}"
        )

    @staticmethod
    def _playback_log_lines(logcat: str) -> list[str]:
        keep = []
        for line in logcat.splitlines():
            if "xmusic" not in line and "xcore" not in line:
                continue
            if any(token in line for token in (
                "playback_probe:", "first audio", "stream_fatal", "stream_login_required",
                "xcore:", "audio device error",
            )):
                keep.append(line.strip())
        return keep


    @staticmethod
    def _playback_stats(logcat: str) -> dict[str, int]:
        match = re.findall(
            r"playback_probe: stats loader_bytes=(\d+) loader_requests=(\d+) resident=(\d+) "
            r"content=(\d+) decoded_until=(\d+)",
            logcat,
        )
        if not match:
            return {}
        values = match[-1]
        return {
            "loader_bytes": int(values[0]),
            "loader_requests": int(values[1]),
            "resident": int(values[2]),
            "content": int(values[3]),
            "decoded_until": int(values[4]),
        }

    def _require_downloaded_over_1mb(self, logcat: str, label: str) -> None:
        stats = self._playback_stats(logcat)
        if not stats:
            raise RuntimeError(f"{label}: playback stats line missing")
        self.log(f"{label} stats: {stats}")
        if stats["loader_bytes"] <= 1024 * 1024 or stats["loader_requests"] < 3:
            raise RuntimeError(
                f"{label}: playback did not download more than 1 MiB across multiple range requests: {stats}"
            )

    def start_playback_probe(self, mode: str) -> None:
        self.run("logcat", "-c", check=False)
        out = self.shell(
            "am", "start", "-n", ACTIVITY, "--es", "playback_probe", mode,
            timeout=90, check=False,
        )
        self.log("Playback probe launch: " + " | ".join(line.strip() for line in out.splitlines() if line.strip()))

    def run_local_playback_smoke(self) -> None:
        """Deterministic playback smoke: real Player + StreamLoader + xcore JNI + output device."""
        self.log("Playback smoke (local WebM/Opus fixture): Player + xcore JNI must render audio frames")
        self.stop_package_and_assert()
        self.start_playback_probe("local")
        logcat = self._wait_log_lines(["playback_probe: done mode=local"], timeout_s=50, name="playback-local")
        self.assert_process_alive()
        for line in self._playback_log_lines(logcat):
            self.log("  " + line)
        if "stream_fatal local" in logcat:
            raise RuntimeError("Local playback fixture failed with stream_fatal")
        if "first audio local:" not in logcat:
            raise RuntimeError("Local playback fixture did not reach first audio within the probe window")
        if "audio device error" in logcat:
            raise RuntimeError("Local playback reported an audio device error")
        match = re.search(
            r"playback_probe: state2 load=(\S+) playing=(\S+) err=(\S+) pos=(\d+)", logcat,
        )
        if not match:
            raise RuntimeError("Local playback probe did not log its final state")
        if match.group(2) != "true" or int(match.group(4)) <= 0:
            raise RuntimeError(
                f"Local playback did not advance (playing={match.group(2)}, pos={match.group(4)})"
            )
        self.log(
            f"Playback smoke PASS: local fixture rendered audio, playing={match.group(2)}, pos={match.group(4)} ms"
        )
        self.stop_package_and_assert()

    def run_network_playback_probe(self, video_id: str = "kJQP7kiw5Fk") -> None:
        """Network playback probe against YouTube for diagnostics; gates the stream/decode path when resolution works."""
        self.log(f"Playback probe (network): resolving and playing {video_id} through the production path")
        self.stop_package_and_assert()
        self.start_playback_probe(video_id)
        logcat = self._wait_log_lines(["playback_probe: done"], timeout_s=80, name="playback-network")
        self.assert_process_alive()
        lines = self._playback_log_lines(logcat)
        (self.out_dir / "playback-network.txt").write_text("\n".join(lines) + "\n", encoding="utf-8")
        for line in lines:
            self.log("  " + line)
        if "playback_probe: resolve_ok" not in logcat:
            raise RuntimeError(
                "Network playback probe failed to resolve the visitorData-gated music track "
                "(see playback-network.txt)"
            )
        if f"stream_login_required {video_id}" in logcat or "playback_probe: resolve_fail" in logcat:
            raise RuntimeError("Network playback probe hit LOGIN_REQUIRED / resolution failure")
        if f"stream_fatal {video_id}" in logcat:
            raise RuntimeError("Network playback probe resolved a stream but playback failed")
        if f"first audio {video_id}:" not in logcat:
            raise RuntimeError("Network playback probe resolved a stream but no audio frames were rendered")
        if "playing=true" not in logcat:
            raise RuntimeError("Network playback probe did not report playing=true")
        self._require_downloaded_over_1mb(logcat, "Network playback probe")
        self.log("Playback probe PASS: network stream rendered audio frames")
        self.stop_package_and_assert()

    def run_song_playback_probe(self, video_id: str = "kJQP7kiw5Fk") -> None:
        """Exercises the phone `playSong` path (song tap -> radio context) instead of a plain queue."""
        self.log("Playback probe (song): playSong with radio context on the production path")
        self.stop_package_and_assert()
        self.start_playback_probe("song")
        logcat = self._wait_log_lines(["playback_probe: done mode=song"], timeout_s=80, name="playback-song")
        self.assert_process_alive()
        lines = self._playback_log_lines(logcat)
        (self.out_dir / "playback-song.txt").write_text("\n".join(lines) + "\n", encoding="utf-8")
        for line in lines:
            self.log("  " + line)
        if f"stream_fatal {video_id}" in logcat:
            raise RuntimeError("playSong probe failed with stream_fatal")
        if f"stream_login_required {video_id}" in logcat or "playback_probe: resolve_fail" in logcat:
            raise RuntimeError("playSong probe hit LOGIN_REQUIRED / resolution failure")
        if "playback_probe: resolve_ok" not in logcat:
            raise RuntimeError("playSong probe did not resolve the music track")
        if f"first audio {video_id}:" not in logcat:
            raise RuntimeError("playSong probe resolved a stream but no audio frames were rendered")
        if "playing=true" not in logcat:
            raise RuntimeError("playSong probe did not report playing=true")
        self._require_downloaded_over_1mb(logcat, "playSong probe")
        self.log("Playback probe PASS (song): playSong rendered audio frames")
        self.stop_package_and_assert()

    def run_badcookie_probe(self, video_id: str = "kJQP7kiw5Fk") -> None:
        """Diagnostic: a stale migrated YouTube cookie must not leave playback permanently silent."""
        self.log("Playback probe (badcookie): stale signed-in session fallback diagnostic")
        self.stop_package_and_assert()
        self.start_playback_probe("badcookie")
        logcat = self._wait_log_lines(["playback_probe: done mode=badcookie"], timeout_s=90, name="playback-badcookie")
        self.assert_process_alive()
        lines = self._playback_log_lines(logcat)
        (self.out_dir / "playback-badcookie.txt").write_text("\n".join(lines) + "\n", encoding="utf-8")
        for line in lines:
            self.log("  " + line)
        if f"first audio {video_id}:" in logcat and f"stream_fatal {video_id}" not in logcat:
            self.log("Playback probe PASS (badcookie): stale session fell back to a playable stream")
        else:
            self.log("WARNING: stale signed-in cookie left playback silent (see playback-badcookie.txt)")
        self.stop_package_and_assert()

    def run_multi_probe(self) -> None:
        """Diagnostic: resolves several popular music tracks and logs visitor/n-param resolution."""
        self.log("Playback probe (multi): music tracks requiring visitorData")
        self.stop_package_and_assert()
        self.start_playback_probe("multi")
        logcat = self._wait_log_lines(["playback_probe: done mode=multi"], timeout_s=120, name="playback-multi")
        self.assert_process_alive()
        lines = [
            line.strip()
            for line in logcat.splitlines()
            if ("xmusic" in line and ("playback_probe:" in line or "yt: " in line))
        ]
        (self.out_dir / "playback-multi.txt").write_text("\n".join(lines) + "\n", encoding="utf-8")
        for line in lines:
            self.log("  " + line)
        self.stop_package_and_assert()

    def run_solver_probe(self) -> None:
        """Diagnostic: checks the Android WebView JS challenge runtime against the real player JS."""
        self.log("Playback probe (solver): WebView V8 challenge runtime diagnostic")
        self.stop_package_and_assert()
        self.start_playback_probe("solver")
        logcat = self._wait_log_lines(["playback_probe: done mode=solver"], timeout_s=90, name="playback-solver")
        self.assert_process_alive()
        lines = [
            line.strip()
            for line in logcat.splitlines()
            if "xmusic" in line and ("playback_probe:" in line or "yt_solver" in line)
        ]
        (self.out_dir / "playback-solver.txt").write_text("\n".join(lines) + "\n", encoding="utf-8")
        for line in lines:
            self.log("  " + line)
        self.stop_package_and_assert()

    def run_ui_playback_smoke(self) -> None:
        """Full UI path: tap a Home playlist tile, press Play on the collection page, require audio."""
        self.log("Playback smoke (UI): Home tile -> collection Play -> audio frames")
        nodes = self.dump_ui("playback-home")
        skip = {
            "all", "feel good", "energize", "relax", "party", "commute",
            "today's biggest hits", "throwbacks", "pump it up",
        }
        tile = None
        for n in nodes:
            box = n["box"]
            if not box:
                continue
            top, bottom = box[1], box[3]
            text = n["text"].strip()
            if top < 640 or bottom > 2100 or len(text) < 4 or text.casefold() in skip:
                continue
            tile = n
            break
        if tile is None:
            raise RuntimeError("No Home tile found for UI playback smoke")
        self.log(f"Tapping Home tile {tile['text']!r} at {tile['bounds']}")
        self.tap_node(tile, "Home playback tile")

        deadline = time.time() + 30
        play_node = None
        while time.time() < deadline:
            self.assert_process_alive()
            nodes = self.dump_ui("playback-collection")
            for n in nodes:
                if not n["box"]:
                    continue
                label = (n["text"] or n["content-desc"]).strip().casefold()
                if label in ("play", "слушать"):
                    play_node = n
                    break
            if play_node is not None:
                break
            time.sleep(1.0)
        if play_node is None:
            raise RuntimeError("Collection Play button was not found after opening a Home tile")
        (self.out_dir / "ui-playback-collection.txt").write_text(
            "\n".join(
                f"{n['class']} text={n['text']!r} desc={n['content-desc']!r} bounds={n['bounds']}"
                for n in nodes
            ) + "\n",
            encoding="utf-8",
        )
        self.run("logcat", "-c", check=False)
        self.tap_node(play_node, "Collection Play")

        deadline = time.time() + 60
        last = ""
        first_audio_at: float | None = None
        ram_bytes = 0
        while time.time() < deadline:
            last = self.run("logcat", "-d", "-v", "threadtime", timeout=30, check=False)
            if "stream_fatal " in last or "stream_login_required " in last:
                break
            if "first audio " in last:
                if first_audio_at is None:
                    first_audio_at = time.time()
                rams = re.findall(r"stat pos=\d+ms/\d+ms .*?ram=(\d+)/", last)
                if rams:
                    ram_bytes = max(ram_bytes, max(int(v) for v in rams))
                # Player logs stats every 10 s; wait until more than 1 MiB is resident (proves several range reads).
                if ram_bytes > 1024 * 1024:
                    break
                if time.time() - first_audio_at > 30:
                    break
            time.sleep(0.75)
        (self.out_dir / "logcat-playback-ui.txt").write_text(last, encoding="utf-8")
        self.assert_process_alive()
        for line in self._playback_log_lines(last):
            self.log("  " + line)
        if "stream_login_required " in last:
            raise RuntimeError("UI playback smoke stopped with LOGIN_REQUIRED / stream_login_required")
        if "stream_fatal " in last:
            raise RuntimeError("UI playback smoke failed with stream_fatal")
        if "first audio " not in last:
            raise RuntimeError("UI playback smoke did not reach first audio within 60s")
        if ram_bytes <= 1024 * 1024:
            raise RuntimeError(
                f"UI playback smoke downloaded only {ram_bytes} bytes resident (expected > 1 MiB across ranges)"
            )
        self.log(f"Playback smoke PASS (UI): collection Play rendered audio, resident={ram_bytes} bytes")

    def stop_package_and_assert(self) -> None:
        self.shell("am", "force-stop", PACKAGE, timeout=30)
        deadline = time.time() + 10.0
        while time.time() < deadline:
            if not self.pid():
                return
            time.sleep(0.25)
        raise RuntimeError(f"{PACKAGE} is still running after force-stop (pid={self.pid()})")

    def start_cookie_probe(self, mode: str) -> None:
        self.run("logcat", "-c", check=False)
        self.shell(
            "am", "start", "-n", ACTIVITY, "--es", "cookie_cleanup_probe", mode,
            timeout=90, check=False,
        )

    def verify_webview_cookie_cleanup(self) -> None:
        self.log("Verifying persistent WebView CookieManager deletion across verified process restarts")
        self.stop_package_and_assert()

        # Phase 1: seed a persistent (expiry-bearing) cookie and prove it exists in this process.
        self.start_cookie_probe("seed")
        seed_lines = self._wait_cookie_probe_lines(["cookie_probe: seed "], timeout_s=30)
        seed_logcat = self.run("logcat", "-d", "-v", "threadtime", timeout=60, check=False)
        (self.out_dir / "webview-cookie-probe-seed.txt").write_text(seed_logcat, encoding="utf-8")
        self.assert_process_alive()
        seed_pid = self.pid()
        if not seed_pid or not all(part.isdigit() for part in seed_pid.split()):
            raise RuntimeError(f"invalid seed process identity: {seed_pid!r}")
        self._require_probe_tokens(
            seed_lines["cookie_probe: seed "],
            ["seeded=true", "present=true", "storage_seeded=true", "skip_restarts=2"],
        )
        self.stop_package_and_assert()

        # Phase 2: a real process restart must still see the persistent cookie, then cleanup removes it.
        self.start_cookie_probe("survive")
        survive_lines = self._wait_cookie_probe_lines(
            ["cookie_probe: survive ", "cookie_probe: cleanup "], timeout_s=30
        )
        survive_logcat = self.run("logcat", "-d", "-v", "threadtime", timeout=60, check=False)
        (self.out_dir / "webview-cookie-probe-survive.txt").write_text(survive_logcat, encoding="utf-8")
        self.assert_process_alive()
        survive_pid = self.pid()
        if not survive_pid or not all(part.isdigit() for part in survive_pid.split()):
            raise RuntimeError(f"invalid survive process identity: {survive_pid!r}")
        if survive_pid == seed_pid:
            raise RuntimeError(f"process did not restart before persistence check (pid={survive_pid})")
        self._require_probe_tokens(
            survive_lines["cookie_probe: survive "], ["present=true", "storage_present=true"]
        )
        self._require_probe_tokens(
            survive_lines["cookie_probe: cleanup "],
            [
                "requested=true", "completed=true", "flushed=true",
                "removedAny=true", "webStorageCleared=true", "ok=true", "remaining=false",
                "storage_remaining=false",
            ],
        )
        self.stop_package_and_assert()

        # Phase 3: another verified restart must still have zero cookie; empty-jar cleanup stays ok.
        self.start_cookie_probe("verify")
        verify_lines = self._wait_cookie_probe_lines(
            ["cookie_probe: verify ", "cookie_probe: verify_cleanup "], timeout_s=30
        )
        verify_logcat = self.run("logcat", "-d", "-v", "threadtime", timeout=60, check=False)
        (self.out_dir / "webview-cookie-probe-verify.txt").write_text(verify_logcat, encoding="utf-8")
        self.assert_process_alive()
        verify_pid = self.pid()
        if not verify_pid or not all(part.isdigit() for part in verify_pid.split()):
            raise RuntimeError(f"invalid verify process identity: {verify_pid!r}")
        if verify_pid in (seed_pid, survive_pid):
            raise RuntimeError(f"process did not restart before deletion verification (pid={verify_pid})")
        self._require_probe_tokens(
            verify_lines["cookie_probe: verify "], ["present=false", "storage_present=false"]
        )
        self._require_probe_tokens(
            verify_lines["cookie_probe: verify_cleanup "],
            [
                "requested=true", "completed=true", "flushed=true",
                "removedAny=false", "webStorageCleared=true", "ok=true", "remaining=false",
                "storage_remaining=false",
            ],
        )
        self.stop_package_and_assert()
        self.log(
            "Persistent WebView cookie and localStorage survived restart and stayed removed across another verified restart "
            f"(pids {seed_pid} -> {survive_pid} -> {verify_pid})"
        )

    def check_logcat(self) -> None:
        logcat = self.run("logcat", "-d", "-v", "threadtime", timeout=90)
        (self.out_dir / "logcat.txt").write_text(logcat, encoding="utf-8")
        if "Process: win.milmanart.xmusic" in logcat:
            raise RuntimeError("FATAL EXCEPTION for win.milmanart.xmusic found in logcat")
        if "ANR in win.milmanart.xmusic" in logcat:
            raise RuntimeError("ANR for win.milmanart.xmusic found in logcat")
        self.log("Logcat clean: no xMusic crash or ANR")

    def capture_failure_artifacts(self) -> None:
        try:
            (self.out_dir / "failure-screenshot.png").write_bytes(
                subprocess.run([self.adb, "exec-out", "screencap", "-p"], capture_output=True, timeout=45).stdout
            )
        except Exception:
            pass
        try:
            self.shell("uiautomator", "dump", "/sdcard/failure.xml", timeout=30, check=False)
            xml = self.run("exec-out", "cat", "/sdcard/failure.xml", timeout=30, binary=True, check=False)
            (self.out_dir / "ui-failure.xml").write_bytes(xml)
        except Exception:
            pass
        try:
            logcat = self.run("logcat", "-d", "-v", "threadtime", timeout=60, check=False)
            (self.out_dir / "logcat-failure.txt").write_text(logcat, encoding="utf-8")
        except Exception:
            pass

    def run_all(self) -> None:
        self.write_summary()
        self.wait_for_boot()
        self.install()
        self.run_local_playback_smoke()
        self.run_network_playback_probe()
        self.run_song_playback_probe()
        self.run_badcookie_probe()
        self.run_multi_probe()
        self.run_solver_probe()
        self.verify_webview_cookie_cleanup()
        self.launch()
        self.check_focus("launch")
        self.screenshot("01-launch")

        if self.dismiss_first_run_dialog():
            self.check_focus("after-dialog")
        else:
            self.log("First-run Focus dialog not shown")

        nodes = self.wait_for_nav()
        self.log("Main navigation labels found: " + ", ".join(
            key for key, labels in NAV_LABELS.items() if self._find_by_labels(nodes, labels)
        ))
        self.screenshot("02-home")

        self.tap_nav("library", "05-library")
        self.check_focus("library")
        self.screenshot("06-library")
        self.assert_page_markers("library", [["Загруженное", "Uploads"]])

        self.tap_nav("settings", "07-settings")
        self.check_focus("settings")
        self.screenshot("08-settings")
        self.assert_page_markers("settings", [["Общие", "General"], ["Звук", "Sound"]])

        self.tap_nav("home", "09-home-again")
        self.check_focus("home")
        self.screenshot("10-home-again")
        self.assert_page_markers("home", [["Для вас", "For you", "Навигатор", "Explore"]])

        self.run_ui_playback_smoke()
        self.check_focus("after-playback")
        self.screenshot("11-playing")

        # SearchPage auto-focuses its field and may raise the soft IME, which covers the bottom rail
        # on API 36 (sending BACK closes MainActivity). Visit it last so no further nav taps are needed.
        self.tap_nav("search", "03-search")
        self.check_focus("search")
        self.screenshot("04-search")
        self.assert_page_markers("search", [["Поиск по каталогу", "Search the catalog"]])

        self.assert_process_alive()
        self.check_logcat()
        self.log("PASS: all ADB UI steps completed")


def run_probe_parser_self_tests() -> None:
    """Negative tests: exact field parsing must reject substring collisions, contradictions and error tokens."""
    def must_pass(line: str, tokens: list[str]) -> None:
        AdbTester._require_probe_tokens(line, tokens)

    def must_fail(line: str, tokens: list[str], label: str) -> None:
        try:
            AdbTester._require_probe_tokens(line, tokens)
        except RuntimeError:
            return
        raise AssertionError(f"self-test {label} unexpectedly passed: {line}")

    must_pass(
        "cookie_probe: cleanup requested=true remaining=false storage_remaining=false",
        ["remaining=false", "storage_remaining=false"],
    )
    # Substring collision: storage_remaining=false must NOT satisfy remaining=false.
    must_fail(
        "cookie_probe: cleanup requested=true storage_remaining=false",
        ["remaining=false"],
        "substring remaining",
    )
    # Substring collision: storage_present=false must NOT satisfy present=false.
    must_fail(
        "cookie_probe: verify storage_present=false",
        ["present=false"],
        "substring present",
    )
    # Contradictory fields must fail the exact check for the contradictory key.
    must_fail(
        "cookie_probe: verify present=false storage_present=true",
        ["present=false", "storage_present=false"],
        "contradictory storage present",
    )
    # Read exception and unexpected stored value must never be accepted as absence.
    must_fail(
        "cookie_probe: verify present=false storage_present=error",
        ["present=false", "storage_present=false"],
        "read error token",
    )
    must_fail(
        "cookie_probe: survive present=true storage_present=unexpected",
        ["present=true", "storage_present=true"],
        "unexpected value token",
    )
    # Duplicate keys are ambiguous and fail closed.
    must_fail(
        "cookie_probe: verify present=false present=true storage_present=false",
        ["present=false"],
        "duplicate key",
    )
    # camelCase cleanup fields must parse and match exact values in both success and failure records.
    must_pass(
        "cookie_probe: cleanup removedAny=true webStorageCleared=true",
        ["removedAny=true", "webStorageCleared=true"],
    )
    must_pass(
        "cookie_probe: verify_cleanup removedAny=false webStorageCleared=true",
        ["removedAny=false", "webStorageCleared=true"],
    )
    must_fail(
        "cookie_probe: cleanup removedAny=false webStorageCleared=true",
        ["removedAny=true", "webStorageCleared=true"],
        "camelCase removedAny mismatch",
    )
    must_fail(
        "cookie_probe: cleanup removedAny=true webStorageCleared=false",
        ["removedAny=true", "webStorageCleared=true"],
        "camelCase webStorageCleared mismatch",
    )
    # Snake-case lookalikes must not satisfy camelCase cleanup fields.
    must_fail(
        "cookie_probe: cleanup removed_any=true web_storage_cleared=true",
        ["removedAny=true", "webStorageCleared=true"],
        "camelCase field name mismatch",
    )


def resolve_adb() -> str:
    explicit = os.environ.get("ADB")
    if explicit and Path(explicit).is_file():
        return explicit
    found = shutil.which("adb")
    if found:
        return found
    android_home = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or ""
    candidate = Path(android_home) / "platform-tools" / "adb"
    if candidate.is_file():
        return str(candidate)
    raise RuntimeError("adb not found in PATH or ANDROID_HOME/platform-tools")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--apk", type=Path)
    parser.add_argument("--out-dir", type=Path)
    args = parser.parse_args()
    if args.self_test:
        run_probe_parser_self_tests()
        print("probe parser self-tests passed")
        return 0
    if args.apk is None or args.out_dir is None:
        parser.error("--apk and --out-dir are required unless --self-test is used")

    tester = AdbTester(args.apk, args.out_dir, resolve_adb())
    try:
        tester.run_all()
        return 0
    except Exception as exc:
        tester.log(f"FAIL: {exc}")
        tester.capture_failure_artifacts()
        return 1


if __name__ == "__main__":
    sys.exit(main())
