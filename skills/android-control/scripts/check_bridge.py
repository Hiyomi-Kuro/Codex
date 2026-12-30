#!/usr/bin/env python3
"""Check connectivity, protocol capabilities and bridge health."""

import json
import os
import sys

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", ".."))
SDK = os.path.join(ROOT, "sdk", "python")
if SDK not in sys.path:
    sys.path.insert(0, SDK)

from codex_android import AndroidBridge  # noqa: E402


def main() -> int:
    bridge = AndroidBridge()
    try:
        ping = bridge.ping()
        caps = bridge.capabilities()
        health = bridge.health()
        print(json.dumps({"ping": ping.to_dict(), "capabilities": caps.to_dict(), "health": health.to_dict()}, ensure_ascii=False, indent=2))
        return 0 if ping.ok else 1
    finally:
        bridge.close()


if __name__ == "__main__":
    sys.exit(main())
