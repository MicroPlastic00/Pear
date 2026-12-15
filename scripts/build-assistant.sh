#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds Pear Assistant's daemon (guest/assistant, arm64e, iOS SDK) into
# build/guest-assistant/pear-assistantd. build-apk.sh packs it with the other daemons
# (assets/daemons/); GuestFiles puts it in /usr/libexec and fwprep's job list starts it.
set -eu
cd "$(dirname "$0")/.."
O=build/guest-assistant
mkdir -p "$O"
xcrun -sdk iphoneos clang -arch arm64e -miphoneos-version-min=27.0 -O1 -Wall -fobjc-arc \
  -framework Foundation -framework AVFoundation -framework AudioToolbox guest/assistant/pear-assistantd.m -o "$O/pear-assistantd"
codesign -f -s - --entitlements guest/assistant/entitlements.plist "$O/pear-assistantd"
ls -l "$O/pear-assistantd"
