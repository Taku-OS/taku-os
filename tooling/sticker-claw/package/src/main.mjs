/** Offline only. Does not authenticate, publish, download input assets, or request models. */
import fs from 'node:fs';
import path from 'node:path';
import {Archive,check,sha,save,MiB,workPath,englishId,modelPath,imagePath} from './archive.mjs';
import {inspectPng} from './png.mjs';
import {parseArgs} from 'node:util';
import {spawnSync} from 'node:child_process';
import {inspect,optimize} from './mesh.mjs';
import shell from 'claw:template';
import {assembleWeb} from './web.mjs';

const json=obj=>JSON.stringify(obj,null,2)+'\n';
const fresh=file=>!fs.lstatSync(file,{throwIfNoEntry:false});
const prefix='/__taku/assets/by-path';
const worker=`export default {
  async fetch(request, env) {
    if (request.method !== 'GET' && request.method !== 'HEAD') return new Response('Method Not Allowed', { status: 405 });
    return env.ASSETS.fetch(request);
  },
};
`;
const config={workerEntrypoint:'dist/worker.mjs',assetsDirectory:'dist/assets',siteManifest:{
  manifestVersion:1,auth:{mode:'none',scopes:[]},integrations:[],
  storage:{type:'turso',migrations:false},egress:{mode:'platform-proxy'}}};

