#!/usr/bin/env bash
set -euo pipefail

emulator="${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK directory}/emulator/emulator"
"$emulator" -accel-check
printf 'no\n' | avdmanager create avd -n ocr_test_avd -k "system-images;android-34;google_apis;x86_64" --force
log="$(mktemp "${TMPDIR:-/tmp}/nutritioninfo-emulator.XXXXXX")"
nohup "$emulator" -avd ocr_test_avd -port 5554 -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect >"$log" 2>&1 &
pid=$!

if timeout 180s bash -c '
  while kill -0 "$1" 2>/dev/null; do
    boot_completed=$(adb -s emulator-5554 shell -T getprop sys.boot_completed 2>/dev/null) || boot_completed=
    if [[ $boot_completed == 1 ]]; then
      exit 0
    fi
    sleep 2
  done
  exit 1
' bash "$pid"; then
  printf 'Android emulator emulator-5554 is ready. Log: %s\n' "$log"
else
  status=$?
  if kill -0 "$pid" 2>/dev/null; then
    kill "$pid" 2>/dev/null || true
  fi
  printf 'Android emulator did not boot (exit %s). Log: %s\n' "$status" "$log" >&2
  tail -n 50 "$log" >&2
  exit "$status"
fi
