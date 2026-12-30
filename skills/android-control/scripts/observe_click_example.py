#!/usr/bin/env python3
"""Minimal real SDK example: observe compact UI and click a ref inside the returned frame."""

import argparse
import os
import sys

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", ".."))
SDK = os.path.join(ROOT, "sdk", "python")
if SDK not in sys.path:
    sys.path.insert(0, SDK)

from codex_android import AndroidBridge  # noqa: E402


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--ref", required=True, help="Element reference such as e2")
    parser.add_argument("--target-package", default=None)
    args = parser.parse_args()
    phone = AndroidBridge()
    try:
        kwargs = {"accessibility": True, "screenshot": True, "annotations": True, "compact": True}
        if args.target_package:
            kwargs["target_package"] = args.target_package
        frame = phone.ui.observe(**kwargs)
        print(frame.accessibility.text)
        click_kwargs = {"ref": args.ref, "frame_id": frame.frame_id}
        if args.target_package:
            click_kwargs["target_package"] = args.target_package
        result = phone.ui.click(**click_kwargs)
        print("click:", result.executed, "verified:", result.verified)
        return 0 if result.ok else 1
    finally:
        phone.close()


if __name__ == "__main__":
    sys.exit(main())
