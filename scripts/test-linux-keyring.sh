#!/usr/bin/env bash
# Exercise the packaged Linux backend with a real, disposable Secret Service.
# No user HOME, live session bus, project token, or signing credentials enter the fixture.
set -euo pipefail
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
cargo test --locked -p pm_engine --test keyring_upgrade --no-run --message-format json > "$tmp/build.json"
test_bin=$(python3 - "$tmp/build.json" <<'PY'
import json, sys
from pathlib import Path
bins = [r["executable"] for r in map(json.loads, Path(sys.argv[1]).read_text().splitlines())
        if r.get("target", {}).get("name") == "keyring_upgrade" and r.get("executable")]
if len(bins) != 1:
    raise SystemExit("Expected one compiled keyring test executable")
print(bins[0])
PY
)
mkdir -m 700 "$tmp/home" "$tmp/runtime" "$tmp/data" "$tmp/config"
env -i "PATH=$PATH" "HOME=$tmp/home" "XDG_DATA_HOME=$tmp/data" "XDG_CONFIG_HOME=$tmp/config" \
    "XDG_RUNTIME_DIR=$tmp/runtime" "PM_CI_KEYRING_SERVICE=private-music-ci-fixture-${tmp##*/}" \
    dbus-run-session -- bash -eu -o pipefail -c '
        printf %s fixture-unlock | gnome-keyring-daemon --unlock --components=secrets >/dev/null
        # These are the attributes used by keyring 3.6.3; extra application metadata is intentional.
        printf %s "{\"access_token\":\"synthetic-legacy\",\"user_id\":42,\"expires_at\":null,\"api_user_agent\":\"ci\",\"refresh_cookie\":\"\",\"web_user_agent\":\"ci\"}" |
            secret-tool store --label="Private Music synthetic migration fixture" \
                service "$PM_CI_KEYRING_SERVICE" username vk-session target default application rust-keyring
        "$1" --ignored --exact upgrade_keyring_v3_entry_in_private_bus
    ' _ "$test_bin"
