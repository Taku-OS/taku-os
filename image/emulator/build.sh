#!/bin/bash
# Compatibility entry; device-specific assembly lives with its device pack.
set -euo pipefail
exec bash /taku/image/devices/emu64a/build.sh "$@"
