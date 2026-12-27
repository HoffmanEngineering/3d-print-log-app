#!/usr/bin/env bash
# Builds an iOS release archive that needs no Apple account: platforms/ios/App.xcarchive.
#
# The archive is compiled unsigned and then ad-hoc signed here, instead of letting xcodebuild
# sign it. Automatic signing would use a DEVELOPMENT profile for the archive, and Apple only
# issues one to a team with a registered device, which this project may not have. The real
# distribution signature is applied by `xcodebuild -exportArchive` in ios-testflight.yml.
#
# The ad-hoc signature is not cosmetic. The export takes the app's entitlements from the
# archive's signature, so exporting a plain unsigned archive gives a build that installs and
# runs but silently has no push and no NFC.
#
# Needs GoogleService-Info.plist in the project root.
#
# Usage: scripts/ios/archive.sh <build number>
set -euo pipefail
cd "$(dirname "$0")/../.."

BUILD_NUMBER="${1:?usage: archive.sh <build number>}"
if ! [[ "$BUILD_NUMBER" =~ ^[0-9]+(\.[0-9]+){0,2}$ ]]; then
  echo "error: '$BUILD_NUMBER' is not a valid CFBundleVersion" >&2
  exit 1
fi

# cordova-ios reads the build number from this attribute. Edited in the CI checkout only.
/usr/bin/sed -i '' "s/<widget id=/<widget ios-CFBundleVersion=\"$BUILD_NUMBER\" id=/" config.xml
grep -q "ios-CFBundleVersion=\"$BUILD_NUMBER\"" config.xml

# Must be a fresh add; see the ios job in ci.yml.
npx cordova platform add ios@8.1.1
npx cordova build ios --release --device --noSign --buildFlag="CODE_SIGNING_ALLOWED=NO"

ARCHIVE=platforms/ios/App.xcarchive
ENTITLEMENTS=platforms/ios/App/Entitlements-Release.plist
APP=$(find "$ARCHIVE/Products/Applications" -maxdepth 1 -name '*.app')
[ -d "$APP" ] || { echo "error: no .app in $ARCHIVE" >&2; exit 1; }

if [ -d "$APP/Frameworks" ]; then
  find "$APP/Frameworks" -maxdepth 1 \( -name '*.framework' -o -name '*.dylib' \) \
    -exec codesign --force --sign - {} \;
fi
codesign --force --sign - --entitlements "$ENTITLEMENTS" "$APP"

scripts/ios/verify-app.sh "$APP" "$BUILD_NUMBER"

# firebasex adds its own keys to the copy in the app, so compare the ones that pick the project.
for key in GOOGLE_APP_ID GCM_SENDER_ID; do
  want=$(/usr/libexec/PlistBuddy -c "Print :$key" GoogleService-Info.plist)
  got=$(/usr/libexec/PlistBuddy -c "Print :$key" "$APP/GoogleService-Info.plist")
  [ "$want" = "$got" ] || { echo "error: the app has a different GoogleService-Info.plist" >&2; exit 1; }
done
