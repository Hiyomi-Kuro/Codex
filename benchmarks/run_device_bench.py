#!/usr/bin/env python3
"""Repeatable device benchmark for the Codex Android Bridge.

Requires a real device running the bridge (adb connected). Reports failures per
benchmark instead of fabricating measurements.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
from typing import Any, Callable, Dict, List

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
SDK = os.path.join(ROOT, "sdk", "python")
if SDK not in sys.path:
    sys.path.insert(0, SDK)

from codex_android import AndroidBridge  # noqa: E402


def timed(fn: Callable[[], Any], iterations: int) -> Dict[str, Any]:
    durations: List[float] = []
    last = None
    for _ in range(max(1, iterations)):
        started = time.perf_counter()
        last = fn()
        durations.append((time.perf_counter() - started) * 1000.0)
    durations.sort()
    middle = durations[len(durations) // 2]
    return {
        "ms": round(middle, 3),
        "minMs": round(min(durations), 3),
        "maxMs": round(max(durations), 3),
        "iterations": len(durations),
        "_result": last,
    }


def safe(name: str, fn: Callable[[], Dict[str, Any]]) -> Dict[str, Any]:
    try:
        return fn()
    except Exception as exc:  # report truthfully
        return {"benchmark": name, "error": str(exc)}


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", default=None)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--iterations", type=int, default=5)
    parser.add_argument("--output", default=None)
    args = parser.parse_args()
    phone = AndroidBridge(adb_path=args.adb, serial=args.serial)
    results: Dict[str, Any] = {"device": {}, "benchmarks": {}}

    def ping_latency() -> Dict[str, Any]:
        stats = timed(lambda: phone.ping(), args.iterations)
        stats.pop("_result", None)
        return stats

    def health_latency() -> Dict[str, Any]:
        stats = timed(lambda: phone.health(), args.iterations)
        stats.pop("_result", None)
        return stats

    def dump_benchmark() -> Dict[str, Any]:
        full_timing = timed(lambda: phone.call("ui.dump", {"mode": "full"}), args.iterations)
        compact_timing = timed(
            lambda: phone.call("ui.dump", {"mode": "compact", "limit": 80}), args.iterations
        )
        full = full_timing.pop("_result")
        compact = compact_timing.pop("_result")
        full_size = len(full.to_json(separators=(",", ":")))
        compact_size = len(compact.to_json(separators=(",", ":")))
        full_timing.update({
            "outputBytes": full_size,
            "nodes": full.count,
        })
        compact_timing.update({
            "outputBytes": compact_size,
            "compactLines": compact.count,
            "compressionRatioVsFull": round(1 - compact_size / full_size, 4) if full_size else None,
        })
        return {"full": full_timing, "compact": compact_timing}

    def find_selector() -> Dict[str, Any]:
        stats = timed(
            lambda: phone.call("ui.find_all", {"selector": "//*[@clickable='true']", "limit": 20}, _raise_on_error=False),
            args.iterations,
        )
        result = stats.pop("_result")
        stats["scannedOk"] = bool(result.get("ok"))
        stats["count"] = result.get("count")
        return stats

    def observe_benchmark() -> Dict[str, Any]:
        base = timed(
            lambda: phone.call("ui.observe", {"accessibility": True, "compact": True, "ocr": "false"}),
            args.iterations,
        )
        result = base.pop("_result")
        base["screenshot"] = False
        base["ocr"] = False
        base["accessibilityCount"] = result.get("accessibility", {}).get("count")
        for label, kwargs in (
            ("screenshot", {"accessibility": False, "screenshot": True, "ocr": "false"}),
            ("screenshot+annotations", {"accessibility": True, "screenshot": True, "annotations": True, "compact": True, "max_dimension": 960}),
            ("ocr", {"accessibility": False, "screenshot": False, "ocr": "true"}),
        ):
            try:
                stats = timed(lambda: phone.call("ui.observe", kwargs), max(1, args.iterations // 2 or 1))
                value = stats.pop("_result")
                media = value.get("screenshot") or value.get("annotations") or {}
                stats["path"] = media.get("path")
                stats["mediaBytes"] = media.get("size")
                base[label] = stats
            except Exception as exc:
                base[label] = {"error": str(exc)}
        return base

    def batch_vs_individual() -> Dict[str, Any]:
        tool = "device.battery"
        singles = timed(lambda: phone.call(tool), args.iterations)
        singles.pop("_result", None)
        calls = [{"tool": tool, "args": {}} for _ in range(5)]
        batch_timing = timed(lambda: phone.call("tools.batch", {"calls": calls}), args.iterations)
        batch_result = batch_timing.pop("_result")
        batch_timing["calls"] = len(calls)
        batch_timing["ok"] = bool(batch_result.get("ok"))
        return {"individualOneCall": singles, "batchFiveCalls": batch_timing}

    def workflow_overhead() -> Dict[str, Any]:
        definition = """
name: bench
steps:
  - tool: device.battery
  - tool: device.memory
"""
        started = time.perf_counter()
        run = phone.run_workflow(definition=definition, wait=True, wait_ms=15000)
        elapsed = (time.perf_counter() - started) * 1000.0
        return {
            "ms": round(elapsed, 3),
            "runId": run.get("runId"),
            "status": run.get("status"),
            "executedSteps": run.get("executedSteps"),
        }

    results["device"] = safe("device_info", lambda: {
        "info": phone.call("device.info").to_dict(),
        "memory": phone.call("device.memory").to_dict(),
        "stats": phone.stats().to_dict(),
    })
    results["benchmarks"] = {
        "ping": safe("ping", ping_latency),
        "health": safe("health", health_latency),
        "uiDump": safe("uiDump", dump_benchmark),
        "uiFind": safe("uiFind", find_selector),
        "uiObserve": safe("uiObserve", observe_benchmark),
        "batchVsSingle": safe("batchVsSingle", batch_vs_individual),
        "workflowOverhead": safe("workflowOverhead", workflow_overhead),
    }
    phone.close()
    text = json.dumps(results, ensure_ascii=False, indent=2)
    if args.output:
        with open(args.output, "w", encoding="utf-8") as handle:
            handle.write(text)
    print(text)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