function readSnapshot(file,digest,web) {
  check(/^[0-9a-f]{64}$/.test(digest),'SHA256_REQUIRED');
  check(fs.lstatSync(file).isFile(),'REGULAR_INPUT_REQUIRED');
  const fd=fs.openSync(file,fs.constants.O_RDONLY|fs.constants.O_NOFOLLOW);
  try {
    const st=fs.fstatSync(fd);
    check(st.isFile()&&(web ? st.size>0&&st.size<=99*MiB : shell.formats.some(f=>st.size>f.headSize+f.tail.size)&&st.size<=130*MiB),'SOURCE_SIZE');
    const data=fs.readFileSync(fd);
    check(data.length===st.size && sha(data)===digest,'EXPORT_SHA_MISMATCH');
    return data;
  } finally {fs.closeSync(fd)}
}
function split(data) {
  const format=shell.formats.find(f=>data.length>f.headSize+f.tail.size&&
    f.heads.includes(sha(data.subarray(0,f.headSize)))&&
    sha(data.subarray(-f.tail.size))===f.tail.hash);
  check(format,'UNTRUSTED_TEMPLATE');
  const {headSize,heads,tail}=format;
  const stop=data.length-tail.size;
  const count=heads.indexOf(sha(data.subarray(0,headSize)))+1;
  const image='"image":"data:image/png;base64,', model='","embedded":"';
  const offsets=[];
  let p=headSize, meta='';
  for(let i=0;i<count;i++){
    const mark=data.subarray(p,Math.min(p+1024,stop)).indexOf(image);
    check(mark>0,'MISSING_IMAGE');
    meta+=data.toString('utf8',p,p+mark)+'"image":"","embedded":""';
    const a=p+mark+image.length,b=data.indexOf(34,a),c=b+model.length,d=data.indexOf(34,c);
    check(a<b && c<d && d<stop && data.toString('utf8',b,c)===model,'BAD_EMBEDDED_PAIR');
    offsets.push([[a,b],[c,d]]);
    p=d+1;
  }
  check(stop-p===3,'INVALID_PAYLOAD_LENGTH');
  meta+=data.toString('utf8',p,stop);
  const obj=JSON.parse(meta);
  check(Object.keys(obj).join(',')==='title,marquee,lineup,id,toys' && JSON.stringify(obj)===meta &&
    obj.title==='表情娃娃机'&&obj.marquee==='CLAW CLUB'&&typeof obj.lineup==='string' &&
    [...obj.lineup].sort().join('')==='12345678'.slice(0,count)&&/^[a-f0-9]{64}$/.test(obj.id) &&
    Array.isArray(obj.toys)&&obj.toys.length===count,'UNEXPECTED_MACHINE');
  for (const t of obj.toys) check(Object.keys(t).join(',')==='name,mood,yaw,image,embedded' &&
    t.yaw===0 && t.image==='' && t.embedded==='' && t.name && [t.name,t.mood].every(s=>
    typeof s==='string' && Buffer.byteLength(s)<=48 && !/[\x00-\x1f\x7f<>&"\\@|]/.test(s)),'UNEXPECTED_TOY');
  return {obj,offsets,templateSha256:format.templateSha256};
}
function decode(data,[a,b],max) {
  check((b-a)%4===0 && b-a<=Math.ceil(max/3)*4,'ENCODED_SIZE');
  const raw=data.toString('latin1',a,b);
  const blob=Buffer.from(raw,'base64');
  check(blob.length>=32 && blob.length<=max && blob.toString('base64')===raw,'BAD_BASE64');
  return blob;
}
function bind(obj,rows) {
  check(new Set(rows.map(r=>r.png)).size===rows.length && new Set(rows.map(r=>r.originalModel)).size===rows.length,'DUPLICATE_SLOT');
  // Android's empty labels are rendered as "玩偶 N" after the pairing digest is computed.
  let variants=[`claw-v1|${obj.title}|${obj.marquee}|${obj.lineup}\n`];
  for(const {slot,png,originalModel} of rows){
    const {name,mood}=obj.toys[slot-1];
    const choices=name===`玩偶 ${slot}`?['',name]:[name];
    variants=variants.flatMap(prev=>choices.map(label=>prev+`${slot}|${png}|${originalModel}|${label}|${mood}\n`));
  }
  check(variants.some(text=>sha(text)===obj.id),'PAIR_DIGEST_MISMATCH');
}
function verifySource(data,archive) {
  const {obj,offsets,templateSha256}=split(data);
  const rows=[];
  let total=0;
  for(const [i,[a,b]] of offsets.entries()){
    const slot=i+1;
    const image=decode(data,a,4*MiB), png=sha(image);
    inspectPng(image);
    const glb=decode(data,b,48*MiB);
    total+=image.length+glb.length;
    check(total<=96*MiB,'ASSET_BUDGET_EXCEEDED');
    archive.add(imagePath(png),image);
    rows.push({slot,png,originalModel:sha(glb),originalBytes:glb.length,originalTriangles:inspect(glb)});
  }
  bind(obj,rows);
  return {obj,offsets,rows,templateSha256};
}

async function packageFiles(data,site,v){
  const archive=new Archive(path.join(site,config.assetsDirectory),worker);
  archive.load(v.previous,v['previous-sha256']);
  let page=v.sha256;
  if(Object.hasOwn(archive.works,page)){
    check(!v['web-owner'],'ALREADY_PUBLISHED');
    const original=fs.readFileSync(archive.assets+workPath(page)+'index.html','utf8');
    check(original.startsWith('<!DOCTYPE html><html lang="zh-CN"'),'ALREADY_PUBLISHED');
    page=englishId(v.sha256);
    check(!Object.hasOwn(archive.works,page),'ALREADY_PUBLISHED');
  }
  const carriedMaterialBytes=archive.materialBytes;
  const priorCodeBytes=archive.previous?archive.codeBytes:0;
  if(archive.previous)check(!!archive.previous.web===!!v['web-owner'],'WEB_PROJECT_CHANGED');
  const packed=v['web-owner'] ? await assembleWeb(data,v['web-owner'],archive,shell) : await assembleLegacy(data,archive,v,page);
  const {html,rows,templateSha256,pairDigest,lineup}=packed;
  const current=workPath(page);
  archive.add(current+'index.html',html);
  if(!archive.files.has('/index.html')){
    // Even the original root bookmark continues to open the first work.
    archive.add('/index.html','<!doctype html><html lang="en"><meta charset="utf-8"><meta http-equiv="refresh" content="0;url='+
      current+'"><title>Claw Club</title><a href="'+current+'">Open Claw Club</a></html>');
  }
  archive.works[page]=current;
  save(site+'/dist/worker.mjs',worker);
  save(site+'/taku.site.json',json(config));
  save(site+'/taku.assets.json',json({schema:'taku.sites.asset-manifest.v1',files:archive.materials}));
  return {schema:'claw-archive-v1',templateSha256,htmlSha256:sha(html),pairDigest,lineup,
    ...(packed.web ? {web:packed.web,resources:packed.resources,sitePairDigest:packed.sitePairDigest,
      compactModels:packed.compactModels} : {}),
    workPath:current,works:archive.works,files:[...archive.files.values()],models:rows,objects:archive.objects,
    addedCodeBytes:archive.codeBytes-priorCodeBytes,remainingCodeBytes:64*MiB-archive.codeBytes,
    codeBytes:archive.codeBytes,materialBytes:archive.materialBytes,materialCount:archive.materials.length,
    addedMaterialBytes:archive.materialBytes-carriedMaterialBytes,
    optimized:rows.filter(x=>x.siteModel!==x.originalModel).length};
}

async function assembleLegacy(data,archive,v,page){
  const {obj,offsets,rows,templateSha256}=verifySource(data,archive);
  for(const [i,row] of rows.entries()){
    const src=decode(data,offsets[i][1],48*MiB);
    const out=v['keep-original']?src:await optimize(src,row.originalTriangles);
    Object.assign(row,{siteModel:sha(out),bytes:out.length,triangles:inspect(out)});
    archive.add(modelPath(row.siteModel),out);
    // The user can supply local labels. Never propagate them (or a WhatsApp description) to a public Site.
    obj.toys[i]={name:'Toy #'+row.slot,mood:'',yaw:0,image:prefix+imagePath(row.png),model:modelPath(row.siteModel)};
  }
  check(new Set(rows.map(r=>r.siteModel)).size===rows.length,'DUPLICATE_MODEL');
  obj.title='Claw Club';
  obj.workPath=workPath(page);
  // Fetch the first rack while Three.js initialises. Its existing decoder
  // stays at two GLBs at a time so mobile memory use remains bounded.
  const preload=rows.slice(0,4).map(row=>
    `<link rel="preload" as="fetch" crossorigin href="${modelPath(row.siteModel)}">`).join('');
  const html=shell.template.replaceAll('@@COUNT@@',String(rows.length)).replace('@@DATA@@',()=>JSON.stringify(obj))
    .replace('</head>',()=>preload+'</head>');
  check(!/data:(image|video)\/[a-z0-9.+-]+[;,]/i.test(html) &&
    html.split(prefix+'/media/').length===rows.length+1,'INVALID_PUBLIC_RESOURCE');
  return {html,rows,templateSha256,pairDigest:obj.id,lineup:obj.lineup};
}

// Optional local-only packaging checks. Explicitly isolate HOME from the signed-in user.
function validate(skill,site,scratch,report) {
  const home=fs.mkdtempSync(scratch+'/.sandbox-');
  function run(command,status) {
    const res=spawnSync(process.execPath,['scripts/taku-publisher.mjs',command,'--project',site,'--json'],{
      cwd:skill,encoding:'utf8',stdio:['ignore','pipe','pipe'],timeout:120000,maxBuffer:4*MiB,
      env:{HOME:home,TMPDIR:home,PATH:'/system/bin:/usr/bin:/bin'}});
    check(!res.error && res.stdout,'CLI_NOT_AVAILABLE');
    const obj=JSON.parse(res.stdout);
    check(res.status===0&&obj.ok===true&&obj.status===status&&obj.requires_action===false,
      'PUBLISHER_REJECTED_'+command+'_'+String(obj.error_code||obj.status||'UNKNOWN').slice(0,64));
    return obj;
  }
  try {
    const valid=run('sites-validate','sites_valid'), built=run('sites-build','sites_built');
    for(const k of ['build_id','content_digest','manifest_digest','contract_version']) {
      check(built[k]&&built[k]===valid[k],'UNSTABLE_BUILD');
    }
    check(built.material_count===report.materialCount&&built.material_bytes===report.materialBytes&&
      built.total_bytes===report.codeBytes&&built.objects.length===report.objects.length+1&&report.objects.every(
        m=>built.objects.some(v=>v.kind==='asset'&&v.name===m.logicalPath&&v.sha256===m.sha256&&v.size===m.size)
      ),'PUBLISHER_MANIFEST_MISMATCH');
    Object.assign(report,{status:'offline_build_verified',buildId:built.build_id,contentDigest:built.content_digest});
    return {status:'local_preflight_passed',contract:built.contract_version,validate:valid.status,
      build:built.status,build_id:built.build_id,content_digest:built.content_digest,
      manifest_digest:built.manifest_digest,model_count:report.objects.filter(m=>m.logicalPath.endsWith('.glb')).length,code_count:built.objects.length,code_bytes:built.total_bytes,
      material_count:report.materialCount,material_bytes:built.material_bytes,owner_capacity_verified:false,authorization_verified:false};
  } finally {fs.rmSync(home,{recursive:true,force:true})}
}
async function main(){
  const {values:v}=parseArgs({options:{
    'web-owner':{type:'string'},previous:{type:'string'},'previous-sha256':{type:'string'},input:{type:'string'},out:{type:'string'},sha256:{type:'string'},skill:{type:'string'},'keep-original':{type:'boolean'}
  }});
  check(v.input&&v.out&&v.sha256,'INPUT_OUT_SHA256_REQUIRED');
  const out=path.resolve(v.out),parent=path.dirname(out);
  check(fresh(out),'FRESH_OUTPUT_REQUIRED');
  fs.mkdirSync(parent,{recursive:true,mode:0o700});
  const data=readSnapshot(path.resolve(v.input),v.sha256,!!v['web-owner']);
  const stage=fs.mkdtempSync(parent+'/.claw-build-');
  try {
    const site=stage+'/sites';
    const report={status:'project_assembled',published:false,externalShaChecked:true,inputSha256:v.sha256,
      ...await packageFiles(data,site,v)};
    const audit=v.skill?validate(path.resolve(v.skill),site,stage,report):{status:'unvalidated'};
    if(v.skill)save(stage+'/preflight.json',json({...audit,published:false}));
    delete report.objects;
    save(stage+'/report.json',json(report));
    check(fresh(out),'FRESH_OUTPUT_REQUIRED');
    fs.renameSync(stage,out);
    const {models,files,works,...summary}=report;
    console.log(JSON.stringify(summary));
  } finally {fs.rmSync(stage,{recursive:true,force:true})}
}
process.umask(0o077);
main().catch(e=>{
  const message=typeof e.message==='string' && /^[A-Z0-9_-]+$/i.test(e.message)?e.message:'PACK_FAILED';
  console.error(JSON.stringify({status:'failed',message,published:false}));
  process.exitCode=1;
});
