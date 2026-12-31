"""Offline checks for the emulator fixture and idempotent media commands."""
import hashlib
import importlib.util
import io
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import wave

spec = importlib.util.spec_from_file_location("compose_smoke", Path(__file__).with_name("compose-android-smoke.py"))
smoke = importlib.util.module_from_spec(spec)
spec.loader.exec_module(smoke)


def snapshot(label, code, pos):
    return f"      package={smoke.PACKAGE}\n      metadata: {smoke.TITLE}\n      state=PlaybackState {{state={label}({code}), position={pos}, speed=1.0}}\n    nextSession: "


class EmulatorContract(unittest.TestCase):
    def test_silent_fixture_matches_local_import(self):
        blob, entry = smoke.local_fixture(duration=2, sample_rate=8000)
        digest = hashlib.sha256(blob).digest()
        self.assertEqual(entry["file"], f"local_{digest.hex()}.wav")
        self.assertEqual(entry["bytes"], len(blob))
        self.assertEqual(entry["track"]["owner_id"], 0)
        self.assertEqual(entry["track"]["track_id"], max(1, int.from_bytes(digest[:8], "big") % 2**53))
        with wave.open(io.BytesIO(blob)) as wav:
            self.assertEqual((wav.getnframes(), wav.getframerate()), (16000, 8000))
            self.assertFalse(any(wav.readframes(wav.getnframes())))

    def test_does_not_seed_real_or_preexisting_device(self):
        for replies in ([b"0\n"], [b"1\n", f"package:{smoke.PACKAGE}\r\n".encode()]):
            with patch.object(smoke, "adb", side_effect=replies), self.assertRaises(RuntimeError):
                smoke.require_clean_emulator()
        with patch.object(smoke, "adb", side_effect=[b"1\n", b""]):
            smoke.require_clean_emulator()

    def test_notification_isolation_restores_prior_mode_even_on_test_failure(self):
        calls = []
        replies = iter([b"0", b"0", b"1"])
        def adb(*args):
            calls.append(args)
            return next(replies) if "get" in args else b""
        with patch.object(smoke, "adb", side_effect=adb), patch.object(smoke.time, "sleep"):
            with self.assertRaisesRegex(RuntimeError, "fixture failed"):
                with smoke.quiet_emulator_notifications():
                    raise RuntimeError("fixture failed")
        self.assertIn(("shell", "cmd", "notification", "set_dnd", "priority"), calls)
        self.assertEqual(calls[-1], ("shell", "cmd", "notification", "set_dnd", "all"))

    def test_repeated_play_waits_for_progress_after_second_dispatch(self):
        states = iter([1000, 1000, 2000])
        calls = []

        def adb(*args):
            if "dispatch" in args:
                calls.append(args[-1])
                return b""
            calls.append("sample")
            return snapshot("PLAYING", 3, next(states)).encode()

        with tempfile.TemporaryDirectory() as tmp, patch.object(smoke, "adb", side_effect=adb), patch.object(smoke.time, "sleep"):
            smoke.dispatch_twice(Path(tmp), "play", "PLAYING", 3)
        self.assertEqual(calls, ["play", "sample", "play", "sample", "sample"])

    def test_stale_position_and_other_sessions_never_pass(self):
        for state in (snapshot("PLAYING", 3, 9000), snapshot("PAUSED", 2, 0), snapshot("PLAYING", 3, 300).replace(smoke.PACKAGE, "other.app")):
            with tempfile.TemporaryDirectory() as tmp, patch.object(smoke, "adb", return_value=state.encode()), patch.object(smoke.time, "sleep"), self.assertRaises(RuntimeError):
                smoke.check_playback_state(Path(tmp), "PLAYING", 3, require_progress=True, stable_samples=2)
