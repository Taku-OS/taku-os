#!/bin/bash
# Verify an APK against the companion certificate embedded in this Assistant checkout.
set -euo pipefail
apk="${1:?Usage: verify-signature.sh FILE.apk}"
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
bt="$sdk/build-tools/${BUILD_TOOLS_VERSION:-36.0.0}"
src="$(cd "$(dirname "$0")"/../../system/assistant/src/org/agentos/assistant && pwd)"
pkg=$("$bt/aapt" dump badging "$apk" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")
case "$pkg" in
    ai.taku.lab.claw) source="$src/ClawExportProvider.java"; field=PREVIEW_CERT ;;
    ai.taku.lab.stickermedia) source="$src/StickerMediaScope.java"; field=CERT ;;
    *) echo "Unknown claw companion package" >&2; exit 1 ;;
esac
pin=$(python3 - "$source" "$field" <<'PY'
from pathlib import Path
import re
import sys
(pin,) = re.findall(r'\bString\s+' + sys.argv[2] + r'\s*=\s*"([a-f0-9]{64})";', Path(sys.argv[1]).read_text())
print(pin)
PY
)
signed=$("$bt/apksigner" verify --print-certs "$apk" | sed -n 's/^Signer #[0-9][0-9]* certificate SHA-256 digest: //p')
if [[ "$signed" != "$pin" ]]; then
    echo "$pkg signer does not match Assistant pin $field" >&2
    exit 1
fi
"$bt/zipalign" -c -P 16 4 "$apk"
echo "Verified $pkg $signed"
