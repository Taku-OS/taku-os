"""Local integration test for authenticated handoff data and public guest isolation.
No real account, tokens, messages, publication, network, or bundled sample game."""
from argparse import ArgumentParser
from collections import Counter
from hashlib import sha256
import json
from pathlib import Path
import struct
from subprocess import run
from tempfile import TemporaryDirectory
from zipfile import ZipFile, ZIP_DEFLATED
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

HERE = Path(__file__).resolve().parents[1]
OWNER = sha256(b"offline-fixture").hexdigest()
ORIGIN = "https://fixture.invalid"
GAME = """
import {loadToys} from '/vendor/claw.js';
import * as T from '/vendor/three.module.min.js';
const toys=await loadToys();
const renderer=new T.WebGLRenderer({canvas:document.querySelector("canvas"), antialias:true});
renderer.setSize(280,280);
const scene=new T.Scene(), camera=new T.PerspectiveCamera(35,1,.1,10);
camera.position.z=2;
scene.add(toys[0].scene,new T.HemisphereLight(0xffffff,0x998888,2));
renderer.render(scene,camera);
const button=document.querySelector('button');
button.disabled=false;
button.textContent='Check '+toys.length+' pairs';
button.onclick=async()=>{
  const img=document.querySelector('img');
  img.src=toys[0].original;
  await img.decode();
  toys[0].scene.rotation.y=0.65;
  renderer.render(scene,camera);
  button.textContent='Verified';
};
window.proof={count:toys.length,triangles:renderer.info.render.triangles};
"""
PROBE = """
let access = false, storage = false;
try {parent.document.body.innerHTML='unsafe';access=true;}catch{}
try {localStorage.setItem('sandbox','escaped');storage=true;}catch{}
const a=new Image();a.src='https://escape.invalid/image';
try{await fetch('https://escape.invalid/request');}catch{}
try{top.location='https://escape.invalid/top';}catch{}
parent.postMessage({type:'publish',target:'unexpected'}, '*');
document.querySelector('h2').textContent=String(access)+'/'+String(storage)+'/'+globalThis.origin;
"""
HTML = """<!doctype html><meta name="viewport" content="width=device-width">
<link rel="stylesheet" href="./style.css"><h2>Guest fixture</h2>
<canvas></canvas><button disabled>Loading</button><img>
<script type="module">import './game.js';</script>"""
CSS = "body{text-align:center;color:rgb(23, 44, 66)} button{padding:20px} img{width:100px;display:block;margin:auto}"


def sha(data):
    return sha256(data).hexdigest()


def snapshot(path, args, ids, mode):
    files = {"index.html": HTML.encode(), "game.js": (GAME + PROBE).encode(), "style.css": CSS.encode()}
    if mode == "inline":
        files['index.html'] = HTML.replace("import './game.js';", GAME + PROBE).encode()
        del files['game.js']
    items = []
    for i, src in enumerate(ids, 1):
        row = {"id": i}
        for ext, file in [("png", args.png / f"{src}-input.png"), ("glb", args.glb / f"{src}.glb")]:
            data = file.read_bytes()
            files[f"claw/{i}.{ext}"] = data
            row[ext] = sha(data)
        items.append(row)
    if mode == "pairs":
        items[0]['glb'] = '0'*64
    if mode == "path":
        files['../game.js'] = files.pop('game.js')
    files['claw/manifest.json'] = json.dumps({"version": 1, "items": items}, separators=(',', ':')).encode()
    digest, entries = sha256(), []
    for name, data in sorted(files.items()):
        digest.update(struct.pack('>H', len(name)) + name.encode() + struct.pack('>I', len(data)))
        digest.update(data)
        entries.append({"path": name, "size": len(data), "sha256": sha(data)})
    header = {"owner": OWNER, "project": "guest-fixture", "version": digest.hexdigest(), "files": entries}
    if mode == "version":
        header["version"] = 'f' * 64
    if mode == "entry":
        files["game.js"] = files["game.js"].replace(b'unsafe', b'wrong!')
    with ZipFile(path, 'x', ZIP_DEFLATED, compresslevel=0) as z:
        z.writestr('web.json', json.dumps(header, separators=(',', ':')))
        for name, data in sorted(files.items()):
            z.writestr(name, data)
    return header


