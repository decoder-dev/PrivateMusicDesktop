#!/usr/bin/env python3
"""Check the actual Compose APK, not the source manifest or an unpackaged .so."""
import argparse
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import zipfile

PACKAGE = "com.dec.privatemusic2.android"
SERVICE = "com.dec.privatemusic.compose.app.PlaybackService"
# Verified with Android build-tools 36 apksigner against the public v1.0.1 arm64 APK.
# APK SHA-256: ccb79d0a4bfd6d3a3f1c5ab627efb51b8c23b9bd12c8ea104c61601e02248a52
# Private keys are never needed by this checker. A signing-key migration needs explicit review.
PUBLISHED_SIGNER = "325178fd0964d5e59f7d01ebd7eee58760c1360b30befd313dfb662274f8ab4e"
BASELINE_VERSION_CODE = 10001


def capture(*args):
    return subprocess.check_output(args, text=True)


def check_signers(report):
    digests = re.findall(r"^Signer #[0-9]+ certificate SHA-256 digest: ([0-9a-fA-F]{64})$", report, re.M)
    if [d.lower() for d in digests] != [PUBLISHED_SIGNER]:
        raise ValueError("APK signer differs from published v1.0.1. Use the existing release keystore.")


def check_manifest(badging, tree, version, publish):
    package = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging, re.M)
    if not package or package[1] != PACKAGE or (version is not None and package[3] != version):
        raise ValueError("unexpected application ID or version")
    if publish and (int(package[2]) <= BASELINE_VERSION_CODE or re.search(r"^application-debuggable(?:\s|$)", badging, re.M)):
        raise ValueError("release must be non-debuggable and upgradable from v1.0.1")
    permissions = set(re.findall(r"^uses-permission: name='([^']+)'", badging, re.M))
    # PlaybackService uses Notification.MediaStyle bound to its MediaSession;
    # Android 13+ exempts these notifications from POST_NOTIFICATIONS, and a
    # foreground service itself does not need the runtime notification grant.
    # https://developer.android.com/develop/ui/compose/notifications/notification-permission#exemptions
    # Keep verifying the real foreground media service and both FGS permissions.
    for permission in ["INTERNET", "FOREGROUND_SERVICE", "FOREGROUND_SERVICE_MEDIA_PLAYBACK"]:
        if "android.permission." + permission not in permissions:
            raise ValueError("missing permission: " + permission)
    # Restrict the type to PlaybackService itself, not a match in another service or a resource ID.
    for block in re.split(r"^\s*E: ", tree, flags=re.M):
        if not block.startswith("service ") or not re.search(r":name\([^)]*\)=\"" + re.escape(SERVICE) + r"\"", block):
            continue
        service_type = re.search(r":foregroundServiceType\([^)]*\)=(0x[0-9a-fA-F]+|[0-9]+)\b", block)
        if service_type and int(service_type[1], 0) & 0x2:  # ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            return
    raise ValueError("PlaybackService does not declare the mediaPlayback foreground-service type")


def check_load_alignment(program_headers):
    alignments = [int(cols[-1], 16) for line in program_headers.splitlines()
                  if (cols := line.split()) and cols[0] == "LOAD"]
    if not alignments or any(n < 0x4000 or n & (n - 1) for n in alignments):
        raise ValueError("JNI LOAD segment does not support 16 KiB pages")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--abi", choices=["arm64-v8a", "x86_64"], required=True)
    parser.add_argument("--version")
    parser.add_argument("--publish", action="store_true", help="require the established release identity")
    args = parser.parse_args()
    tools = Path(os.environ["ANDROID_HOME"]) / "build-tools" / "36.0.0"
    apk = args.apk
    # apksigner nonzero (including an unsigned or modified APK) rejects every build.
    signer_report = capture(tools / "apksigner", "verify", "--verbose", "--print-certs", apk)
    if args.publish:
        check_signers(signer_report)
    check_manifest(capture(tools / "aapt2", "dump", "badging", apk),
                   capture(tools / "aapt2", "dump", "xmltree", "--file", "AndroidManifest.xml", apk),
                   args.version, args.publish)
    subprocess.run([tools / "zipalign", "-c", "-P", "16", "4", apk], check=True)
    with zipfile.ZipFile(apk) as archive, tempfile.TemporaryDirectory() as tmp:
        # Never extract arbitrary archive paths into the workspace.
        lib = Path(tmp) / "engine.so"
        lib.write_bytes(archive.read("lib/" + args.abi + "/libprivate_music_engine.so"))
        check_load_alignment(capture("readelf", "-Wl", lib))
    print("Signed Compose APK passed package, manifest, and JNI checks:", apk.name)


if __name__ == "__main__":
    try:
        main()
    except (OSError, KeyError, ValueError, zipfile.BadZipFile, subprocess.CalledProcessError) as error:
        sys.exit(f"APK verification failed: {error}")
