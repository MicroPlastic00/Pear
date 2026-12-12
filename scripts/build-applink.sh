#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the Android app launcher (guest/applink, arm64, iOS SDK) into
# build/guest-applink/Payload/PearLink.app. build-apk.sh packs it as assets/applink/; Pear copies
# it once per Android app the user puts on the Home Screen, filling in Info.plist's @NAME@,
# @BUNDLE_ID@, @PACKAGE@, @TOKEN@, @PORT@ and @VERSION@ and adding the app's icon
# (app/src/dev/idroid/panel/AppLinks.java). Only the executable is signed: the bundle around it
# changes per app (ikernel accepts any signature; dyld only wants one there).
set -e
cd "$(dirname "$0")/.."
app=build/guest-applink/Payload/PearLink.app
rm -rf build/guest-applink
mkdir -p "$app"
cp guest/applink/Info.plist "$app/"
# Built and signed outside the bundle, so codesign signs the file alone and binds no Info.plist.
xcrun -sdk iphoneos clang -arch arm64 -miphoneos-version-min=15.0 -O1 -Wall -fobjc-arc \
  -framework Foundation -framework UIKit -framework CoreGraphics guest/applink/main.m -o build/guest-applink/PearLink
codesign -f -s - build/guest-applink/PearLink
mv build/guest-applink/PearLink "$app/PearLink"
ls -l "$app"
