#!/usr/bin/env bash
# Boots a headless Android emulator and runs the instrumented (end-to-end) tests on it.
# Used by CI; also works on a Linux machine with KVM.
#
#   scripts/emulator-test.sh <api> <image-type> [gpu]   e.g.  34 google_apis   or   37.2 google_apis_ps16k guest
#
# Every wait has a time limit, so a stuck emulator or test fails with diagnostics instead of hanging.
set -euo pipefail

API="$1"
TARGET="$2"
GPU="${3:-swiftshader_indirect}"
IMAGE="system-images;android-${API};${TARGET};x86_64"
SDK="${ANDROID_HOME:?ANDROID_HOME must point to the Android SDK}"
ADB="$SDK/platform-tools/adb"
OUT="build/emulator"
mkdir -p "$OUT"

# Newer avdmanager versions keep AVDs in another folder than the one the emulator searches, so pin
# one folder for both.
export ANDROID_AVD_HOME="${ANDROID_AVD_HOME:-$HOME/.android/avd}"
mkdir -p "$ANDROID_AVD_HOME"

echo "::group::Install $IMAGE"
# `yes` dies of a broken pipe when sdkmanager exits; that is not a failure, so no pipefail here.
set +o pipefail
# A download now and then arrives broken ("Error on ZipFile unknown archive"); try it again.
installed=""
for attempt in 1 2 3; do
  if yes | "$SDK/cmdline-tools/latest/bin/sdkmanager" --install "$IMAGE" "emulator" "platform-tools" > "$OUT/sdkmanager-$attempt.log" 2>&1; then
    installed=yes
    break
  fi
  echo "::warning::Installing $IMAGE and the emulator failed (attempt $attempt of 3): $(grep -iE 'error|warning' "$OUT/sdkmanager-$attempt.log" | head -n 3 | tr '\n' ' ')"
  rm -rf "$SDK/.temp" # sdkmanager's half-finished downloads
  sleep $((attempt * 15))
done
if [ -z "$installed" ]; then
  echo "::error::Could not install $IMAGE and the emulator"
  tail -n 40 "$OUT/sdkmanager-3.log"
  exit 1
fi
echo no | "$SDK/cmdline-tools/latest/bin/avdmanager" create avd --force -n jarvis-test -k "$IMAGE" -d pixel_6
set -o pipefail
if ! "$SDK/emulator/emulator" -list-avds | grep -qx jarvis-test; then
  echo "::error::avdmanager did not create the AVD where the emulator looks ($ANDROID_AVD_HOME)"
  ls -la "$ANDROID_AVD_HOME" "$HOME/.android" "$HOME/.config/.android" 2>&1 || true
  exit 1
fi
# Some images come with a data partition too small to install the (debug, unshrunk) APK next to
# the preinstalled apps ("Requested internal only, but not enough space").
CONFIG="$ANDROID_AVD_HOME/jarvis-test.avd/config.ini"
sed -i '/^disk.dataPartition.size=/d' "$CONFIG"
echo "disk.dataPartition.size=6G" >> "$CONFIG"
ls -l /dev/kvm || echo "::warning::/dev/kvm is missing: the emulator will be very slow"
"$SDK/emulator/emulator" -accel-check || true
echo "::endgroup::"

echo "::group::Boot the emulator"
"$SDK/emulator/emulator" -avd jarvis-test -no-window -no-audio -no-boot-anim -no-snapshot \
  -gpu "$GPU" -camera-back none -camera-front none -memory 3072 -cores 3 \
  > "$OUT/emulator.log" 2>&1 &
EMULATOR_PID=$!
LOGCAT_PID=""
cleanup() {
  [ -n "$LOGCAT_PID" ] && kill "$LOGCAT_PID" 2>/dev/null || true
  kill "$EMULATOR_PID" 2>/dev/null || true
}
trap cleanup EXIT

booted=""
for _ in $(seq 1 200); do # up to 10 minutes
  if ! kill -0 "$EMULATOR_PID" 2>/dev/null; then
    echo "::error::The emulator exited while booting"; tail -80 "$OUT/emulator.log"; exit 1
  fi
  if [ "$(timeout 10 "$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
    booted=yes; break
  fi
  sleep 3
done
if [ -z "$booted" ]; then
  echo "::error::The emulator did not finish booting in 10 minutes"; tail -80 "$OUT/emulator.log"; exit 1
fi
# System services keep starting for a while after sys.boot_completed ("cmd: Failure calling service
# settings"), so setup commands are retried.
device_setup() {
  for _ in $(seq 1 20); do
    if timeout 30 "$ADB" shell "$@"; then return 0; fi
    sleep 3
  done
  echo "::error::'adb shell $*' kept failing"
  return 1
}
timeout 30 "$ADB" shell getprop ro.build.version.release
timeout 30 "$ADB" shell getconf PAGE_SIZE || true
timeout 30 "$ADB" shell df -h /data || true
device_setup settings put global window_animation_scale 0
device_setup settings put global transition_animation_scale 0
device_setup settings put global animator_duration_scale 0
device_setup settings put system screen_off_timeout 1800000
device_setup svc power stayon true
device_setup input keyevent 82
# Some Android 17 emulator images refuse every app install: system_server is denied the
# GET_USAGE_STATS app-op while it checks free space ("android from uid 1000 not allowed to perform
# GET_USAGE_STATS"). Allowing that app-op for the system fixes it.
timeout 30 "$ADB" shell appops set --uid android GET_USAGE_STATS allow || true
timeout 30 "$ADB" shell appops set android GET_USAGE_STATS allow || true
timeout 30 "$ADB" logcat -c || true
"$ADB" logcat -v threadtime > "$OUT/logcat.txt" 2>&1 &
LOGCAT_PID=$!
echo "::endgroup::"

# The Android 17 emulator now and then drops `adb shell cmd` connections ("cmd: Failure calling
# service package: Broken pipe"), and Gradle then reports success without running anything. A run
# that failed to install the APKs is retried; the test itself is never re-run once it started.
status=0
for attempt in 1 2 3; do
  status=0
  timeout 1200 ./gradlew :app:connectedDebugAndroidTest --console=plain 2>&1 | tee "$OUT/gradle-test-$attempt.log" || status=$?
  [ "$status" -eq 124 ] && echo "::error::The instrumented tests did not finish within 20 minutes"
  if grep -q "Failed to install APK" "$OUT/gradle-test-$attempt.log"; then
    echo "::warning::Installing the APKs on the emulator failed (attempt $attempt of 3)"
    status=1
    sleep 15
    continue
  fi
  break
done

if [ "$status" -ne 0 ]; then
  echo "::group::Logcat (Jarvis, tests, crashes)"
  grep -E "Jarvis|JarvisE2E|TestRunner|AndroidRuntime|MediaProjection|CCodec|MediaCodec|ActivityManager: (Start|Process|Force)|FATAL|ANR" "$OUT/logcat.txt" | tail -400 || true
  echo "::endgroup::"
fi
# Gradle reports success when the APKs fail to install and no test runs, so count the tests too.
python3 scripts/junit_summary.py --min-tests 1 app/build/outputs/androidTest-results || status=1
exit "$status"
