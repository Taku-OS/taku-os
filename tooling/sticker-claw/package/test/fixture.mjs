/** Offline test input. Deliberately unregistered textures and meshes, never part of either shipped bundle. */
import fs from 'node:fs';
import path from 'node:path';
import {crc32,deflateSync} from 'node:zlib';
import {fileURLToPath} from 'node:url';
import {spawnSync} from 'node:child_process';
import {BoxGeometry} from 'three';
import {sha} from '../src/archive.mjs';

const root=fileURLToPath(new URL('../',import.meta.url));
const game=path.resolve(process.env.CLAW_SYSTEM||root+'../../../system','assistant/assets/skills/taku-sticker-claw/scripts/game');
const uint=(value,be=false)=>{
  const b=Buffer.alloc(4);
  if(be)b.writeUInt32BE(value);else b.writeUInt32LE(value);
  return b;
};
function png(k){
  const chunk=(type,data)=>{
    const bytes=Buffer.concat([Buffer.from(type),data]);
    return Buffer.concat([uint(data.length,true),bytes,uint(crc32(bytes),true)]);
  };
  const hdr=Buffer.from([0,0,0,1,0,0,0,1,8,2,0,0,0]);
  return Buffer.concat([Buffer.from('89504e470d0a1a0a','hex'),chunk('IHDR',hdr),
    chunk('IDAT',deflateSync(Buffer.from([0,(31*k)%256,116,255-15*k]))),chunk('IEND',Buffer.alloc(0))]);
}
function glb(k){
  const mesh=new BoxGeometry(1,k*.01+.7,.42);
  const doc={asset:{version:'2.0'},scene:0,scenes:[{nodes:[0]}],nodes:[{mesh:0}],
    meshes:[{primitives:[{attributes:{POSITION:0,NORMAL:1,TEXCOORD_0:2},indices:3,material:0}]}],
    materials:[{pbrMetallicRoughness:{baseColorTexture:{index:0},metallicFactor:.1}}],
    images:[],textures:[],accessors:[],bufferViews:[]};
  const chunks=[];
  let size=0;
  function append(bytes){
    const i=doc.bufferViews.push({buffer:0,byteOffset:size,byteLength:bytes.length})-1;
    const padding=Buffer.alloc((4-bytes.length%4)%4);
    chunks.push(bytes,padding);
    size+=bytes.length+padding.length;
    return i;
  }
  for(const attr of [mesh.attributes.position,mesh.attributes.normal,mesh.attributes.uv,mesh.index]){
    doc.accessors.push({bufferView:append(Buffer.from(attr.array.buffer)),componentType:attr===mesh.index?5123:5126,
      type:attr.itemSize===1?'SCALAR':'VEC'+attr.itemSize,count:attr.count});
  }
  doc.accessors[0].min=[-.5,-.5,-.5];
  doc.accessors[0].max=[.5,.5,.5];
  for(let i=0;i<3;i++){
    doc.images.push({bufferView:append(png(k+i)),mimeType:'image/png'});
    doc.textures.push({source:i});
  }
  doc.buffers=[{byteLength:size}];
  const data=JSON.stringify(doc);
  const json=Buffer.from(data.padEnd(Math.ceil(data.length/4)*4));
  return Buffer.concat([Buffer.from('glTF'),uint(2),uint(json.length+28+size),uint(json.length),
    Buffer.from('JSON'),json,uint(size),uint(0x004e4942),...chunks]);
}

export function assemble(dir,name,ids,label=''){
  const cwd=path.join(dir,name);
  fs.mkdirSync(cwd);
  const lineup='123456789'.slice(0,ids.length);
  let manifest='claw-v1|表情娃娃机|CLAW CLUB|'+lineup+'\n';
  for(const [i,id] of ids.entries()){
    const image=png(id),model=glb(id);
    fs.writeFileSync(cwd+'/'+(i+1)+'.png',image);
    fs.writeFileSync(cwd+'/'+(i+1)+'.glb',model);
    manifest+=[i+1,sha(image),sha(model),label,''].join('|')+'\n';
  }
  fs.writeFileSync(cwd+'/pairs.txt',manifest);
  // Host equivalent of the Android PATH and toybox base64. No change to the asset or digest check.
  const script=fs.readFileSync(game+'/assemble.sh','utf8')
    .replace('export PATH=/system/bin','export PATH=/usr/bin:/bin:/usr/sbin:/sbin')
    .replaceAll('base64 -w 0 ','openssl base64 -A -in ')
    .replace('sha256sum <','shasum -a 256 <');
  fs.writeFileSync(cwd+'/assemble.sh',script);
  fs.copyFileSync(game+'/shell.html',cwd+'/shell.html');
  const input=cwd+'/game.html';
  const res=spawnSync('sh',[cwd+'/assemble.sh',cwd,input],{encoding:'utf8'});
  if(res.status)throw Error(res.stderr);
  const digest=sha(fs.readFileSync(input));
  if(res.stdout.trim()!=='OK count='+ids.length+' sha256='+digest)throw Error('bad assembler result');
  return {input,digest};
}
export function pack(dir,name,source,previous,previousHash){
  const out=dir+'/'+name;
  const args=[root+'pack.mjs','--input',source.input,'--sha256',source.digest,'--out',out];
  if(previous)args.push('--previous',previous,'--previous-sha256',previousHash??sha(fs.readFileSync(previous+'/report.json')));
  if(process.env.CLAW_LOCAL_SKILL)args.push('--skill',process.env.CLAW_LOCAL_SKILL);
  const res=spawnSync(process.execPath,args,{encoding:'utf8',timeout:120000});
  if(res.error)throw res.error;
  if(res.status)throw Error(JSON.parse(res.stderr).message);
  return {out,report:JSON.parse(fs.readFileSync(out+'/report.json'))};
}
if(process.argv[1]===fileURLToPath(import.meta.url)) {
  const dir=path.resolve(process.argv[2]);
  const old=pack(dir,'first',assemble(dir,'one',[1]));
  pack(dir,'second',assemble(dir,'eight',[8,7,6,5,4,3,2,1]),old.out);
}
