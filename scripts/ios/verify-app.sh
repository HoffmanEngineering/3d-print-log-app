#!/usr/bin/env bash
# Fails if a built .app is missing something whose absence is silent: the build installs and
# opens, but push or NFC does nothing, or App Store Connect rejects it after the upload.
#
# Usage: scripts/ios/verify-app.sh <path to .app> <expected build number>
set -euo pipefail

APP="$1"
BUILD_NUMBER="$2"
PLIST="$APP/Info.plist"
SIGNED=$(mktemp)
trap 'rm -f "$SIGNED"' EXIT
codesign -d --entitlements - --xml "$APP" > "$SIGNED" 2>/dev/null

expect() { # <file> <plist key> <expected value>
  local actual
  actual=$(/usr/libexec/PlistBuddy -c "Print :$2" "$1" 2>/dev/null || true)
  if [ "$actual" != "$3" ]; then
    echo "error: $2 is '$actual', expected '$3'" >&2
    exit 1
  fi
  echo "ok: $2 = $3"
}

expect "$PLIST" CFBundleIdentifier com.hoffmanengineering.printlog
expect "$PLIST" CFBundleVersion "$BUILD_NUMBER"
expect "$PLIST" ITSAppUsesNonExemptEncryption false
expect "$SIGNED" aps-environment production
expect "$SIGNED" com.apple.developer.nfc.readersession.formats:0 TAG

for key in NFCReaderUsageDescription NSCameraUsageDescription NSPhotoLibraryUsageDescription; do
  /usr/libexec/PlistBuddy -c "Print :$key" "$PLIST" > /dev/null \
    || { echo "error: $key is missing" >&2; exit 1; }
done
[ -f "$APP/GoogleService-Info.plist" ] \
  || { echo "error: GoogleService-Info.plist is not in the app" >&2; exit 1; }
echo "ok: usage descriptions and GoogleService-Info.plist present"
