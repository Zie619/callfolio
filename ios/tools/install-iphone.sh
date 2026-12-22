#!/bin/zsh
# Builds Callfolio and installs it on the iPhone connected to this Mac.
# Needs, once: your Apple ID in Xcode › Settings › Accounts, the iPhone plugged in and trusted,
# and Developer Mode on (iPhone Settings › Privacy & Security › Developer Mode).
set -euo pipefail
cd "$(dirname "$0")/.."

if ! grep -qsE '^APP_TEAM *= *[A-Z0-9]{10}' Config/Local.xcconfig; then
  echo "Set your team first: copy Config/Local.xcconfig.example to Config/Local.xcconfig and fill it in."; exit 1
fi

JSON=$(mktemp)
xcrun devicectl list devices --json-output "$JSON" >/dev/null 2>&1 || true
read -r UDID NAME <<< "$(python3 - "$JSON" <<'PY'
import json, sys
try:
    devices = json.load(open(sys.argv[1]))["result"]["devices"]
except Exception:
    devices = []
for d in devices:
    hw = d.get("hardwareProperties", {})
    if hw.get("platform") == "iOS" and hw.get("deviceType") == "iPhone" and hw.get("udid"):
        print(hw["udid"], d.get("deviceProperties", {}).get("name", "iPhone"))
        break
PY
)"
rm -f "$JSON"
if [[ -z "${UDID:-}" ]]; then
  echo "No iPhone found. Plug it in, unlock it and tap Trust."; exit 1
fi
DEVICE=$UDID

echo "Building for $NAME"
xcodegen generate >/dev/null
xcodebuild -project Callfolio.xcodeproj -scheme Callfolio -configuration Debug \
  -destination "id=$UDID" -derivedDataPath build \
  -allowProvisioningUpdates build | grep -E "error:|BUILD (SUCCEEDED|FAILED)"
xcrun devicectl device install app --device "$DEVICE" build/Build/Products/Debug-iphoneos/Callfolio.app
echo "Installed. Open Callfolio on the iPhone."
