#!/bin/bash
# Both APK variants must use the same authorization, card and privacy boundaries.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
python3 "$HERE/tests/test-mainline.py"
python3 "$HERE/../tests/test-observer-boundaries-host.py"