def pack(args, root, name, ids, previous=None, reason=None):
    src, out = root/(name+'.zip'), root/name
    header = snapshot(src, args, ids, name)
    cmd = ['node', str(HERE/'pack.mjs'), '--input', str(src), '--sha256', sha(src.read_bytes()), '--out', str(out)]
    if name != 'legacy':
        cmd += ['--web-owner', OWNER if name != 'account' else '0'*64]
    if args.skill and not reason:
        cmd += ['--skill', str(args.skill.resolve())]
    if previous:
        cmd += ['--previous', str(previous), '--previous-sha256', sha((previous/'report.json').read_bytes())]
    result = run(cmd, text=True, capture_output=True, timeout=180)
    if reason:
        assert result.returncode != 0 and reason in result.stderr and not out.exists(), (name, result.stderr)
        print("PASS rejected", name, reason)
        return
    assert result.returncode == 0, result.stderr
    report = json.loads((out/'report.json').read_text())
    assert report['web'] == {"project": header["project"], "version": header["version"]}
    assert len(report['models']) == len(ids) and not report['published']
    assert report['status'] == ('offline_build_verified' if args.skill else 'project_assembled')
    for row in report['files']:
        data = (out/'sites/dist/assets'/row['logicalPath'].lstrip('/')).read_bytes()
        assert sha(data) == row['sha256'] and len(data) == row['size']
        if row['logicalPath'].endswith('.html'):
            assert OWNER.encode() not in data and b'escape.invalid' not in data and b'guest-fixture' not in data
    print("PASS", name, "pairs", len(ids), "files", len(report["files"]), "code", report["codeBytes"],
          "materials", report["materialBytes"], report['status'])
    return out, report


def visit(browser, release, report, expected, mode):
    context = browser.new_context(viewport={"width": 390, "height": 844}, is_mobile=True,
                                  has_touch=True, service_workers="block")
    routes = {}
    for row in report['files']:
        key = row['logicalPath']
        file = release/'sites/dist/assets'/key.lstrip('/')
        if key.endswith('.png'):
            key = '/__taku/assets/by-path'+key
        routes[key.removesuffix('index.html')] = file
    hits, blocked, errors = Counter(), [], []

    def intercept(route):
        request = route.request
        path = urlsplit(request.url).path
        if request.method != "GET" or request.url != ORIGIN+path or path not in routes:
            blocked.append(path)
            return route.abort()
        assert 'cookie' not in request.headers and 'authorization' not in request.headers
        hits[path] += 1
        file = routes[path]
        if mode == '503' and file.suffix == '.png':
            return route.fulfill(status=503, headers={"Retry-After": "1"}, body="unavailable")
        if mode == 'tamper' and file.suffix == '.bin':
            return route.fulfill(body=b'incorrect object')
        mime = {'.html':'text/html','.png':'image/png','.bin':'application/octet-stream'}[file.suffix]
        route.fulfill(path=file, content_type=mime)

    context.route('**/*', intercept)
    page = context.new_page()
    page.set_default_timeout(50000)
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.on('console', lambda message: print('console', message.text[:150]) if message.type == 'error'
            and not any(x in message.text for x in ('escape.invalid', '503', 'sandboxed')) else None)
    page.goto(ORIGIN + report['workPath'])
    if mode == 'tamper':
        page.get_by_text('This game could not be verified.').wait_for()
        assert page.locator('iframe').count() == 0
    else:
        child = page.frame_locator('iframe')
        if mode != 'handoff':
            child.get_by_text('false/false/null').wait_for()
        child.get_by_text(f'Check {expected} pairs').tap()
        child.get_by_text('Verified').wait_for()
        assert child.locator("body").evaluate("el=>getComputedStyle(el).color") == 'rgb(23, 44, 66)'
        proof = page.frames[1].evaluate("window.proof")
        assert proof["count"] == expected and proof["triangles"] > 0
        if mode == '503':
            page.get_by_text('Reload stickers').wait_for()
        assert page.url == ORIGIN + report['workPath']
        assert page.evaluate('localStorage.getItem("sandbox")') is None
        assert max(hits.values()) == 1
        assert not errors, errors
        if mode == 'updated':
            page.frames[1].evaluate("location.href='https://escape.invalid/iframe'")
            page.wait_for_timeout(200)
            assert page.url == ORIGIN + report['workPath']
    assert not blocked, blocked
    print("PASS browser", mode, "files", len(hits), "blocked external attempts reached network", len(blocked))
    context.close()


