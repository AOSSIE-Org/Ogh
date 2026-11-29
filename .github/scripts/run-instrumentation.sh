#!/usr/bin/env bash
set -euo pipefail

adb install -r -t androidApp/build/outputs/apk/androidTest/debug/androidApp-debug-androidTest.apk
instrument_output=$(
  adb shell am instrument -w \
    -e package org.aossie.ogh.testing \
    org.aossie.ogh.test/androidx.test.runner.AndroidJUnitRunner
)
printf '%s\n' "$instrument_output"
printf '%s\n' "$instrument_output" | tr -d '\r' | grep -qE '^OK \([1-9][0-9]* tests?\)$'
