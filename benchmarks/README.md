# Benchmarks

- `run_device_bench.py`: real device measurements via Python SDK (ping/health/dump compact ratio/find/observe screenshot+OCR/batch vs single/workflow/device memory). Requires an attached bridge; errors are reported, never faked.
  ```sh
  PYTHONPATH=sdk/python python3 benchmarks/run_device_bench.py --serial 127.0.0.1:5555 --iterations 5 --output /tmp/codex-bench.json
  ```
- `CodexOfflineBenchmarkTest` (`app/src/test/kotlin/com/kaori/codex/benchmark/`): JVM pure-model benchmark (compact vs full size, selector, diff, ref assignment).
  ```sh
  ./gradlew --no-daemon :app:testDebugUnitTest --tests "*CodexOfflineBenchmarkTest" --info | grep BENCH
  ```
- `apk_size.sh`: debug APK size and largest zip entries.

No real device was available in the implementation environment, so device benchmark numbers were not generated. The offline benchmark is runnable and prints actual host measurements.
