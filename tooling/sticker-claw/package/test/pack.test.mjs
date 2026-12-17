import {test} from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {layout,arrangement} from '../web/lineup.js';
import {Archive,sha,MiB,modelPath,imagePath} from '../src/archive.mjs';
import {assemble,pack} from './fixture.mjs';

function temporary(t){
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),'claw-fixture-'));
  t.after(()=>fs.rmSync(dir,{recursive:true,force:true}));
  return dir;
}
const read=(out,name)=>fs.readFileSync(out+'/sites/dist/assets'+name);

test('Android shell and packer accept 1 through 8 distinct pairs without a name or index',t=>{
  const dir=temporary(t);
  for(let count=1;count<=8;count++){
    const {slots,home}=layout(count);
    assert.ok(slots[home]);
    assert.equal(new Set(slots.map(s=>[s.x,s.z].join(','))).size,count);
    assert.ok(slots.every(s=>Math.abs(s.x)<=1.7&&s.z>=-1.12&&s.z<=1.08));
    if(count>6){
      assert.equal(new Set(slots.map(s=>s.height)).size,3);
      assert.equal(new Set(slots.map(s=>s.z)).size,3);
    }
    const ids=Array.from({length:count},(_,i)=>i+1);
    const source=assemble(dir,'local'+count,ids,count===2?'private label':'');
    const {out,report:r}=pack(dir,'site'+count,source);
    assert.equal(r.status,process.env.CLAW_LOCAL_SKILL?'offline_build_verified':'project_assembled');
    assert.equal(r.published,false);
    assert.equal(r.templateSha256,'b527f8930e240464c628e1a7413053fd61ed3269f4132c9d3a09cd41be0e4c87');
    assert.equal(r.workPath,'/works/'+source.digest+'/');
    assert.equal(r.lineup,arrangement(count,'invalid'));
    assert.equal(r.models.length,count);
    assert.equal(r.materialCount,count);
    assert.equal(r.addedMaterialBytes,r.materialBytes);
    assert.equal(r.codeBytes,r.files.filter(f=>!f.logicalPath.endsWith('.png')).reduce((sum,v)=>sum+v.size,
      fs.statSync(out+'/sites/dist/worker.mjs').size));
    const html=read(out,r.workPath+'index.html');
    assert.equal(sha(html),r.htmlSha256);
    assert.match(html.toString(),/<html lang="en"/);
    assert.match(html.toString(),/<title>Claw Club<\/title>/);
    assert.match(html.toString(),/"name":"Toy #1"/);
    assert.doesNotMatch(html.toString(),/\p{Script=Han}/u);
    assert.doesNotMatch(read(out,'/index.html').toString(),/\p{Script=Han}/u);
    assert.doesNotMatch(html.toString(),/private label|data:image\/png;base64,|\/data\/local\/|@@DATA@@|@@COUNT@@/);
    assert.deepEqual(JSON.parse(fs.readFileSync(out+'/sites/taku.site.json')).siteManifest.auth,{mode:'none',scopes:[]});
    assert.ok(JSON.parse(fs.readFileSync(out+'/sites/taku.assets.json')).files
      .every(f=>f.retention==='permanent'&&f.visibility==='public'&&f.logicalPath===imagePath(f.sha256)));
  }
});
test('fail closed on duplicate, impossible count, template drift, sticker damage or broken pairing', t=>{
  const dir=temporary(t);
  assert.throws(()=>assemble(dir,'dup',[1,1]),/DUPLICATE_SLOT/);
  assert.throws(()=>assemble(dir,'invalid',[1,2,3,4,5,6,7,8,9]),/INVALID_HEADER/);
  const src=assemble(dir,'ok',[1,2]);
  const text=fs.readFileSync(src.input,'utf8');
  assert.throws(()=>pack(dir,'rejected',{...src,digest:'0'.repeat(64)}),/EXPORT_SHA_MISMATCH/);
  for(const [before,after,reason] of [
    ['口袋娃娃机','unsafe',/UNTRUSTED_TEMPLATE/],
    ['玩偶 1','玩偶 x',/PAIR_DIGEST_MISMATCH/],
    ['"lineup":"12"','"lineup":"11"',/UNEXPECTED_MACHINE/],
    ['base64,iVBOR','base64,FVBOR',/INVALID_PNG/],
    ['"embedded":"Z2xU','"embedded":"A2xU',/INVALID_GLB/]
  ]){
    const bad=text.replace(before,after);
    assert.notEqual(bad,text);
    fs.writeFileSync(src.input,bad);
    assert.throws(()=>pack(dir,'rejected',{...src,digest:sha(bad)}),reason);
    assert.ok(!fs.existsSync(dir+'/rejected'));
  }
});
test('append reuses shared objects and keeps every historical byte, including root and original artwork',t=>{
  const dir=temporary(t);
  const a=pack(dir,'a',assemble(dir,'first',[3,2,1]));
  const source=assemble(dir,'second',[1,3,4]);
  const anchor=sha(fs.readFileSync(a.out+'/report.json'));
  fs.writeFileSync(a.out+'/sites/dist/assets/unrelated.txt','private');
  const b=pack(dir,'b',source,a.out,anchor);
  assert.equal(Object.keys(b.report.works).length,2);
  assert.equal(b.report.materialCount,4);
  assert.equal(b.report.addedMaterialBytes,b.report.materialBytes-a.report.materialBytes);
  assert.ok(b.report.addedMaterialBytes>0&&b.report.addedMaterialBytes<a.report.materialBytes);
  assert.equal(b.report.files.filter(f=>f.logicalPath.endsWith('.glb')).length,4);
  assert.equal(b.report.works[a.report.inputSha256],a.report.workPath);
  assert.ok(!fs.existsSync(b.out+'/sites/dist/assets/unrelated.txt'));
  for(const f of a.report.files)assert.equal(sha(read(b.out,f.logicalPath)),f.sha256);
  assert.throws(()=>pack(dir,'unsafe',source,a.out,'f'.repeat(64)),/HISTORY_DIGEST_MISMATCH/);
  fs.appendFileSync(a.out+'/sites/dist/assets'+a.report.workPath+'index.html','tamper');
  assert.throws(()=>pack(dir,'unsafe',source,a.out,anchor),/HISTORY_DIGEST_MISMATCH/);
  assert.ok(!fs.existsSync(dir+'/unsafe'));
});
test('material quota and code budget are independent. Never discard an older object to fit',t=>{
  const dir=temporary(t);
  const archive=new Archive(dir,'worker');
  const chunk=Buffer.from('test');
  archive.codeBytes=64*MiB;
  archive.add(imagePath(sha(chunk)),chunk);
  assert.throws(()=>archive.add(modelPath(sha(chunk)),chunk),/ARTIFACT_TOO_LARGE/);
  assert.equal(archive.materialBytes,4);
  assert.equal(archive.files.size,1);
  archive.materials.length=1000;
  const next=Buffer.from('next');
  assert.throws(()=>archive.add(imagePath(sha(next)),next),/MATERIAL_LIMIT/);
});

