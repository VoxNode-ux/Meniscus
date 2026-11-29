#!/usr/bin/env bash
# API 37 emulators report sys.boot_completed BEFORE the package service answers. Installing the test APK
# in that window fails ("Can't find service: package") yet Gradle can still end BUILD SUCCESSFUL with 0 tests.
# `pm path android` prints "package:..." only once the service really answers; require that twice, 15 s apart.
set -u
adb wait-for-device
deadline=$((SECONDS + 300)); good=0; out=""
while [ "$SECONDS" -lt "$deadline" ]; do
  out="$(adb shell pm path android 2>&1 | tr -d '\r')"
  case "$out" in
    package:*) good=$((good + 1))
               if [ "$good" -ge 2 ]; then echo "package service ready"; exit 0; fi
               sleep 15 ;;
    *)         good=0; sleep 5 ;;
  esac
done
echo "package service never answered within 5 minutes; last output: $out"
exit 1
