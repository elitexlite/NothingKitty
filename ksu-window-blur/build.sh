#!/usr/bin/env bash
# Zips this module for KernelSU / Magisk / APatch / WeaveMask.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
out="${1:-$here/../window-blur.zip}"
case "$out" in /*) ;; *) out="$PWD/$out" ;; esac

mkdir -p "$(dirname "$out")"
rm -f "$out"
(cd "$here" && zip -q -r -X -9 "$out" module.prop system.prop customize.sh service.sh action.sh nkblur.sh webroot)
unzip -tq "$out"
for f in module.prop system.prop nkblur.sh webroot/index.html; do unzip -l "$out" "$f" >/dev/null; done
echo "$out"
