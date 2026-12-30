#!/usr/bin/env bash
# Print debug APK size and largest entries.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APK="${1:-$ROOT/app/build/outputs/apk/debug/app-debug.apk}"
if [[ ! -f "$APK" ]]; then
  echo "APK not found: $APK (run ./gradlew :app:assembleDebug first)" >&2
  exit 1
fi
bytes=$(stat -c%s "$APK")
echo "APK: $APK"
echo "Size bytes: $bytes ($(awk "BEGIN {printf \"%.2f\", $bytes/1048576}") MiB)"
if command -v unzip >/dev/null 2>&1; then
  echo "Largest entries:"
  unzip -l "$APK" | sort -k1,1nr | head -15
fi
