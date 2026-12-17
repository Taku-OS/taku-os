"""Offline 8 -> edit -> one changed mesh -> eight changed meshes, with real Sites checks.
Use a local synthetic-owner eight-pair handoff, never a signed-in or remote destination.
The test uses a diagnostic authored only for QA and dense geometry variations, not new paid models.
"""
from argparse import ArgumentParser
from gzip import decompress
import hashlib
import json
from pathlib import Path
import struct
from subprocess import run
from tempfile import TemporaryDirectory
from zipfile import ZipFile, ZIP_DEFLATED
import numpy as np
from playwright.sync_api import sync_playwright
from web_guest import HERE, OWNER, ORIGIN, receive, visit, sha

LIMIT = 64 << 20


def snapshot(target, files, project):
    digest = hashlib.sha256()
    rows = []
    for name, data in sorted(files.items()):
        digest.update(struct.pack('>H', len(name)) + name.encode() + struct.pack('>I', len(data)))
        digest.update(data)
        rows.append(dict(path=name, size=len(data), sha256=sha(data)))
    header = dict(project=project, owner=OWNER, version=digest.hexdigest(), files=rows)
    with ZipFile(target, 'x', ZIP_DEFLATED, compresslevel=0) as archive:
        archive.writestr('web.json', json.dumps(header, separators=(',', ':')))
        for name, data in sorted(files.items()):
            archive.writestr(name, data)


def metadata(blob):
    size = struct.unpack_from('<I', blob, 12)[0]
    return json.loads(blob[20:20+size]), 28+size


def textures(blob):
    doc, start = metadata(blob)
    mat = doc['materials'][0]
    pbr = mat['pbrMetallicRoughness']
    hashes = []
    for role in (mat['normalTexture'], pbr['baseColorTexture'], pbr['metallicRoughnessTexture']):
        image = doc['images'][doc['textures'][role['index']]['source']]
        view = doc['bufferViews'][image['bufferView']]
        offset = start + view.get('byteOffset', 0)
        hashes.append(sha(blob[offset:offset + view['byteLength']]))
    return hashes


def remesh(blob, factor):
    # Scale just the X axis. Recompute min/max, leaving UVs, seams and PBR texture bytes intact.
    # The loader normalizes the overall size, so this produces visibly different proportions.
    doc, start = metadata(blob)
    binary = bytearray(blob[start:])
    for primitive in doc["meshes"][0]["primitives"]:
        attr = doc['accessors'][primitive['attributes']['POSITION']]
        view = doc['bufferViews'][attr['bufferView']]
        assert attr['componentType'] == 5126 and not attr.get('byteOffset')
        positions = np.frombuffer(binary, '<f4', attr['count']*3, view.get('byteOffset', 0)).reshape((-1, 3))
        positions[:, 0] *= factor
        attr['min'] = positions.min(axis=0).tolist()
        attr['max'] = positions.max(axis=0).tolist()
    text = json.dumps(doc, separators=(',', ':')).encode()
    text += b' ' * (-len(text) % 4)
    new = blob[:8] + struct.pack('<II', len(text) + 28 + len(binary), len(text)) + blob[16:20] + text + blob[start-8:start] + binary
    assert sha(binary) != sha(blob[start:]) and textures(blob) == textures(new)
    return new


def verify(release, report, files, changed):
    def data(ref):
        raw = (release/'sites/dist/assets/bundles'/(ref['hash']+'.bin')).read_bytes()
        assert sha(raw) == ref['hash'] and len(raw) == ref['size']
        result = decompress(raw)
        assert sha(result) == ref['raw'] and len(result) == ref['length']
        return result

    source = json.loads(data(report['resources']['project']))
    manifest = 'claw/manifest.json'
    assert all(source[name].encode() == files[name] for name in source if name != manifest)
    assert sha(files[manifest]) == report['pairDigest']
    if 'sitePairDigest' in report:
        assert sha(source[manifest].encode()) == report['sitePairDigest']
    items = json.loads(source[manifest])['items']
    assert len(items) == len(report['models']) == 8
    for i, row in enumerate(report['models'], 1):
        original = files[f'claw/{i}.glb']
        pair = report['resources']['pairs'][i-1]
        site = data(pair['model'])
        assert row['slot'] == i == items[i-1]['id']
        assert row['png'] == pair['png']['hash'] == items[i-1]['png'] == sha(files[f'claw/{i}.png'])
        assert sha(original) == row['originalModel']
        assert sha(site) == row['siteModel'] == items[i-1]['glb']
        assert textures(site) == textures(original)
        if i in changed:
            assert row['triangles'] < row['originalTriangles'] and 0 <= row['meshError'] <= 0.00150001


