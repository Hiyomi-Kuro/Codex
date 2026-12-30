"""Command line entry point for the Codex Android Bridge SDK."""

from __future__ import annotations

import argparse
import json
import sys
from typing import Any, Dict, List

from .client import AndroidBridge


def _print(value: Any) -> None:
    if hasattr(value, "to_json"):
        print(value.to_json(indent=2))
    else:
        print(json.dumps(value, ensure_ascii=False, indent=2))


def main(argv: List[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="codex-android", description="Codex Android Bridge CLI")
    parser.add_argument("--adb", default="adb", help="adb executable path")
    parser.add_argument("--serial", default=None, help="adb serial (e.g. 127.0.0.1:5555)")
    parser.add_argument("--local-port", type=int, default=None, help="optional loopback JSON server port")
    parser.add_argument("--local-token", default=None, help="optional loopback JSON server token")
    sub = parser.add_subparsers(dest="command", required=True)

    tools_parser = sub.add_parser("tools", help="List bridge tools and schemas")
    tools_parser.add_argument("--category", default=None)
    tools_parser.add_argument("--json", action="store_true")

    call_parser = sub.add_parser("call", help="Invoke one tool")
    call_parser.add_argument("tool")
    call_parser.add_argument("args", nargs="?", default="{}", help="JSON object or @file")

    sub.add_parser("ping", help="Ping the bridge")
    sub.add_parser("capabilities", help="Show protocol capabilities")
    sub.add_parser("health", help="Show bridge health")
    sub.add_parser("stats", help="Show performance stats")

    observe_parser = sub.add_parser("observe", help="Run ui.observe with compact output")
    observe_parser.add_argument("--screenshot", action="store_true")
    observe_parser.add_argument("--annotations", action="store_true")
    observe_parser.add_argument("--ocr", default="auto")

    get_parser = sub.add_parser("file-get", help="Download an app-storage file using chunked reads")
    get_parser.add_argument("path")
    get_parser.add_argument("destination")

    put_parser = sub.add_parser("file-put", help="Upload a local file using chunked writes")
    put_parser.add_argument("source")
    put_parser.add_argument("path")
    put_parser.add_argument("--overwrite", action="store_true")

    run_parser = sub.add_parser("workflow-run", help="Run a saved workflow and wait for completion")
    run_parser.add_argument("id")
    run_parser.add_argument("--timeout", type=float, default=120.0)

    args = parser.parse_args(argv)
    bridge = AndroidBridge(
        adb_path=args.adb,
        serial=args.serial,
        local_port=args.local_port,
        local_token=args.local_token,
    )
    try:
        if args.command == "tools":
            if args.json:
                _print(bridge.tools_catalog_response())
            else:
                for tool in bridge.list_tools(category=args.category):
                    print(f"{tool.name}\t{tool.category}\t{tool.summary}")
        elif args.command == "call":
            raw = args.args
            if raw.startswith("@"):
                with open(raw[1:], "r", encoding="utf-8") as handle:
                    raw = handle.read()
            payload: Dict[str, Any] = json.loads(raw)
            _print(bridge.request(args.tool, payload))
        elif args.command == "ping":
            _print(bridge.ping())
        elif args.command == "capabilities":
            _print(bridge.capabilities())
        elif args.command == "health":
            _print(bridge.health())
        elif args.command == "stats":
            _print(bridge.stats())
        elif args.command == "observe":
            _print(
                bridge.call(
                    "ui.observe",
                    accessibility=True,
                    screenshot=args.screenshot,
                    ocr=args.ocr,
                    annotations=args.annotations,
                    compact=True,
                )
            )
        elif args.command == "file-get":
            _print(bridge.download_file(args.path, args.destination))
        elif args.command == "file-put":
            _print(bridge.upload_file(args.path, args.source, overwrite=args.overwrite))
        elif args.command == "workflow-run":
            result = bridge.run_workflow(args.id)
            run_id = str(result.get("runId"))
            final = bridge.wait_workflow(run_id, timeout=args.timeout)
            _print(final)
            if final.get("status") != "completed":
                return 1
        return 0
    finally:
        bridge.close()


if __name__ == "__main__":
    sys.exit(main())
