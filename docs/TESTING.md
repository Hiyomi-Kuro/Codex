# Testing

## Commands

```sh
# Tool catalog/docs consistency
python3 scripts/generate_docs.py --check

# JVM unit tests (Android SDK needed; no device)
./gradlew --no-daemon :app:testDebugUnitTest

# Python SDK tests (fake adb runner + real loopback socket; no device)
cd sdk/python && python3 -m unittest discover -s tests -v

# Build APK
./gradlew --no-daemon :app:assembleDebug

# Instrumentation tests (real device/emulator required)
./gradlew --no-daemon :app:connectedDebugAndroidTest
```

On this implementation host, Gradle required a JDK (the system `java` was a JRE-only install, so Gradle's downloaded JDK was used) and the proxy CA truststore. The `scripts/run_all_tests.sh` wrapper runs docs check, Python tests and Gradle tests when `ANDROID_HOME` is set.

## Test Coverage (JVM)

- `CodexProtocolTest`: envelope/error objects, JSON Schema validation/defaults/ranges/enums/nested objects, full 155-tool catalog metadata, typed `CodexArgs`.
- `CodexExecutionQueueTest`: idempotent duplicate caching, requestId conflict, non-idempotent re-execution, timeout (`outcomeUnknown`), cancellation, write-lane serialization.
- `UiModelTest`: deterministic refs, compact lines, bounds normalization, tree traversal, snapshot diff/dedup/changed attributes.
- `CodexSelectorTest`: legacy exact/fuzzy/contains/regex/case sensitivity, state flags/bounds, ref/package/index, structured AND/OR/NOT/relative parent/child/ancestor/sibling, XPath attribute/function/position/not.
- `UiRefRegistryTest`: ref resolution, stale after fingerprint/rotation/package/window/node removal, wrong/unknown frame, bounded snapshots.
- `CodexEventBusTest`: type/package/text filter, cursor, debounce/merge, bounded buffer, unsubscribe errors, long-poll wake/timeout, appeared/disappeared derivation, await sequence.
- `CodexImageDiffTest` + MarkSelector test: pixel diff/bbox/threshold/identical, duplicate/invisible/tiny/container mark filtering.
- `MiniYamlTest`, `WorkflowExpressionTest`, `WorkflowEngineTest`: YAML/JSON parsing/emission, interpolation/type preservation, conditions/branches/loops/break/continue, prompt example workflow, assertions, safe-only retries, timeout, cancel, pause/resume, outputs/steps, validation.
- Existing coordinate/OCR/gesture verification tests remain unchanged and passing.

## Test Coverage (Instrumentation, device required)

`app/src/androidTest/kotlin/com/kaori/codex/bridge/CodexBridgeInstrumentedTest.kt` covers app-storage file write/chunk/backup/zip traversal rejection and workflow store validation using a real Android `Context`. These are compiled with `assembleDebugAndroidTest` and run on device with `connectedDebugAndroidTest`.

## Not Verifiable Without a Device

Real Accessibility tree behavior, gestures, screenshots/OCR/template matching, Shizuku, screenrecord/stream, PackageInstaller confirmation, ADB settings/brightness, logcat subscriptions and UI dashboard interactions require a real Android device/emulator. No fake device results are generated; unsupported/unavailable backends return structured errors.

## Actual Results in This Environment

- `python3 scripts/generate_docs.py --check`: passed.
- `./gradlew :app:testDebugUnitTest`: 86 tests, 0 failures/errors.
- `cd sdk/python && python3 -m unittest discover -s tests -v`: 10 tests, 0 failures/errors.
- `./gradlew :app:assembleDebug`: succeeded; APK 52,076,006 bytes (49.66 MiB).
- `./gradlew :app:assembleDebugAndroidTest`: succeeded (app-debug-androidTest.apk 363,313 bytes; instrumentation tests compiled, not executed because no device was attached).
- TypeScript SDK tests could not be executed on this host because Node.js/npm/tsc are not installed; source, `package.json`, `tsconfig.json` and tests are provided and mirror the tested Python SDK behavior. Run `cd sdk/typescript && npm install && npm test` where Node 18+ is available.
- No real-device end-to-end validation was possible; see `docs/COMPATIBILITY.md`.