def pack(root, args, name, source, files, changed, previous=None, packer=None, reject=None):
    destination = root/name
    cmd = ['node', str(packer or HERE/'pack.mjs'), '--web-owner', OWNER,
           '--input', str(source), '--sha256', sha(source.read_bytes()), '--out', str(destination),
           '--skill', str(args.skill.resolve())]
    if previous:
        cmd += ['--previous', str(previous), '--previous-sha256', sha((previous/'report.json').read_bytes())]
    result = run(cmd, capture_output=True, text=True, timeout=180)
    if reject:
        assert result.returncode and reject in result.stderr and not destination.exists(), result.stderr
        print('PASS rejected', name, reject)
        return
    assert result.returncode == 0, result.stderr
    report = json.loads((destination/'report.json').read_bytes())
    assert report['status'] == 'offline_build_verified' and not report['published']
    assert 0 < report['codeBytes'] <= LIMIT
    if previous:
        prior = json.loads((previous/'report.json').read_bytes())
        assert all(row in report['files'] for row in prior['files'])
        assert all(report['works'][key] == path for key, path in prior['works'].items())
        assert report['codeBytes'] - prior['codeBytes'] == report['addedCodeBytes']
        assert report['addedMaterialBytes'] == 0
        assert LIMIT == report['codeBytes'] + report['remainingCodeBytes']
    for row in report['files']:
        file = destination/'sites/dist/assets'/row['logicalPath'].lstrip('/')
        assert sha(file.read_bytes()) == row['sha256'] and file.stat().st_size == row['size']
    verify(destination, report, files, changed)
    print('PASS', name, 'code', report['codeBytes'], 'new', report.get('addedCodeBytes'),
          'left', LIMIT-report['codeBytes'], 'png', report['materialBytes'], 'works', len(report['works']))
    (args.out/(name+'.json')).write_text(json.dumps(report, indent=2))
    return report


def touch(browser, receiver, latest, report, args, name):
    routes = {}
    for obj in latest['files']:
        key = obj['logicalPath']
        path = receiver/'sites/dist/assets'/key.lstrip('/')
        if key.endswith('.png'):
            key = '/__taku/assets/by-path' + key
        routes[ORIGIN + key.removesuffix('index.html')] = path
    errors, blocked, hits = [], [], []

    def intercept(route):
        req = route.request
        if req.method != 'GET' or req.url not in routes or any(k in req.headers for k in ('cookie', 'authorization')):
            blocked.append(req.url)
            return route.abort()
        hits.append(req.url)
        file = routes[req.url]
        route.fulfill(path=file, content_type={'.html': 'text/html', '.png': 'image/png', '.bin': 'application/octet-stream'}[file.suffix])

    context = browser.new_context(viewport={'width': 360, 'height': 844}, is_mobile=True,
                                  device_scale_factor=1, has_touch=True, service_workers='block')
    context.route('**/*', intercept)
    page = context.new_page()
    page.set_default_timeout(45000)
    page.on('pageerror', lambda error: errors.append(str(error)))
    page.goto(ORIGIN + report['workPath'])
    child = page.frame_locator('iframe')

    def wait(label):
        child.get_by_text(label, exact=True).wait_for()

    wait('Ready')
    frame = page.frames[1]
    page.screenshot(path=args.out/(name+'-ready.jpg'), type='jpeg')
    child.locator('#drop').tap()
    wait('Miss')
    x, y = frame.evaluate('window.points[5]')
    rect = page.locator('iframe').bounding_box()
    cdp = context.new_cdp_session(page)
    for kind, px, py in [('touchStart', 180, 310), ('touchMove', 205, 350), ('touchMove', x, y), ('touchEnd', None, None)]:
        points = [{'x': px+rect['x'], 'y': py+rect['y']}] if px is not None else []
        cdp.send('Input.dispatchTouchEvent', {'type': kind, 'touchPoints': points})
    wait('Moved')
    child.locator('#drop').tap()
    wait('Won 6')
    img = child.locator('img')
    img.wait_for(state='visible')
    assert img.evaluate('async el=>{await el.decode();return el.src===globalThis.clawAsset("/claw/6.png")}')
    page.screenshot(path=args.out/(name+'-reward.jpg'), type='jpeg')
    child.locator('#reset').tap()
    wait('Ready')
    trace = frame.evaluate('window.trace')
    assert trace[0] == trace[-1] and trace[-2]['held'] == 6 and img.is_hidden()
    assert trace[0]['triangles'] == 132 + sum(row['triangles'] for row in report['models'])
    assert not blocked and not errors and len(set(hits)) == 19, (blocked, errors, hits)
    assert page.url == ORIGIN + report['workPath']
    assert ORIGIN+'/__taku/assets/by-path/media/'+report['models'][5]['png']+'.png' in hits
    (args.out/(name+'-touch.json')).write_text(json.dumps(
        dict(path=report['workPath'], files=len(set(hits)), trace=trace, reward=report['models'][5]['png'],
             errors=errors, blocked=blocked, mode='local receiver with diagnostic fixture and synthetic touch'), indent=2))
    print('PASS touch', name, [x['label'] for x in trace], 'triangles', trace[0]['triangles'], 'requests outside fixture', len(blocked))
    context.close()


