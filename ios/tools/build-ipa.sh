#!/bin/zsh
# Builds build/Callfolio.ipa without a signature, for SideStore, AltStore and Sideloadly: they sign it with each person's
# own Apple ID. With REPO=owner/name it also writes altstore.json, which lets SideStore and AltStore offer updates.
set -e
cd "${0:A:h}/.."
root=$PWD out=$PWD/build/ipa
packages=(); [[ -z $PACKAGES ]] || packages=(-clonedSourcePackagesDirPath $PACKAGES)   # a cache of the Swift packages, optional
rm -rf $out build/Callfolio.ipa; mkdir -p $out/Payload
xcodegen generate --quiet
# The maps keep the folders of whoever builds this out of the app.
xcodebuild build -project Callfolio.xcodeproj -scheme Callfolio -configuration Release -destination 'generic/platform=iOS' \
  -derivedDataPath $out/dd $packages -quiet \
  CODE_SIGNING_ALLOWED=NO DEBUG_INFORMATION_FORMAT=dwarf APP_BUNDLE_ID=app.callfolio APP_TEAM= GOOGLE_CLIENT_ID= \
  "OTHER_SWIFT_FLAGS=\$(inherited) -file-prefix-map $root=/callfolio" "OTHER_CFLAGS=\$(inherited) -ffile-prefix-map=$root=/callfolio"
app=$out/Payload/Callfolio.app
cp -R $out/dd/Build/Products/Release-iphoneos/Callfolio.app $app
strip -Sx $app/Callfolio $app/PlugIns/*.appex/CallfolioWidgets 2>/dev/null
if grep -rqaF -e "$HOME" -e "$root" -e "/Users/$USER" $app; then echo "Stopped: the app contains folder names from this Mac." >&2; exit 1; fi
(cd $out && zip -qry ../Callfolio.ipa Payload)
[[ -z $REPO ]] || python3 -I - $app/Info.plist build/Callfolio.ipa $REPO ../altstore.json <<'P'
import datetime, json, os, plistlib, sys
info, ipa, repo, target = plistlib.load(open(sys.argv[1], "rb")), sys.argv[2], sys.argv[3], sys.argv[4]
version = info["CFBundleShortVersionString"]
raw = f"https://raw.githubusercontent.com/{repo}/main/"
about = "Turns calls and meetings into notes in a place you own. Transcribes on the phone, and uses your own AI key."
json.dump({
    "name": "Callfolio", "website": f"https://github.com/{repo}", "tintColor": "#F5A623",
    "apps": [{
        "name": "Callfolio", "bundleIdentifier": info["CFBundleIdentifier"], "developerName": "Callfolio contributors",
        "subtitle": "Calls and meetings become notes", "localizedDescription": about, "tintColor": "#F5A623", "category": "productivity",
        "iconURL": raw + "ios/Callfolio/Resources/Assets.xcassets/AppIcon.appiconset/icon-1024.png",
        "screenshots": [raw + f"docs/images/iphone-{n}.png" for n in ("calls", "detail", "recipes", "settings")],
        "versions": [{
            "version": version, "buildVersion": info["CFBundleVersion"], "date": datetime.date.today().isoformat(),
            "downloadURL": f"https://github.com/{repo}/releases/download/v{version}/Callfolio.ipa",
            "size": os.path.getsize(ipa), "minOSVersion": info["MinimumOSVersion"],
        }],
        "appPermissions": {"entitlements": [], "privacy": {k: v for k, v in info.items() if k.endswith("UsageDescription")}},
    }],
}, open(target, "w"), indent=2, ensure_ascii=False)
P
ls -la build/Callfolio.ipa
