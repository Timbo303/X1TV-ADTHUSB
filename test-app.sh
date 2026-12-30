#!/bin/bash
# SPDX-License-Identifier: GPL-2.0-only
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-"$HOME/Library/Android/sdk"}}
android="$sdk/platforms/android-34/android.jar"
mkdir -p build/checks
"$JAVA_HOME/bin/javac" --release 8 -encoding UTF-8 -Xlint:-options -cp "$android" -d build/checks Probe/Signaling.java \
  App/src/net/djrtechnologies/x1tv/{Channel,SignalReport,LiveDash,Internet,BroadcasterApp,BroadcastApps,Guide,Ui}.java \
  Tests/X1TVTest.java
"$JAVA_HOME/bin/java" -cp "build/checks:$android" net.djrtechnologies.x1tv.X1TVTest "$@"