def main():
    parser = ArgumentParser()
    for flag in ('handoff', 'probe', 'skill', 'out'):
        parser.add_argument('--'+flag, type=Path, required=True)
    parser.add_argument('--prior-packer', type=Path)
    parser.add_argument('--chrome', default='/Applications/Google Chrome.app/Contents/MacOS/Google Chrome')
    args = parser.parse_args()
    args.out.mkdir()
    with ZipFile(args.handoff) as z:
        header = json.loads(z.read('web.json'))
        assert header['owner'] == OWNER
        original = {row['path']: z.read(row['path']) for row in header['files']}
    with TemporaryDirectory() as td:
        root = Path(td)
        slots = list(range(1, 9))
        first = pack(root, args, 'eight', args.handoff, original, slots)
        slot = min(first['models'], key=lambda row: row['bytes'])['slot']
        assert slot == 6
        files = dict(original)
        files.pop('game.js')
        files.pop('style.css')
        files['index.html'] = args.probe.read_bytes()
        snapshot(root/'edit.zip', files, header['project'])
        edit = pack(root, args, 'edit', root/'edit.zip', files, [], root/'eight')
        assert edit['models'] == first['models']
        assert len(edit['files']) == len(first['files']) + 2

        def replace(ids, factors, output):
            items = []
            for dest, (src, factor) in enumerate(zip(ids, factors), 1):
                image = files[f'claw/{dest}.png'] = original[f'claw/{src}.png']
                glb = original[f'claw/{src}.glb']
                model = files[f'claw/{dest}.glb'] = remesh(glb, factor) if factor != 1 else glb
                items.append(dict(id=dest, png=sha(image), glb=sha(model)))
            files['claw/manifest.json'] = json.dumps(dict(version=1, items=items), separators=(',', ':')).encode()
            snapshot(output, files, header['project'])

        replace(slots, [1.14 if i == slot else 1 for i in slots], root/'one.zip')
        single = dict(files)
        one = pack(root, args, 'one', root/'one.zip', files, [slot], root/'edit')
        assert sum(a['siteModel'] != b['siteModel'] for a, b in zip(edit['models'], one['models'])) == 1
        replace(slots[::-1], [.83 + i*.01 for i in slots], root/'all.zip')
        full = pack(root, args, 'all', root/'all.zip', files, slots, root/'one')
        assert not {x['siteModel'] for x in first['models'] + one['models']} & {x['siteModel'] for x in full['models']}
        assert len(full['works']) == 4
        releases = [('all', full, first, [('edit', edit), ('one', one), ('all', full)])]
        if args.prior_packer:
            old = pack(root, args, 'v125', args.handoff, original, [], packer=args.prior_packer)
            migrated = pack(root, args, 'legacy-one', root/'one.zip', single, [slot], root/'v125')
            last = pack(root, args, 'legacy-all', root/'all.zip', files, slots, root/'legacy-one')
            assert migrated['compactModels'] == 1 and last['compactModels'] == 8
            assert all(r['compact'] for r in last['models'])
            releases.append(('legacy-all', last, old, [('legacy-one', migrated), ('legacy-all', last)]))
            replace(slots, [1.2 + i*.01 for i in slots], root/'over.zip')
            pack(root, args, 'over', root/'over.zip', files, slots, root/'legacy-all', reject='ARTIFACT_TOO_LARGE')
            assert all(sha((root/'legacy-all/sites/dist/assets'/r['logicalPath'].lstrip('/')).read_bytes()) == r['sha256']
                       for r in last['files'])
        with sync_playwright() as pw:
            browser = pw.chromium.launch(executable_path=args.chrome, headless=True, args=[
                '--disable-background-networking', '--disable-component-update', '--disable-sync',
                '--host-resolver-rules=MAP * ~NOTFOUND', '--enable-unsafe-swiftshader', '--force-device-scale-factor=1'])
            for release, report, home, pages in releases:
                scratch = root/('transfer-'+release)
                scratch.mkdir()
                receiver = receive(args.skill, root/release, scratch)
                visit(browser, receiver, home, 8, 'handoff')
                for name, history in pages:
                    touch(browser, receiver, report, history, args, name)
            browser.close()
        print('PASS all history and current URLs opened from final mock transfer, no network')


if __name__ == '__main__':
    main()
