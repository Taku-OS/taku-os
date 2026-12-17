"""Compare three offline renders without altering input files or requiring any service."""
from argparse import ArgumentParser
from base64 import b64decode
import json
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
from zipfile import ZipFile
import numpy as np
from playwright.sync_api import sync_playwright
from web_guest import HERE, ORIGIN, OWNER, sha
from site_updates import textures

OPTIMIZE = """
import fs from 'node:fs';
import {inspect,optimize} from './src/mesh.mjs';
for(let i=1;i<=8;i++){
  const dir=process.argv[2], input=fs.readFileSync(dir+'/source/'+i+'.glb');
  for(const compact of [false,true]){
    const metrics={};
    const data=await optimize(input,inspect(input,true),metrics,compact);
    const name=(compact?'compact':'normal');
    fs.writeFileSync(dir+'/'+name+'/'+i+'.glb',data);
    console.log(JSON.stringify({i,name,...metrics,triangles:inspect(data,true)}));
  }
}
"""
HTML = """<!doctype html><style>body{margin:0;background:#d3e1f7}</style><canvas></canvas>
<script type="module">
import * as T from '/vendor/three.module.min.js';
import {loadToys} from '/vendor/claw.js';
const canvas=document.querySelector('canvas');
const scene=new T.Scene(),camera=new T.OrthographicCamera(-2.5,2.5,1.25,-1.25,0.01,20);
camera.position.z=5;
const renderer=new T.WebGLRenderer({antialias:true,canvas,alpha:true,preserveDrawingBuffer:true});
renderer.setSize(800,400);
const lamp=new T.DirectionalLight(0xffffff,2);
lamp.position.set(2,8,4);
scene.add(lamp,new T.HemisphereLight(0xffffff,0xdacbdf,2.2));
const toys=await loadToys();
for(const [i,toy] of toys.entries()){
  toy.scene.position.set((i%4-1.5)*1.25,(.5-Math.floor(i/4))*1.25,0);
  scene.add(toy.scene);
}
window.render=yaw=>{
  for(const toy of toys)toy.scene.rotation.y=yaw;
  renderer.render(scene,camera);
  const gl=renderer.getContext();
  const pixels=new Uint8Array(800*400*4);
  gl.readPixels(0,0,800,400,gl.RGBA,gl.UNSIGNED_BYTE,pixels);
  let bytes='';
  for(let offset=0;offset<pixels.length;offset+=16000)bytes+=String.fromCharCode(...pixels.slice(offset,offset+16000));
  return btoa(bytes);
}
</script>"""


def render(browser, args, root, mode):
    files = {ORIGIN+'/vendor/'+name: args.assets/name for name in ('three.module.min.js', 'three.core.min.js', 'claw.js')}
    items = []
    for i in range(1, 9):
        toy = dict(id=i)
        for ext, file in [('png', root/'source'/f'{i}.png'), ('glb', root/mode/f'{i}.glb')]:
            files[ORIGIN+f'/claw/{i}.{ext}'] = file
            toy[ext] = sha(file.read_bytes())
        items.append(toy)
    errors = []

    def intercept(route):
        path = route.request.url
        if path == ORIGIN+'/index.html':
            return route.fulfill(body=HTML, content_type='text/html')
        if path == ORIGIN+'/claw/manifest.json':
            return route.fulfill(json=dict(version=1, items=items))
        if path not in files:
            errors.append(path)
            return route.abort()
        f = files[path]
        route.fulfill(path=f, content_type={'.js': 'text/javascript', '.glb': 'model/gltf-binary', '.png': 'image/png'}[f.suffix])

    frames = []
    with browser.new_context(viewport={'width': 800, 'height': 400}, service_workers='block') as context:
        context.route('**/*', intercept)
        page = context.new_page()
        page.on('pageerror', lambda error: errors.append(str(error)))
        page.goto(ORIGIN+'/index.html')
        page.wait_for_function('typeof render==="function"')
        for index, yaw in enumerate((0., 1.2, -1.7)):
            raw = b64decode(page.evaluate('angle=>render(angle)', yaw))
            frames.append(np.frombuffer(raw, np.uint8).reshape((400, 800, 4)))
            page.screenshot(path=args.out/f'{mode}-{index}.png')
        assert not errors, errors
    return np.stack(frames)


def compare(ref, candidate):
    results = []
    for i in range(8):
        x = i % 4 * 200
        y = (1-i//4)*200
        a, b = (m[:, y:y+200, x:x+200] for m in (ref, candidate))
        valid_a, valid_b = a[..., 3] >= 128, b[..., 3] >= 128
        overlap = valid_a & valid_b
        diff = np.abs(a[overlap, :3].astype(float) - b[overlap, :3].astype(float))
        results.append(dict(slot=i+1, silhouetteIoU=float(overlap.sum()/(valid_a | valid_b).sum()),
                            visibleRgbMeanAbsoluteError=float(diff.mean()), p95=float(np.percentile(diff, 95))))
    return results


def main():
    parser = ArgumentParser()
    for name in ('handoff', 'assets', 'out', 'normal-report'):
        parser.add_argument('--'+name, type=Path, required=True)
    parser.add_argument('--chrome', default='/Applications/Google Chrome.app/Contents/MacOS/Google Chrome')
    args = parser.parse_args()
    args.out.mkdir()
    with TemporaryDirectory() as temp:
        root = Path(temp)
        for name in ('normal', 'compact', 'source'):
            (root/name).mkdir()
        with ZipFile(args.handoff) as z:
            assert json.loads(z.read('web.json'))['owner'] == OWNER
            for i in range(1, 9):
                for ext in ('png', 'glb'):
                    (root/'source'/f'{i}.{ext}').write_bytes(z.read(f'claw/{i}.{ext}'))
        result = run(['node', '--input-type=module', '-', temp], cwd=HERE, text=True, input=OPTIMIZE,
                     capture_output=True, check=True)
        metrics = [json.loads(line) for line in result.stdout.splitlines()]
        normal = json.loads(args.normal_report.read_text())
        assert len(metrics) == 16
        for row in metrics:
            i = row['i']
            raw = (root/'source'/f'{i}.glb').read_bytes()
            data = (root/row['name']/f'{i}.glb').read_bytes()
            assert textures(raw) == textures(data)
            assert row['meshError'] <= 0.00150001
            if row['name'] == 'normal':
                assert sha(data) == normal['models'][i-1]['siteModel']
        with sync_playwright() as pw:
            browser = pw.chromium.launch(executable_path=args.chrome, headless=True,
                args=['--disable-background-networking', '--disable-component-update', '--disable-sync',
                      '--host-resolver-rules=MAP * ~NOTFOUND', '--enable-unsafe-swiftshader'])
            ref = render(browser, args, root, 'source')
            report = dict(mesh=metrics)
            for mode in ('normal', 'compact'):
                frames = render(browser, args, root, mode)
                report[mode] = compare(ref, frames)
                print(mode, 'min silhouette IoU', min(m['silhouetteIoU'] for m in report[mode]),
                      'max foreground RGB MAE/255', max(m['visibleRgbMeanAbsoluteError'] for m in report[mode]))
            browser.close()
        (args.out/'result.json').write_text(json.dumps(report, indent=2))
        for mode in ('normal', 'compact'):
            assert all(m['silhouetteIoU'] >= .96 and m['visibleRgbMeanAbsoluteError'] <= 10 for m in report[mode])
        print('PASS original textures and silhouettes, 3 angles x 8 shapes x 3 detail levels')


if __name__ == '__main__':
    main()
