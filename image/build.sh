#!/bin/bash
# Dispatch the selected device pack inside the isolated Linux builder.
set -euo pipefail
pack=${TAKU_DEVICE_PACK:-$(python3 -c "import json; print(json.load(open('/taku/image/build-config.json'))['devicePack'])")}
if [[ ! "$pack" =~ ^[a-z0-9][a-z0-9_-]*$ ]] || [[ ! -f "/taku/image/devices/$pack/build.sh" ]]; then
    echo "Unknown Taku device pack: $pack" >&2
    exit 2
fi
exec bash "/taku/image/devices/$pack/build.sh" "$@"
