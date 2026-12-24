#!/usr/bin/env python3
"""Offline browser fixture for the APK's actual runtime. Never use as a deliverable project."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import time
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parents[1]
ORIGIN = 'https://app-proof.invalid'
HTML = """<!doctype html>
<meta name="viewport" content="width=device-width, initial-scale=1">
<link rel="icon" href="data:,">
<style>body{margin:0;background:#15213a;color:white;font:16px sans-serif;text-align:center}
canvas{touch-action:none} img {height:126px;} button{padding:16px;}</style>
<h2>Local mesh inspection</h2>
<canvas></canvas>
<div><button disabled>Compare sticker</button></div><img hidden>
<script type="module">
import * as T from '/vendor/three.module.min.js';
import {loadToys} from '/vendor/claw.js';
const scene = new T.Scene(), canvas = document.querySelector('canvas');
const camera = new T.OrthographicCamera(-1.3,1.3,2.5,-2.5,0.01,20); camera.position.z = 5;
const renderer = new T.WebGLRenderer({antialias:true,canvas,alpha:true});
renderer.setSize(260,500); renderer.setPixelRatio(devicePixelRatio);
const light = new T.DirectionalLight(0xffffff,2);
light.position.set(3,5,8);
scene.add(light,new T.HemisphereLight(0xffffff,0xc5c9e3,2));
const toys = await loadToys();
for(const [i,toy] of toys.entries()) {
  toy.scene.position.set((i%2-.5)*1.25, (1.5-Math.floor(i/2))*1.25, 0);
  scene.add(toy.scene);
}
function render() {renderer.render(scene,camera);}
render();
let down = null;
canvas.addEventListener('pointerdown', e=>{down = e.clientX;});
canvas.addEventListener('pointerup', e=>{
  if (down===null || Math.abs(e.clientX-down)<50) return;
  for (const toy of toys) toy.scene.rotation.y+=Math.sign(e.clientX-down)*0.8;
  render();
  canvas.dataset.swiped='yes';
});
const button = document.querySelector('button'), img = document.querySelector('img');
button.addEventListener('click',async()=>{
  img.src=toys[0].original;
  await img.decode();
  img.hidden=false;
  button.textContent='Sticker '+toys[0].id;
});
button.disabled=false;
window.proof = { count:toys.length, triangles:renderer.info.render.triangles,
  drawCalls:renderer.info.render.calls, ids:toys.map(t=>t.id), originals:toys.map(t=>t.original) };
</script>"""


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--png', type=Path, required=True, help='Directory with N-input.png')
    parser.add_argument('--glb', type=Path, required=True, help='Directory with N.glb (compressed)')
    parser.add_argument('--chrome', default='/Applications/Google Chrome.app/Contents/MacOS/Google Chrome')
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--slots', default='1,2,3,4,5,6,7,8')
    opts = parser.parse_args()
    slots = [int(slot) for slot in opts.slots.split(',')]
    assert 1 <= len(slots) <= 8 and len(slots) == len(set(slots))
    opts.out.mkdir(parents=True, exist_ok=True)
    files = {'/vendor/' + name: ROOT / 'assets' / name
             for name in ['claw.js', 'three.module.min.js', 'three.core.min.js']}
    items = []
    for i, slot in enumerate(slots, 1):
        row = {'id': i}
        for ext, path in [('png', opts.png / f'{slot}-input.png'), ('glb', opts.glb / f'{slot}.glb')]:
            files[f'/claw/{i}.{ext}'] = path
            row[ext] = hashlib.sha256(path.read_bytes()).hexdigest()
        items.append(row)
    manifest = json.dumps(dict(version=1, items=items), separators=(',', ':'))
    # Reuse the literal CSP the host sends, with the bound-asset origin substitution.
    source = (ROOT / 'src/org/agentos/webpreview/WebSandbox.java').read_text()
    policy = ''.join(re.findall(r'"([^"]*)"', source.split('String POLICY =', 1)[1].split('";', 1)[0]+'"'))
    source = (ROOT / 'src/org/agentos/webpreview/WebPage.java').read_text()
    policy += ''.join(re.findall(r'"([^"]*)"', source.split('String POLICY =', 1)[1].split('";', 1)[0]+'"'))
    assert "connect-src 'none'" in policy and "sandbox" in policy
    headers = {'Content-Security-Policy': policy.replace("connect-src 'none'", f'connect-src {ORIGIN}/claw/'),
               'X-Content-Type-Options': 'nosniff', 'Cache-Control': 'no-store'}
    denied, errors, logs, hits = [], [], [], {}

    def intercept(route):
        path = urlsplit(route.request.url).path
        if route.request.method != 'GET' or route.request.url != ORIGIN + path:
            denied.append(route.request.url)
            return route.abort()
        hits[path] = hits.get(path, 0) + 1
        if path == '/index.html':
            return route.fulfill(body=HTML, content_type='text/html', headers=headers)
        if path == '/claw/manifest.json':
            return route.fulfill(body=manifest, content_type='application/json', headers=headers)
        if path in files:
            mime = {'.js': 'text/javascript', '.png': 'image/png', '.glb': 'model/gltf-binary'}[files[path].suffix]
            return route.fulfill(path=files[path], content_type=mime, headers=headers)
        denied.append(path)
        return route.abort()

    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(executable_path=opts.chrome, headless=True,
            args=['--disable-background-networking', '--disable-component-update', '--disable-sync',
                  '--host-resolver-rules=MAP * ~NOTFOUND', '--enable-unsafe-swiftshader'])
        context = browser.new_context(viewport={'width':360, 'height':844}, device_scale_factor=2,
                                      is_mobile=True, has_touch=True, service_workers='block')
        context.route('**/*', intercept)
        page = context.new_page()
        page.on('pageerror', lambda error: (errors.append(str(error)), print('page error', error)))
        page.on('console', lambda msg: logs.append({'type':msg.type, 'text':msg.text[:200],
                                                    'url':msg.location.get('url')}))
        start = time.monotonic()
        page.goto(ORIGIN+'/index.html')
        page.locator('button:enabled').wait_for(timeout=30000)
        elapsed = round((time.monotonic()-start)*1000)
        proof = page.evaluate('window.proof')
        assert proof['ids'] == list(range(1,len(slots)+1)) and proof['triangles'] > 0
        assert not errors and not denied and not any(m['type']=='error' for m in logs), logs
        assert any(m['url'] == ORIGIN+'/vendor/claw.js' and m['text']=='claw-assets-ready' for m in logs)
        assert all(hits.get(path) == 1 for path in files), hits
        initial = page.screenshot(path=opts.out/'before.jpg', type='jpeg')
        cdp = context.new_cdp_session(page)
        for action, x in [('touchStart',90),('touchMove',155),('touchMove',215),('touchEnd',0)]:
            cdp.send('Input.dispatchTouchEvent', {'type':action, 'touchPoints':[{'x':x,'y':200}] if x else []})
        page.locator('canvas[data-swiped=yes]').wait_for()
        rotated = page.screenshot(path=opts.out/'rotated.jpg', type='jpeg')
        assert rotated != initial
        page.locator('button').tap()
        page.locator('img').wait_for(state='visible')
        assert page.locator('img').get_attribute('src') == '/claw/1.png'
        compared = page.screenshot(path=opts.out/'compared.jpg', type='jpeg')
        assert rotated != compared and not errors and not denied
        blocks = page.evaluate("""async () => await Promise.all([
          'https://external.invalid/claw/1.glb', 'https://app-other.invalid/claw/1.glb',
          '/vendor/claw.js', 'file:///forbidden', 'content://forbidden'
        ].map(url=>fetch(url).then(()=>false,()=>true)))""")
        assert all(blocks) and not denied, (blocks,denied)
        result = dict(environment='isolated headless Chrome, intercepted local files, simulated touch',
                      browser=browser.version, elapsedToReadyMs=elapsed, glbBytes=sum(p.stat().st_size
                      for p in files.values() if p.suffix=='.glb'), slots=slots, pairs=items,
                      proof=proof, swipeChanged=True, tapRevealedSticker=True, CSPBlocked=len(blocks),
                      externalRequests=denied, errors=errors, requests=hits)
        (opts.out/'result.json').write_text(json.dumps(result, indent=2)+'\n')
        print(json.dumps({k:v for k,v in result.items() if k not in ['requests','pairs']}))
        context.close()
        browser.close()


if __name__ == '__main__':
    main()
