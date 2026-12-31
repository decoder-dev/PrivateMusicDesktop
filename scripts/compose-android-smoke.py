#!/usr/bin/env python3
import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import time
import wave
import xml.etree.ElementTree as ET


PACKAGE = "com.dec.privatemusic2.android"
ACTIVITY = "com.dec.privatemusic.compose.app.MainActivity"
DOWNLOADS = "files/native-engine/downloads"
TITLE = "Offline smoke track"


def adb(*args, data=None):
    return subprocess.run(
        ["adb", *args], input=data, stdout=subprocess.PIPE, check=True, timeout=25,
    ).stdout


def require_clean_emulator():
    # Seeding writes a test index. Never replace a real device's library or an existing install.
    if adb("shell", "getprop", "ro.kernel.qemu").strip() != b"1":
        raise RuntimeError("Offline smoke test requires a disposable Android emulator")
    packages = adb("shell", "pm", "list", "packages", PACKAGE).decode().splitlines()
    if "package:" + PACKAGE in [line.strip() for line in packages]:
        raise RuntimeError("Private Music already exists on this emulator; use a clean test AVD")


def local_fixture(duration=90, sample_rate=48000):
    audio = io.BytesIO()
    with wave.open(audio, "wb") as output:
        output.setparams((1, 2, sample_rate, 0, "NONE", "not compressed"))
        output.writeframes(bytes(sample_rate * 2 * duration))
    payload = audio.getvalue()
    digest = hashlib.sha256(payload).hexdigest()
    # Same identity as an actual local import. The engine rejects remote WAVs and
    # index rows whose identity does not match their content-addressed file name.
    track = {
        "track_id": max(1, int(digest[:16], 16) & ((1 << 53) - 1)), "owner_id": 0,
        "title": TITLE, "artist": "Private Music", "duration": duration, "is_hq": False,
    }
    return payload, {"track": track, "file": f"local_{digest}.wav", "bytes": len(payload), "added": 1}


def seed_download():
    payload, entry = local_fixture()
    adb("shell", "run-as", PACKAGE, "mkdir", "-p", DOWNLOADS)
    adb("exec-in", f"run-as {PACKAGE} sh -c 'cat > {DOWNLOADS}/{entry['file']}'", data=payload)
    adb(
        "exec-in", f"run-as {PACKAGE} sh -c 'cat > {DOWNLOADS}/index.json'",
        data=json.dumps([entry]).encode(),
    )

def find_label(output, label):
    remote = "/sdcard/private-music-smoke.xml"
    for _ in range(5):
        try:
            adb("shell", "uiautomator", "dump", remote)
            content = adb("exec-out", "cat", remote)
            (output / "screen.xml").write_bytes(content)
            for node in ET.fromstring(content).iter("node"):
                labels = node.get("text", "").splitlines() + node.get("content-desc", "").splitlines()
                if node.get("package") == PACKAGE and label in labels:
                    return node
        except (subprocess.CalledProcessError, ET.ParseError):
            pass
        time.sleep(1)
    raise RuntimeError(f"Could not find {label!r} in the app UI")


def tap(node):
    left, top, right, bottom = map(int, re.findall(r"\d+", node.attrib["bounds"]))
    adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))


def playback_position(state, label, code):
    session = re.search(
        rf"(?m)^ +package={re.escape(PACKAGE)}[ \t]*\r?\n(.*?)(?=\n {{4}}\S|\Z)", state, re.DOTALL,
    )
    if session and TITLE in session[1]:
        playback = re.search(
            rf"PlaybackState\s*\{{state=(?:{label}\({code}\)|{code}), position=(\d+)", session[1],
        )
        if playback:
            return int(playback[1])
    return None


def check_playback_state(output, label, code, require_progress=False, stable_samples=1):
    first = None
    samples = 0
    for _ in range(12):
        state = adb("shell", "dumpsys", "media_session").decode()
        (output / "media-session.txt").write_text(state, encoding="utf-8")
        position = playback_position(state, label, code)
        if position is None:
            first, samples = None, 0
        else:
            if first is None or position < first:
                first, samples = position, 0
            samples += 1
            if samples >= stable_samples and (not require_progress or position > first):
                return
        time.sleep(1)
    raise RuntimeError(f"The seeded offline track did not stay {label}")


def dispatch_twice(output, event, label, code):
    adb("shell", "cmd", "media_session", "dispatch", event)
    check_playback_state(output, label, code)
    adb("shell", "cmd", "media_session", "dispatch", event)
    # Give the second event time to be consumed, then require two consecutive
    # samples. PLAYING must actually advance; a stale position is not playback.
    time.sleep(1)
    check_playback_state(output, label, code, require_progress=(event == "play"), stable_samples=2)

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("apk")
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    require_clean_emulator()
    try:
        adb("install", "-g", args.apk)
        seed_download()
        launch = adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/{ACTIVITY}").decode()
        (args.output / "launch.txt").write_text(launch, encoding="utf-8")
        if "Status: ok" not in launch:
            raise RuntimeError("Android did not launch Private Music")
        find_label(args.output, "Главная")
        (args.output / "home.png").write_bytes(adb("exec-out", "screencap", "-p"))
        tap(find_label(args.output, "Профиль"))
        tap(find_label(args.output, "Локальные файлы"))
        tap(find_label(args.output, TITLE))
        check_playback_state(args.output, "PLAYING", 3, require_progress=True)
        (args.output / "offline-playback.png").write_bytes(adb("exec-out", "screencap", "-p"))
        dispatch_twice(args.output, "pause", "PAUSED", 2)
        dispatch_twice(args.output, "play", "PLAYING", 3)
        print("Android clean install, launch, local playback, and repeated pause/resume passed.")
    finally:
        (args.output / "android-runtime.log").write_bytes(adb("logcat", "-d", "-s", "AndroidRuntime"))


if __name__ == "__main__":
    main()
