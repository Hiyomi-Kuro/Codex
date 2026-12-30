# Benchmarks

Two layers are provided:

## 1. Device Bridge Benchmark (requires real device)

```sh
PYTHONPATH=sdk/python python3 benchmarks/run_device_bench.py --serial 127.0.0.1:5555 --iterations 5
```

Measures and prints JSON/table:
- Bridge latency (`ping`, `bridge.health`)
- `ui.dump` full vs compact timing and output size/compression ratio
- `ui.find` selector timing and `ui.observe` (accessibility / screenshot / OCR) timing
- screenshot capture/media file size
- `tools.batch` vs sequential single calls overhead
- workflow simple run latency and step overhead
- optional memory/stats snapshot from `bridge.stats` (device-reported heap via `device.memory`)
- APK size is measured outside by `benchmarks/apk_size.sh`

The script never fabricates numbers if a backend is unavailable; failures are reported in the JSON output.

## 2. Offline Model Benchmark (JVM, no device)

`app/src/test/kotlin/com/kaori/codex/benchmark/CodexOfflineBenchmarkTest.kt` benchmarks pure model operations on a synthetic 600-node UI snapshot:
- compact formatting/dump size vs full JSON size (compression ratio)
- selector evaluation (`codex.frontend` exact/contains/XPath)
- snapshot diff computation
- ref assignment/perception model cost
- UTF-8 JSON encode/decode cost

Run:

```sh
./gradlew --no-daemon :app:testDebugUnitTest --tests "*CodexOfflineBenchmarkTest" --info | grep "BENCH"
```

It prints `BENCH ...` lines with repeatable averages for this host; device timings must be collected on-target.

## APK Size

```sh
./gradlew --no-daemon :app:assembleDebug
./benchmarks/apk_size.sh
```
Prints APK bytes and per-file top entries from `unzip -l` (or `stat` if unzip is unavailable).

## Recorded Results in This Environment

Offline JVM model benchmark (host JDK 21, no device attached):

```text
BENCH ui_nodes=600 full_bytes=331286 compact_bytes=23129 compression=0.909
BENCH ref_assign_ms=0.090 compact_format_ms=2.013 selector_find_ms=80.308 diff_ms=6.235 json_serialize_ms=30.378
```

Debug APK (`:app:assembleDebug`): 52,076,006 bytes (49.66 MiB). Most size is the pre-existing ML Kit OCR native/model payload (`libmlkit_google_ocr_pipeline.so` + `assets/mlkit-google-ocr-models/*`); the new tool catalog asset is ~283 KB.

No device benchmark numbers were generated because no real Android device/emulator is attached to the implementation host.
