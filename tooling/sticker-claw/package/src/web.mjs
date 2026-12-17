/** Web exports have a separate entrypoint and grammar. No ZIP path touches disk, and no
 * project JavaScript is imported, evaluated or embedded into a publisher execution context. */
import {createHash} from 'node:crypto';
import {inflateRawSync, crc32, gzipSync} from 'node:zlib';
import {MiB, check, sha, imagePath, binPath} from './archive.mjs';
import {inspect, optimize} from './mesh.mjs';
import {inspectPng} from './png.mjs';

const decode = data => new TextDecoder('utf-8',{fatal:true}).decode(data);
const sourceNames = ['index.html','style.css','game.js','claw/manifest.json'];
const asset = /^claw\/[1-8]\.(png|glb)$/;
const hex = /^[0-9a-f]{64}$/;

// The system emits a small ZIP32 using java.util.zip (level 0, optional signed
// data descriptors). Bound the output BEFORE inflating. Reject aliases, hidden
// local entries, extra members and directory disagreement, including ZIP64.
function entries(zip){
  const u16 = n => zip.readUInt16LE(n), u32 = n => zip.readUInt32LE(n);
  const end = zip.length-22;
  check(end>0 && u32(end)===0x06054b50 && u32(end+4)===0 && u16(end+20)===0,'INVALID_WEB_ZIP');
  const count=u16(end+10), directory=u32(end+16);
  check(count===u16(end+8) && count>=5 && count<=21 && directory+u32(end+12)===end,'INVALID_WEB_ZIP');
  const files = new Map();
  let pos=directory, start=0, code=0, assets=0;
  for(let i=0; i<count; i++){
    check(pos+46<=end && u32(pos)===0x02014b50 && u32(pos+42)===start &&
      u16(pos+34)===0 && u32(start)===0x04034b50,'INVALID_WEB_ZIP');
    const flags=u16(pos+8),method=u16(pos+10),crc=u32(pos+16),packed=u32(pos+20),size=u32(pos+24);
    const n=u16(pos+28), key=decode(zip.subarray(pos+46,pos+46+n));
    check((flags&~0x808)===0 && (method===0||method===8) && n>0 && n<=64 &&
      u16(start+6)===flags && u16(start+8)===method && u16(start+26)===n &&
      decode(zip.subarray(start+30,start+30+n))===key && !files.has(key),'INVALID_WEB_ENTRY');
    if(i===0)check(key==='web.json'&&size>0&&size<=65536,'INVALID_WEB_HEADER');
    else if(asset.test(key)) {
      assets+=size;
      check(size>0 && size<=(key.endsWith('.png')?4:15)*MiB && assets<=96*MiB,'WEB_ASSET_LIMIT');
    } else {
      code+=size;
      check(sourceNames.includes(key) && code<=2*MiB && (key!=='claw/manifest.json'||size<=65536),'INVALID_WEB_FILE');
    }
    const offset=start+30+n+u16(start+28), stop=offset+packed;
    check(stop<=directory,'INVALID_WEB_ZIP');
    const data=zip.subarray(offset,stop);
    const bytes=method===0?data:inflateRawSync(data,{maxOutputLength:size+1});
    check(bytes.length===size && crc32(bytes)===crc,'WEB_ENTRY_CHANGED');
    files.set(key,bytes);
    const desc=(flags&8)?stop+4:start+14;
    check((!(flags&8)||u32(stop)===0x08074b50) && u32(desc)===crc && u32(desc+4)===packed &&
      u32(desc+8)===size,'INVALID_WEB_DESCRIPTOR');
    start=stop+((flags&8)?16:0);
    pos+=46+n+u16(pos+30)+u16(pos+32);
  }
  check(start===directory && pos===end,'INVALID_WEB_ZIP');
  return files;
}

export function readWeb(zip, owner) {
  const files=entries(zip);
  const header=JSON.parse(decode(files.get('web.json')));
  files.delete('web.json');
  const {project,version}=header;
  check(hex.test(owner) && owner===header.owner,'WEB_ACCOUNT_CHANGED');
  check(Object.keys(header).length===4 && typeof project==='string' && /^[a-z][a-z0-9-]{0,47}$/.test(project)
    && typeof version==='string' && hex.test(version) && Array.isArray(header.files)
    && header.files.length===files.size && files.get('index.html')?.length>0 && files.has('claw/manifest.json'),
    'INVALID_WEB_HEADER');
  const digest=createHash('sha256');
  let last='', i=0;
  const sources=Object.create(null);
  for(const [name,data] of files){
    const row=header.files[i++];
    check(last<name && Object.keys(row).length===3 && row.path===name && row.size===data.length &&
      sha(data)===row.sha256,'WEB_ENTRY_CHANGED');
    last=name;
    const head=Buffer.alloc(name.length+6);
    head.writeUInt16BE(name.length);
    head.write(name,2,'ascii');
    head.writeUInt32BE(data.length,name.length+2);
    digest.update(head).update(data);
    if(sourceNames.includes(name))sources[name]=decode(data);
  }
  check(digest.digest('hex')===version,'WEB_VERSION_CHANGED');
  const manifest=JSON.parse(sources['claw/manifest.json']);
  const items=manifest.items;
  check(Object.keys(manifest).length===2 && manifest.version===1 && Array.isArray(items)
    && items.length>=1 && items.length<=8 && files.size===Object.keys(sources).length+2*items.length,
    'INVALID_WEB_MANIFEST');
  const seen=new Set();
  const rows=items.map((item,i)=>{
    const slot=i+1;
    check(Object.keys(item).length===3 && item.id===slot,'INVALID_WEB_MANIFEST');
    for(const ext of ['png','glb']){
      const file=files.get('claw/'+slot+'.'+ext);
      check(file && sha(file)===item[ext] && !seen.has(item[ext]),'WEB_PAIR_CHANGED');
      seen.add(item[ext]);
    }
    inspectPng(files.get('claw/'+slot+'.png'));
    const glb=files.get('claw/'+slot+'.glb');
    return {slot,png:item.png,originalModel:item.glb,originalBytes:glb.length,originalTriangles:inspect(glb,true)};
  });
  return {web:{project,version},files,sources,rows};
}

