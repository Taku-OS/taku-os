/** Build a standalone Node launcher. No HTML or models from any test run go in the launcher. */
import {readFileSync, writeFileSync} from 'node:fs';
import {fileURLToPath} from 'node:url';
import {createHash} from 'node:crypto';
import {build} from 'esbuild';
import {englishPage} from './web/english.mjs';
const root = fileURLToPath(new URL('.',import.meta.url));
const system = process.env.CLAW_SYSTEM || root+'../../../system';
const game = system+'/assistant/assets/skills/taku-sticker-claw/scripts/game/';
const sha = v => createHash('sha256').update(v).digest('hex');
const read = f=>readFileSync(f, 'utf8');
const notice=read(game+'THREE-LICENSE.txt');
if (notice.trim()!==read(root+'node_modules/three/LICENSE').trim()) throw Error('Three.js license changed');
async function template(online, preview=false){
  const js = await build({
    absWorkingDir:root, entryPoints:[online?'web/main.js':'web/offline.js'], target:'es2021',
    define:{__CLAW_PREVIEW__:String(preview)}, bundle:true, write:false, minify:true
  });
  let css=read(root+'web/skin.css');
  let page=read(root+'web/index.html');
  if(online) {
    page=englishPage(page);
    css+='\n'+read(root+'web/english.css');
    // The Site may show a rendered thumbnail if the original image service is unavailable.
    css=css.replace(/(\.(?:piece|locked|friends)) img/g,'$1 :is(img,canvas[data-model-thumb])')
      .replace('#flip{','#flip,#retryOriginal{');
  }
  return page
    .replace('</head>',()=>'<!--'+notice+'-->\n</head>')
    .replace('@@CSS@@',()=>css)
    .replace('@@JS@@',()=>js.outputFiles[0].text.replace(/<\/script/gi,'<\\/script'))
    .replace(/[ \t]+$/gm,'');
}
const blank=await template(false);
if(sha(blank)!=='b527f8930e240464c628e1a7413053fd61ed3269f4132c9d3a09cd41be0e4c87')
  throw Error('Vinyl offline template mismatch: '+sha(blank));
const assembler=read(game+'assemble.sh');
const pinned=assembler.replace(/(claw_sha "\$scratch\/shell"\)" = )[0-9a-f]{64}/,'$1'+sha(blank));
if(!pinned.includes(sha(blank)))throw Error('Assembler hash missing');
if(process.argv.includes('--write-shell')){
  writeFileSync(game+'shell.html',blank);
  writeFileSync(game+'assemble.sh',pinned);
} else if(blank!==read(game+'shell.html')||pinned!==assembler){
  throw Error('Preinstalled game template changed. Run npm run shell and review the changes.');
}
const sharedFields = html => html.replaceAll('@@TITLE@@','表情娃娃机').replaceAll('@@ICON@@','data:,');
const [head, tail] = sharedFields(blank).split('@@DATA@@');
const current = {
  templateSha256:sha(blank),
  headSize:Buffer.byteLength(head.replaceAll('@@COUNT@@','1')),
  heads:Array.from({length:8},(_,i)=>sha(head.replaceAll('@@COUNT@@',String(i+1)))),
  tail:{size:Buffer.byteLength(tail),hash:sha(tail)}
};
const formats=[current,JSON.parse(read(root+'src/previous.json'))];
// No script in an imported document runs in the English viewer. Reuse only the
// signed JSON payload and keep the original bytes for verification and sharing.
if(process.argv[2]==='--preview-dir'){
  const dir=process.argv[3];
  const [head,tail]=sharedFields(await template(true,true)).split('@@DATA@@');
  writeFileSync(dir+'/preview-head.html',head);
  writeFileSync(dir+'/preview-tail.html',tail);
  writeFileSync(dir+'/preview-formats.json',JSON.stringify(formats));
  process.exit(0);
}
const runtime = Object.fromEntries(['claw.js','three.module.min.js','three.core.min.js'].map(name =>
  ['/vendor/'+name, read(system+'/web-preview/assets/'+name)]));
for (const name of ['three.module.min.js','three.core.min.js']) {
  if (runtime['/vendor/'+name]!==read(root+'node_modules/three/build/'+name))
    throw Error('Preview runtime does not match pinned Three.js');
}
runtime['/vendor/three-LICENSE.txt']=notice;
const constants = {
  runtime,
  guest:read(root+'web/guest.html'),
  // Keep the previous import grammar pinned without shipping a second copy of Three.js.
  formats,
  template:sharedFields(await template(true))
    .replace('img-src blob:',"img-src 'self' blob:").replace('connect-src blob:',"connect-src 'self' blob:")
};
const out = await build({
  absWorkingDir:root, entryPoints:['src/main.mjs'], bundle:true, minify:true, write:false,
  format:'esm', platform:'node', target:'node18', metafile:true, legalComments:'inline',
  // Exclude unneeded texture decoder dependencies. Existing textures are retained byte-for-byte.
  plugins:[{name:'mobile',setup(b){
    b.onResolve({filter:/^claw:template$/},()=>({path:'template',namespace:'template'}));
    b.onLoad({filter:/.*/,namespace:'template'},()=>({contents:JSON.stringify(constants),loader:'json'}));
    b.onResolve({filter:/^ndarray-pixels$/},()=>({path:'unused',namespace:'image-io'}));
    b.onLoad({filter:/.*/,namespace:'image-io'},()=>({contents:'export function getPixels(){throw Error("NO_PIXEL_CODEC")} export const savePixels=getPixels;'}));
  }}]
});
const dest = Object.values(out.metafile.outputs)[0];
const modules = new Set(Object.entries(dest.inputs).filter(([,v])=>v.bytesInOutput)
  .map(([file])=>file.split('node_modules/').pop()).filter(x=>/^(?:@gltf-transform|[a-z-]+)\//.test(x)&&!x.startsWith('src/'))
  .map(x=>x.split('/').slice(0,x.startsWith('@')?2:1).join('/')));
let licenses = '';
for (const mod of modules) {
  const p=root+'node_modules/'+mod+'/';
  const lic=['LICENSE','LICENSE.md','LICENSE.txt'].map(f=>{try{return readFileSync(p+f,'utf8')}catch{return null}}).find(Boolean);
  if(!lic)throw Error('License required for '+mod);
  licenses += mod+'\n'+lic+'\n';
}
const packed='/*\n'+licenses.replaceAll('*/','* /')+'*/\n'+out.outputFiles[0].text;
writeFileSync(root+'pack.mjs',packed);
console.log('pack.mjs',Buffer.byteLength(packed),sha(packed),[...modules]);
