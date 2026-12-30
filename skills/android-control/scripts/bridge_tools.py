#!/usr/bin/env python3
"""List bridge tools or invoke one tool from the command line."""

import argparse
import json
import os
import sys

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", ".."))
SDK = os.path.join(ROOT, "sdk", "python")
if SDK not in sys.path:
    sys.path.insert(0, SDK)

from codex_android import AndroidBridge  # noqa: E402


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--category", default=None)
    parser.add_argument("--call", default=None, help="Tool name to invoke")
    parser.add_argument("--args", default="{}", help="JSON object of tool arguments")
    parser.add_argument("--schema", action="store_true", help="Show full JSON schema for selected tools")
    args = parser.parse_args()
    bridge = AndroidBridge()
    try:
        if args.call:
            payload = json.loads(args.args)
            result = bridge.request(args.call, payload)
            print(result.to_json(indent=2))
            return 0 if result.get("ok") else 1
        for tool in bridge.list_tools(category=args.category):
            print(f"{tool.name}\t{tool.category}\t{tool.summary}")
            if args.schema:
                print(json.dumps(tool.raw.get("params", {}), ensure_ascii=False, indent=2))
        return 0
    finally:
        bridge.close()


if __name__ == "__main__":
    sys.exit(main())
