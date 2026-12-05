#!/usr/bin/env bash
set -euo pipefail

TEST_SRC_DIR="androidApp/src/androidTest"

if [ ! -d "$TEST_SRC_DIR" ]; then
  echo "Test source directory not found: ${TEST_SRC_DIR}" >&2
  exit 1
fi

expected_tests=$(
  { find "$TEST_SRC_DIR" -type f \( -name '*.kt' -o -name '*.java' \) -exec \
      grep -hE '^[[:space:]]*@Test([[:space:](]|$)' {} + || true; } | wc -l | tr -d '[:space:]'
)

if [ "$expected_tests" -lt 1 ]; then
  echo "No @Test methods found under ${TEST_SRC_DIR}" >&2
  exit 1
fi

adb install -r -t androidApp/build/outputs/apk/androidTest/debug/androidApp-debug-androidTest.apk
instrument_output=$(
  adb shell am instrument -w -r \
    -e package org.aossie.ogh.testing \
    org.aossie.ogh.test/androidx.test.runner.AndroidJUnitRunner
)
printf '%s\n' "$instrument_output"

clean_output=$(printf '%s\n' "$instrument_output" | tr -d '\r')
passed_tests=$(printf '%s\n' "$clean_output" | grep -cE '^INSTRUMENTATION_STATUS_CODE: 0$' || true)

if ! printf '%s\n' "$clean_output" | grep -qE "^OK \(${expected_tests} tests?\)$"; then
  echo "Expected summary 'OK (${expected_tests} tests)' not found." >&2
  exit 1
fi

if [ "$passed_tests" -ne "$expected_tests" ]; then
  echo "Expected ${expected_tests} passing tests, but only ${passed_tests} executed and passed." >&2
  exit 1
fi
