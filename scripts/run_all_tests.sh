#!/usr/bin/env bash
# Run JVM unit tests, catalog/doc consistency checks, and Python SDK tests.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

python3 scripts/generate_docs.py --check
PYTHONPATH=sdk/python python3 -m unittest discover -s sdk/python/tests -v

if [[ -n "${ANDROID_HOME:-}" ]]; then
  bash ./gradlew --no-daemon :app:testDebugUnitTest
else
  echo "ANDROID_HOME is not set; skipping Gradle unit tests."
  echo "Set ANDROID_HOME to an Android SDK with platform 36 and run: ./gradlew :app:testDebugUnitTest"
fi