test('an English edition adds one stable page and reuses the original stickers and GLBs', t=>{
  const dir=temporary(t);
  const input=assemble(dir,'old',[3,2,1]);
  const first=pack(dir,'first',input);
  const file=first.report.workPath+'index.html';
  assert.throws(()=>pack(dir,'english-again',input,first.out),/ALREADY_PUBLISHED/);
  // Model the verified archive of an earlier Chinese release.
  const old=read(first.out,file).toString().replace('lang="en"','lang="zh-CN"');
  fs.writeFileSync(first.out+'/sites/dist/assets'+file,old);
  Object.assign(first.report.files.find(f=>f.logicalPath===file),{size:Buffer.byteLength(old),sha256:sha(old)});
  first.report.htmlSha256=sha(old);
  fs.writeFileSync(first.out+'/report.json',JSON.stringify(first.report));
  const version=pack(dir,'english',input,first.out);
  assert.equal(version.report.workPath,'/works/'+sha('claw-en-v1/'+input.digest)+'/');
  assert.equal(version.report.inputSha256,input.digest);
  assert.equal(version.report.addedMaterialBytes,0);
  assert.equal(version.report.files.length,first.report.files.length+1);
  assert.equal(read(version.out,file).toString(),old);
  assert.match(read(version.out,version.report.workPath+'index.html').toString(),/<html lang="en"/);
  assert.throws(()=>pack(dir,'again',input,version.out),/ALREADY_PUBLISHED/);
  const next=pack(dir,'next',assemble(dir,'other',[1,2]),version.out);
  for(const f of version.report.files)assert.equal(sha(read(next.out,f.logicalPath)),f.sha256);
});
