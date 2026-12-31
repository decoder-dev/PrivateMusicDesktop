"""Offline regression fixtures for the public APK contract (no signing material)."""
import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location("compose_apk", Path(__file__).with_name("verify-compose-apk.py"))
apk = importlib.util.module_from_spec(spec)
spec.loader.exec_module(apk)
BADGING = f"package: name='{apk.PACKAGE}' versionCode='10002' versionName='1.0.2'\n" + "\n".join(
    f"uses-permission: name='android.permission.{name}'"
    for name in ("INTERNET", "FOREGROUND_SERVICE", "FOREGROUND_SERVICE_MEDIA_PLAYBACK"))
TREE = f"""          E: service (line=52)
            A: http://schemas.android.com/apk/res/android:name(0x01010003)="{apk.SERVICE}"
            A: http://schemas.android.com/apk/res/android:foregroundServiceType(0x01010599)=0x00000002
"""
CERT = f"Signer #1 certificate SHA-256 digest: {apk.PUBLISHED_SIGNER}\n"


class ApkContract(unittest.TestCase):
    def test_media_playback_only_on_named_service(self):
        apk.check_manifest(BADGING, TREE, "1.0.2", True)
        apk.check_manifest(BADGING, TREE.replace("00000002", "00000012"), "1.0.2", False)
        unrelated = TREE.replace(apk.SERVICE, "other.Service")
        with self.assertRaises(ValueError):
            apk.check_manifest(BADGING, TREE.replace("00000002", "00000010") + unrelated, "1.0.2", False)

    def test_require_version_package_and_permissions(self):
        for bad in (BADGING.replace(apk.PACKAGE, "other.app"), BADGING.replace("1.0.2", "1.0.1"),
                    BADGING.replace("FOREGROUND_SERVICE_MEDIA_PLAYBACK", "OTHER")):
            with self.assertRaises(ValueError):
                apk.check_manifest(bad, TREE, "1.0.2", False)

    def test_media_session_does_not_require_general_notification_permission(self):
        apk.check_manifest(BADGING, TREE, "1.0.2", False)
        apk.check_manifest(BADGING + "\nuses-permission: name='android.permission.POST_NOTIFICATIONS'", TREE, "1.0.2", False)
        with self.assertRaises(ValueError):
            apk.check_manifest(BADGING, TREE.replace("00000002", "00000010"), "1.0.2", False)

    def test_non_upgradable_or_debug_release_rejected(self):
        for bad in (BADGING.replace("10002", "10001"), BADGING + "\napplication-debuggable"):
            with self.assertRaises(ValueError):
                apk.check_manifest(bad, TREE, "1.0.2", True)

    def test_only_one_verified_published_signer(self):
        apk.check_signers(CERT)
        for report in ("", CERT.replace(apk.PUBLISHED_SIGNER, "0" * 64), CERT + CERT.replace("#1", "#2")):
            with self.assertRaises(ValueError):
                apk.check_signers(report)

    def test_16k_and_larger_page_alignment(self):
        apk.check_load_alignment("  LOAD 0x0 0x4000\n  LOAD 0x8 0x10000")
        for headers in ("", "LOAD 0x0 0x1000", "LOAD 0x0 0x5000"):
            with self.assertRaises(ValueError):
                apk.check_load_alignment(headers)
