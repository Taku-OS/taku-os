# SPDX-License-Identifier: Apache-2.0
"""Repackage the original engine as a same-version replacement for hardened development builds."""
import hashlib
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile


ROOT = Path(__file__).resolve().parents[2]
OUTPUT = ROOT / 'system/audio-engine/out'
BASE = '0f8d508b'


def payload(apk):
    with zipfile.ZipFile(apk) as archive:
        return {entry: hashlib.sha256(archive.read(entry)).hexdigest()
                for entry in archive.namelist()
                if entry != 'AndroidManifest.xml' and not entry.startswith('META-INF/')}


def main():
    original = OUTPUT / 'Pixel-v5.apk'
    if not original.is_file():
        raise SystemExit('Save the original system APK as system/audio-engine/out/Pixel-v5.apk first.')
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        source = subprocess.check_output(['git', 'archive', BASE, 'scripts', 'system/audio-engine'], cwd=ROOT)
        subprocess.run(['tar', '-xf', '-', '-C', tmp], input=source, check=True)
        for sub in ('system/audio-engine/out/downloads', 'system/audio-engine/out/network', 'out/development-signing'):
            if (ROOT / sub).is_dir():
                shutil.copytree(ROOT / sub, work / sub)
        manifest = work / 'system/audio-engine/AndroidManifest.xml'
        text = manifest.read_text()
        if text.count('versionCode="5"') != 1:
            raise SystemExit('Unexpected base manifest.')
        manifest.write_text(text.replace('versionCode="5"', 'versionCode="6"'))
        subprocess.run(['bash', 'system/audio-engine/build.sh', '--with-tts'], cwd=work, check=True)
        apk = work / 'system/audio-engine/out/TakuAudioEngine.apk'
        if payload(apk) != payload(original):
            raise SystemExit('Payload mismatch. Check the baseline and toolchain before installing.')
        shutil.copyfile(apk, OUTPUT / 'TakuAudioEngine-v5-code6.apk')
        print('Verified original payload. Android versionCode stays at 6.')


if __name__ == '__main__':
    main()
