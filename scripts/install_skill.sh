#!/usr/bin/env bash
# Install the android-control skill into the local Codex/OpenCode skills directory.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TARGET_BASE="${CODEX_HOME:-$HOME/.codex}/skills"
mkdir -p "$TARGET_BASE"
rm -rf "$TARGET_BASE/android-control"
cp -a "$ROOT/skills/android-control" "$TARGET_BASE/android-control"
echo "Installed android-control skill to $TARGET_BASE/android-control"
echo "Example prompt: use the android-control skill to inspect the current Android screen."
