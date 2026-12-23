#!/bin/bash
set -euo pipefail
source "$(dirname "$0")/env.sh"
select_device
cd "$TANUKI_PROJECT"
TANUKI_VARIANT="${1:-modern}"
[[ "$TANUKI_VARIANT" == modern ]] || exit 64
TANUKI_PACKAGE=com.tanuki.modern
./gradlew :app:assembleModernProbe :app:assembleModernProbeAndroidTest
"$TANUKI_ADB" -s "$TANUKI_DEVICE" install -r "app/build/outputs/apk/$TANUKI_VARIANT/probe/app-$TANUKI_VARIANT-probe.apk"
"$TANUKI_ADB" -s "$TANUKI_DEVICE" install -r "app/build/outputs/apk/androidTest/$TANUKI_VARIANT/probe/app-$TANUKI_VARIANT-probe-androidTest.apk"
mkdir -p .build/logs
TANUKI_RESULT=".build/logs/test-$TANUKI_VARIANT-result.txt"
"$TANUKI_ADB" -s "$TANUKI_DEVICE" shell am instrument -w -r -e class com.tanuki.RuntimeProbeTest "$TANUKI_PACKAGE.test/androidx.test.runner.AndroidJUnitRunner" | tee "$TANUKI_RESULT"
rg -q '^OK \([0-9]+ test' "$TANUKI_RESULT"
