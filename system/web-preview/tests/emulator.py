"""Exercise the preinstalled CLI on a named disposable AVD. Requires adb and Pillow.

These synthetic host fixtures test the WebView, not Agent authorship. Each run uses
two new project IDs. Only its temporary command directory is removed afterwards.
"""
import argparse
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path
import re
import secrets
import shlex
import subprocess
import time

from PIL import Image

CLI = '/system_ext/bin/taku-web'
HEAD = """<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
<style>
  html,body { margin:0; width:100%; height:100%; touch-action:none; background:#122139 }
  body { display:grid; place-items:center }
  canvas { width:80vmin; height:80vmin }
  button { width:100%; height:100%; font-size:30px; border:0 }
</style><body>"""
BROKEN = HEAD + """<script>throw new Error('fixture_before_repair')</script>"""
CUBE = HEAD + """
<script type="module">
import * as THREE from '/vendor/three.module.min.js';
const renderer = new THREE.WebGLRenderer({preserveDrawingBuffer:true});
const gl = renderer.getContext();
if (THREE.REVISION !== '180' || !(gl instanceof WebGL2RenderingContext)) throw Error('wrong_runtime');
renderer.setSize(320,320,false);
document.body.append(renderer.domElement);
const scene = new THREE.Scene();
scene.background = new THREE.Color(0x122139);
const camera = new THREE.PerspectiveCamera(48,1,.1,10);
camera.position.z = 3;
const box = new THREE.Mesh(new THREE.BoxGeometry(),new THREE.MeshBasicMaterial({color:0x3054ca}));
box.rotation.set(.25,.4,0);
scene.add(box);
function draw() {
  renderer.render(scene,camera);
  const rgba = new Uint8Array(4);
  gl.readPixels(160,160,1,1,gl.RGBA,gl.UNSIGNED_BYTE,rgba);
  if (renderer.info.render.triangles < 1 || Math.max(...rgba.slice(0,3)) < 120)
    throw Error('missing_geometry');
}
draw();
console.log('webgl2_drawn');
let start, distance, tapped = false;
window.onpointerdown = e => { start = e.clientX; distance = 0; };
window.onpointermove = e => { distance = Math.max(distance,Math.abs(e.clientX-start)); };
window.onpointerup = e => {
  if (distance < 10) {
    tapped = true;
    console.log('tap_seen');
  } else if (tapped) {
    box.rotation.y += .4;
    box.material.color.setHex(0x22d588);
    draw();
    console.log('drag_seen');
  }
};
</script>"""
BUTTON = HEAD + """<button>Before</button>
<script>
document.querySelector('button').onclick = function () {
  this.style.background = '#e39339';
  this.innerText = 'After';
  console.log('button_changed');
};
</script>"""
BLOCKED = HEAD + """
<script>
for (const [name,url] of [
  ['other','https://app-PROJECT.invalid/parts/large.js'],
  ['network','https://external.invalid/denied'],
  ['file','file:///android_asset/three.module.min.js'],
  ['content','content://org.agentos.webpreview/denied']
]) {
  const script = document.createElement('script');
  script.onload = () => console.log(name+'_LEAK');
  script.onerror = () => console.log(name+'_blocked');
  script.src = url;
  document.body.append(script);
}
fetch('https://external.invalid/denied').then(() => console.log('fetch_LEAK'), () => console.log('fetch_blocked'));
</script>"""
TAP = [{'wait': 500}, {'tap': [360, 640]}, {'wait': 450}]
DRAG = [{'wait': 1200}, {'tap': [360, 640]}, {'wait': 200}, {'swipe': [360, 640, 220, 840, 400]}, {'wait': 500}]


