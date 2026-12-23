from pathlib import Path
root = Path(__file__).resolve().parents[4]
app = root / 'system/shopping-observer'
for name in ('build.sh', 'pixel-compat/build.sh', 'pixel-compat/generate.py', 'Android.bp', 'AndroidManifest.xml'):
    source = (app / name).read_text()
    assert 'proactivity/client' not in source and 'proactivity/contract' not in source
    assert 'taku-proactivity-client' not in source and 'org.agentos.proactivity' not in source
assert 'ReminderConnection.java' not in (app / 'pixel-compat/build.sh').read_text(), 'Pixel must not override authorization'
assert not list((app / 'pixel-compat/src').rglob('*.java')), 'Pixel must use shared notification and callback implementation'
print('Pixel uses mainline event bus and shared Island v2 delivery; no legacy host or auth overlay')
