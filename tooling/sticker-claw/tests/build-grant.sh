#!/bin/bash
# Disposable AOSP userdebug pair. Only the isolated Assistant copy gets the helper's test pin.
set -euo pipefail
umask 077
cd "$(dirname "$0")/../../.."
source scripts/android-env.sh
dest=$(mktemp -d "${1:?Pass an existing private output directory}/grant.XXXXXXXX")
dest=$(cd "$dest" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
export ANDROID_HOME="$SDK" PATH="$JDK/bin:$PATH"
STICKER_KS_PASS=$(python3 -c 'import secrets; print(secrets.token_hex(16))')
export STICKER_KS_PASS
key="$work/fixture.jks"
keytool -genkeypair -keystore "$key" -alias fixture -dname CN=Fixture -validity 1 \
  -keyalg RSA -storepass:env STICKER_KS_PASS -keypass:env STICKER_KS_PASS
keytool -exportcert -alias fixture -keystore "$key" -storepass:env STICKER_KS_PASS > "$work/helper.der"
mkdir -p "$work/system/"{agent-app,assistant,audio-engine} "$work/out/development-signing" \
  "$work/tooling/sticker-claw/recognition/media"
cp -R system/assistant/{src,assets,res,broker,scripts,AndroidManifest.xml,build.sh,build-audio-client.sh} "$work/system/assistant"
cp -R system/agent-app/scripts "$work/system/agent-app/"
cp tooling/sticker-claw/verify-signature.sh "$work/tooling/sticker-claw/"
cp -R tooling/sticker-claw/recognition/media/{AndroidManifest.xml,build.sh,src,webview} "$work/tooling/sticker-claw/recognition/media/"
for source in scripts tooling/app-kit system/{surfaces,audio-engine/client,audio-engine/contract,agent-app/src,agent-app/node_modules}; do
  ln -s "$PWD/$source" "$work/$source"
done
for material in out/development-signing/{platform.pk8,platform.x509.pem}; do
  if [ -f "$material" ]; then cp "$material" "$work/out/development-signing/"; fi
done
if [ -d out/toolchains ]; then ln -s "$PWD/out/toolchains" "$work/out/toolchains"; fi
cd "$work"
python3 - <<'PY'
import hashlib
from pathlib import Path
import re
src = Path('system/assistant/src/org/agentos/assistant/StickerMediaScope.java')
pin = hashlib.sha256(Path('helper.der').read_bytes()).hexdigest()
code, count = re.subn(r'\bString CERT = "[0-9a-f]{64}";', f'String CERT = "{pin}";', src.read_text())
if count != 1:
    raise SystemExit('Expected a single pin in test copy')
src.write_text(code)
PY
bash tooling/sticker-claw/recognition/media/build.sh "$dest" "$key"
unset STICKER_KS_PASS
bash system/assistant/build.sh --apk-only
cp system/assistant/out/AgentOSAssistant.apk "$dest/"
cd "$dest"
shasum -a 256 *.apk
pwd