def require(value, message):
    if not value:
        raise AssertionError(message)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--avd', required=True)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--through-assistant', action='store_true',
                        help='On a disposable test-keys userdebug AVD, exercise the UID 1000 gateway')
    args = parser.parse_args()
    if not re.fullmatch(r'emulator-[0-9]+', args.serial) or not re.fullmatch(r'[A-Za-z0-9._-]+', args.avd):
        parser.error('Use a named disposable emulator only')

    def adb(*command, data=None, code=0, reason=None):
        proc = subprocess.run(['adb', '-s', args.serial, *command], input=data, capture_output=True, timeout=75)
        diagnostics = (proc.stdout + proc.stderr).decode(errors='replace')
        if proc.returncode != code or (reason and reason not in diagnostics):
            raise AssertionError(f'{command} expected exit {code} {reason or ""}, got {proc.returncode}: {diagnostics[:1000]}')
        return proc.stdout

    system = False

    def shell(*words, **options):
        return adb('shell', '-T', *(['su', '1000'] if system else []), shlex.join(words), **options)

    lines = adb('emu', 'avd', 'name').decode().strip().splitlines()
    require(lines and lines[0].strip() == args.avd, 'Wrong AVD')
    require(shell('getprop', 'ro.kernel.qemu').strip() == b'1', 'Not an emulator')

    run_id = secrets.token_hex(6)
    if args.through_assistant:
        require(shell('getprop', 'ro.build.type').strip() == b'userdebug' and b'test-keys' in shell('getprop', 'ro.build.tags')
                and b'/system_ext/' in shell('pm', 'path', 'org.agentos.assistant')
                and shell('su', '1000', 'id', '-u').strip() == b'1000', 'Requires isolated SDK test image with Assistant')
        system = True
    root = ('/data/user/0/org.agentos.assistant/files/' if system else '/data/local/tmp/') + 'web-test-' + run_id
    primary, secondary = 'box-' + run_id, 'button-' + run_id
    output = args.output / run_id
    output.mkdir(parents=True)
    report = {'kind': 'synthetic-android-webview', 'steps': [], 'frames': {}, 'throughAssistant': system}
    print(f'WebView test evidence in {output}', flush=True)

    def write(name, value):
        payload = value if isinstance(value, bytes) else value.encode()
        shell('sh', '-c', 'cat > ' + shlex.quote(root + '/' + name), data=payload)

    def cli(action, *fields, code=0, reason=None):
        started = time.monotonic()
        raw = shell(CLI, action, *fields, code=code, reason=reason).decode().strip().splitlines()
        elapsed = round(1000 * (time.monotonic() - started))
        report['steps'].append({'action': action, 'exit': code, 'expectedError': reason, 'elapsedMs': elapsed})
        if code == 1:
            require(not any(line.startswith('taku-web-app:') for line in raw), 'Refusal generated a receipt')
            return
        if action == 'deliver':
            require(raw.pop() == f'taku-web-app:{fields[0]}@{fields[1]}', 'Bad receipt')
        result = json.loads(raw[-1])
        if fields:
            require(result['project'] == fields[0], 'Wrong project')
        return result

    def preview(label, project, revision, plan, passed, markers):
        path = f'{root}/{label}.jpg'
        info = cli('preview', project, revision, json.dumps(plan), path, code=0 if passed else 2)
        jpeg = shell('cat', path)
        (output / (label + '.jpg')).write_bytes(jpeg)
        logs, errors = info['logs'], info['errors']
        report['frames'][label] = {key: info[key] for key in ('project', 'revision', 'passed', 'logs', 'errors', 'gestures', 'frameChanged',
                                                                'actions', 'elapsedMs', 'cached')}
        report['frames'][label]['sha256'] = sha256(jpeg).hexdigest()
        print(label, logs, errors, flush=True)
        require(info['revision'] == revision and info['passed'] is passed and bool(errors) != passed, info)
        require(info['gestures'] == sum('wait' not in event for event in plan), info)
        require(all(marker in '\n'.join(logs + errors) for marker in markers), info)
        require('_LEAK' not in '\n'.join(logs + errors), info)
        with Image.open(BytesIO(jpeg)) as image:
            require(image.format == 'JPEG', 'Not a JPEG')
            width, height = image.size
            require(width > 100 and height > width, image.size)
            return image.convert('RGB').getpixel((width // 2, height // 2))

    report['runtime'] = cli('check')
    require(report['runtime']['three'] == '0.180.0', 'Unexpected Three.js version')
    shell('mkdir', '-m', '700', root)
    try:
        shell('mkdir', '-p', root + '/src/parts', root + '/bad', root + '/second')
        write('src/index.html', BROKEN)
        large = b"console.log('other_LEAK');/*" + b'0123456789' * 22631 + b'*/'
        write('src/parts/large.js', large)
        write('src/parts/empty.css', b'')
        write('bad/index.html', HEAD)
        cli('history', '../bad', code=1, reason='INVALID_PROJECT')
        shell('ln', '-s', '../src/parts/large.js', root + '/bad/copy.js')
        cli('save', primary, 'NEW', root + '/bad', code=1, reason='INVALID_FILE')
        cli('save', primary, 'NEW', root + '/src', code=0)
        history = cli('history', primary)
        first = history['current']
        require(history['history'] == [first], history)
        cli('save', primary, 'NEW', root + '/src', code=1, reason='REVISION_CONFLICT')
        cli('checkout', primary, first, root + '/edit')
        require(shell('cat', root + '/edit/parts/large.js') == large, 'Chunked round-trip failed')
        require(shell('cat', root + '/edit/parts/empty.css') == b'', 'Empty file changed')
        cli('checkout', primary, first, root + '/edit', code=1, reason='FileAlreadyExistsException')
        cli('deliver', primary, first, code=1, reason='TOUCH_PREVIEW_REQUIRED')
        preview('error', primary, first, TAP, False, ['fixture_before_repair'])
        cli('deliver', primary, first, code=1, reason='TOUCH_PREVIEW_REQUIRED')
        write('edit/index.html', HEAD + '<p>Static</p>')
        static = cli('save', primary, first, root + '/edit')['revision']
        preview('static', primary, static, TAP, True, [])
        require(not report['frames']['static']['frameChanged'], 'Static page unexpectedly changed')
        cli('deliver', primary, static, code=1, reason='TOUCH_PREVIEW_REQUIRED')
        evidence = root + '/archived.jpg'
        diagnostic = cli('evidence', primary, first, evidence)
        require(not diagnostic['passed'] and diagnostic['actions'] == TAP and diagnostic['elapsedMs'] > 0,
                'Missing failure evidence')
        require(shell('cat', evidence) == (output / 'error.jpg').read_bytes(), 'Recorded image changed')
        write('edit/index.html', CUBE)
        fixed = cli('save', primary, static, root + '/edit')['revision']
        require(first != fixed, 'Repair did not create a version')
        preview('cube', primary, fixed, [{'wait': 1200}], True, ['webgl2_drawn'])
        cli('deliver', primary, fixed, code=1, reason='TOUCH_PREVIEW_REQUIRED')
        r, g, b = preview('drag', primary, fixed, DRAG, True, ['webgl2_drawn', 'tap_seen', 'drag_seen'])
        require(g > 130 and g > r + 50 and g > b + 20, 'Expected green geometry at image center')
        cli('deliver', primary, fixed)
        cli('restore', primary, first, fixed, code=1, reason='REVISION_CONFLICT')
        cli('restore', primary, fixed, first)
        history = cli('history', primary)
        require(history['current'] == first and history['history'] == [first, static, fixed], history)
        cli('deliver', primary, fixed, code=1, reason='REVISION_CONFLICT')
        cli('restore', primary, first, fixed)
        require(cli('history', primary)['current'] == fixed, 'Restore failed')

        write('second/index.html', BUTTON)
        other = cli('save', secondary, 'NEW', root + '/second')['revision']
        require({primary, secondary}.issubset(cli('list')['projects']), 'Project list incomplete')
        cli('checkout', secondary, fixed, root + '/wrong', code=1, reason='UNKNOWN_REVISION')
        preview('button', secondary, other, TAP, True, ['button_changed'])
        cli('deliver', secondary, other)
        write('second/index.html', BLOCKED.replace('PROJECT', primary))
        denied = cli('save', secondary, other, root + '/second')['revision']
        preview('blocked', secondary, denied, TAP, False,
                ['other_blocked', 'network_blocked', 'file_blocked', 'content_blocked', 'fetch_blocked'])
        cli('deliver', secondary, denied, code=1, reason='TOUCH_PREVIEW_REQUIRED')
        cli('restore', secondary, denied, other)
        report['passed'] = True
    finally:
        (output / 'report.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
        shell('rm', '-rf', root)
    print('PASS: synthetic WebView, project transport, revision, diagnostics, touch and isolation checks.')


if __name__ == '__main__':
    main()
