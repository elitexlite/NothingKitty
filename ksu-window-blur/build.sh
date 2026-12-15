#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
output="${1:-$repo_root/window-blur.zip}"
if [[ "$output" != /* ]]; then
  output="$PWD/$output"
fi

mkdir -p "$(dirname "$output")"
rm -f "$output"
(
  cd "$repo_root/ksu-window-blur"
  zip -q -9 "$output" module.prop system.prop
)
unzip -t "$output"
