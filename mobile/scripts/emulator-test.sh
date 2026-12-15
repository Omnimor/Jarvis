#!/usr/bin/env bash
# Boots a headless Android emulator and runs the instrumented (end-to-end) tests on it.
# Used by CI; also works on a Linux machine with KVM.
#
#   scripts/emulator-test.sh <api> <image-type>     e.g.  34 google_apis   or   37.2 google_apis_ps16k
set -euo pipefail

API="$1"
TARGET="$2"
IMAGE="system-images;android-${API};${TARGET};x86_64"
SDK="${ANDROID_HOME:?ANDROID_HOME must point to the Android SDK}"
ADB="$SDK/platform-tools/adb"
OUT="build/emulator"
mkdir -p "$OUT"

echo "::group::Install $IMAGE"
# `yes` dies of a broken pipe when sdkmanager exits; that is not a failure, so no pipefail here.
set +o pipefail
yes | "$SDK/cmdline-tools/latest/bin/sdkmanager" --install "$IMAGE" "emulator" "platform-tools" > /dev/null
echo no | "$SDK/cmdline-tools/latest/bin/avdmanager" create avd --force -n jarvis-test -k "$IMAGE" -d pixel_6
set -o pipefail
echo "::endgroup::"

echo "::group::Boot the emulator"
"$SDK/emulator/emulator" -avd jarvis-test -no-window -no-audio -no-boot-anim -no-snapshot \
  -gpu swiftshader_indirect -camera-back none -camera-front none -memory 3072 -cores 2 \
  > "$OUT/emulator.log" 2>&1 &
EMULATOR_PID=$!
trap 'kill "$EMULATOR_PID" 2>/dev/null || true' EXIT

"$ADB" wait-for-device
for _ in $(seq 1 180); do
  if [ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then break; fi
  sleep 3
done
if [ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" != "1" ]; then
  echo "::error::The emulator did not boot"; tail -50 "$OUT/emulator.log"; exit 1
fi
"$ADB" shell getprop ro.build.version.release
"$ADB" shell getconf PAGE_SIZE || true
"$ADB" shell settings put global window_animation_scale 0
"$ADB" shell settings put global transition_animation_scale 0
"$ADB" shell settings put global animator_duration_scale 0
"$ADB" shell settings put system screen_off_timeout 1800000
"$ADB" shell svc power stayon true
"$ADB" shell input keyevent 82
"$ADB" logcat -c
echo "::endgroup::"

status=0
./gradlew :app:connectedDebugAndroidTest --console=plain || status=$?

"$ADB" logcat -d > "$OUT/logcat.txt" || true
if [ "$status" -ne 0 ]; then
  echo "::group::Logcat (Jarvis, tests, crashes)"
  grep -E "Jarvis|JarvisE2E|TestRunner|AndroidRuntime|MediaProjection|CCodec|MediaCodec|ActivityManager: (Start|Process|Force)|FATAL" "$OUT/logcat.txt" | tail -400 || true
  echo "::endgroup::"
fi
python3 scripts/junit_summary.py app/build/outputs/androidTest-results || true
exit "$status"