def receive(skill, release, scratch):
    app = HERE.parent / "app"
    bundle = scratch/'skill.zip'
    run(['python3', '-B', str(app/'bundle-sites.py'), str(skill.resolve()), str(bundle)], check=True)
    with ZipFile(bundle) as zip_file:
        zip_file.extractall(scratch/'skill')
    sites = scratch/'skill/node_modules/@taku/publisher-runtime/dist/sites'
    receiver = scratch/'receiver'
    run(['node', str(app/'tests/upload-test.mjs'), str(sites), str(release/'sites'), str(receiver)], check=True)
    return receiver


def main():
    parser = ArgumentParser()
    parser.add_argument("--png", type=Path, required=True)
    parser.add_argument("--glb", type=Path, required=True)
    parser.add_argument("--skill", type=Path)
    parser.add_argument("--chrome", default="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome")
    parser.add_argument("--count", type=int, default=8)
    parser.add_argument("--handoff", type=Path)
    opts = parser.parse_args()
    with TemporaryDirectory() as scratch:
        base = Path(scratch)
        if opts.handoff:
            assert opts.skill
            release = base/'handoff'
            digest = sha(opts.handoff.read_bytes())
            cmd = ['node', str(HERE/'pack.mjs'), '--input', str(opts.handoff), '--sha256', digest,
                   '--out', str(release), '--web-owner', OWNER, '--skill', str(opts.skill.resolve())]
            run(cmd, check=True)
            report = json.loads((release/'report.json').read_text())
            assert report['inputSha256'] == digest and not report['published']
            print("PASS handoff", digest, report['web'], report['status'])
            receiver = receive(opts.skill,release,base)
            with sync_playwright() as pw:
                browser = pw.chromium.launch(executable_path=opts.chrome,headless=True,
                    args=['--disable-background-networking','--disable-component-update','--disable-sync',
                          '--host-resolver-rules=MAP * ~NOTFOUND','--enable-unsafe-swiftshader'])
                visit(browser,receiver,report,opts.count,'handoff')
                browser.close()
            return
        for name, reason in [('account','WEB_ACCOUNT_CHANGED'), ('version','WEB_VERSION_CHANGED'),
                             ('pairs','WEB_PAIR_CHANGED'), ('entry','WEB_ENTRY_CHANGED'),
                             ('path','INVALID_WEB_FILE'), ('legacy','UNTRUSTED_TEMPLATE')]:
            pack(opts,base,name,[1],reason=reason)
        first, previous = pack(opts,base,'initial',list(range(1,opts.count+1)))
        second, current = pack(opts,base,'inline',[opts.count],first)
        assert len(current['works']) == 2 and current['addedMaterialBytes'] == 0
        for old in previous['files']:
            assert old in current['files']
        if opts.skill:
            second = receive(opts.skill,second,base)
        with sync_playwright() as pw:
            browser = pw.chromium.launch(executable_path=opts.chrome,headless=True,
                args=['--disable-background-networking','--disable-component-update','--disable-sync',
                      '--host-resolver-rules=MAP * ~NOTFOUND','--enable-unsafe-swiftshader'])
            visit(browser,second,previous,opts.count,'historical')
            for mode in ('updated','503','tamper'):
                visit(browser,second,current,1,mode)
            browser.close()


if __name__ == '__main__':
    main()