// Reuse the anchored archive's exact object for an unchanged source. In
// particular a v125 archive must not spend its remaining space re-encoding the
// seven unchanged toys when publishing a replacement. Never interpolate a
// previous report object as-is in HTML.
function previousModel(archive,row){
  const old=archive.previous?.models.find(r=>r.originalModel===row.originalModel);
  if(!old)return;
  const ref=archive.previous.resources.pairs[old.slot-1].model;
  const {hash,size,raw,length}=ref;
  check(typeof hash==='string'&&hex.test(hash)&&hash===old.gzipSha256&&
    typeof raw==='string'&&hex.test(raw)&&raw===old.siteModel&&
    Number.isSafeInteger(size)&&size===archive.files.get(binPath(hash))?.size&&
    Number.isSafeInteger(length)&&length>0&&length<=15*MiB&&
    Number.isSafeInteger(old.triangles)&&old.triangles>0&&old.triangles<=row.originalTriangles&&
    old.originalBytes===row.originalBytes&&old.originalTriangles===row.originalTriangles,'INVALID_WEB_HISTORY');
  row.triangles=old.triangles;
  if(old.meshError!==undefined)row.meshError=old.meshError;
  if(old.compact===true)row.compact=true;
  return {hash,size,raw,length};
}

export async function assembleWeb(zip, owner, archive, shell) {
  const {web,files,sources,rows}=readWeb(zip,owner);
  if(archive.previous)check(archive.previous.web.project===web.project,'WEB_PROJECT_CHANGED');
  // Only the verified loader and digests are HTML. Project sources are inert
  // binary objects on the Site. The visitor decodes them inside the sandbox.
  function compressed(data){
    const bytes=gzipSync(data,{level:6});
    const digest=sha(bytes);
    archive.add(binPath(digest),bytes);
    return {hash:digest,size:bytes.length,raw:sha(data),length:data.length};
  }
  // Reserve room for a rack change on v125 stations. Choose once for all
  // new meshes, never change an object referenced by an existing URL.
  const compact=archive.codeBytes>=48*MiB;
  const modules=compressed(Buffer.from(JSON.stringify(shell.runtime)));
  const manifest='claw/manifest.json', pairDigest=sha(sources[manifest]);
  const served=JSON.parse(sources[manifest]);
  const pairs=[];
  let compactModels=0;
  // One mesh at a time keeps the simplifier's working set bounded on Android.
  for(const row of rows){
    const png=files.get('claw/'+row.slot+'.png'), glb=files.get('claw/'+row.slot+'.glb');
    archive.add(imagePath(row.png),png);
    let model=previousModel(archive,row);
    if(!model){
      const output=await optimize(glb,row.originalTriangles,row,compact);
      if(row.compact)compactModels++;
      row.triangles=inspect(output,true);
      model=compressed(output);
    }
    Object.assign(row,{siteModel:model.raw,bytes:model.size,gzipSha256:model.hash});
    served.items[row.slot-1].glb=model.raw;
    pairs.push({model,png:{hash:row.png,size:png.length}});
    files.delete('claw/'+row.slot+'.glb');
  }
  check(new Set(rows.map(row=>row.siteModel)).size===rows.length,'DUPLICATE_MODEL');
  // Preserve the authored code and exact local pairing digest. The visitor's
  // reserved manifest must describe the GLB bytes that it can actually fetch.
  sources[manifest]=JSON.stringify(served);
  const project=compressed(Buffer.from(JSON.stringify(sources)));
  // Only numbers and SHA-256 hex strings are interpolated into the trusted shell.
  const resources={modules,project,pairs};
  const html=shell.guest.replace('/*__RESOURCES__*/',()=>JSON.stringify(resources));
  return {html,rows,web,compactModels,templateSha256:sha(shell.guest),pairDigest,sitePairDigest:sha(sources[manifest]),
    lineup:rows.map(r=>r.slot).join(''),resources};
}
