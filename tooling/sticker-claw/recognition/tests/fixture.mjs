// Geometry only. No WhatsApp account, chat data, third-party character or user asset.
import {deflateRawSync} from 'node:zlib';
import {crc32} from '../media/webview/decode.mjs';

const constant=k=>({a:0,k});
export function geometry(kind=0) {
  const colors=['#F67749','#017467','#5596EF'];
  const start=[-200,256,0], middle=[256,256,0], end=[716,256,0];
  const pos={a:1,k:[
    {t:0,s:start,e:middle,i:{x:0.7,y:0.7},o:{x:0.3,y:0.3}},
    {t:14,s:middle,e:middle,h:1},
    {t:18,s:middle,e:end,i:{x:0.7,y:0.7},o:{x:0.3,y:0.3}},
    {t:30,s:end}
  ]};
  const transform={o:constant(100),r:constant(0),p:pos,a:constant([147,162,0]),s:constant([100,100,100])};
  return {v:'5.10.0',w:512,h:512,ip:0,op:31,fr:30,ddd:0,assets:[],layers:[
    {ty:1,ind:1,ip:0,op:31,st:0,sr:1,bm:0,ddd:0,ks:transform,sw:294,sh:324,sc:colors[kind]}
  ]};
}
export function archive(files,{descriptor=true,store=false}={}) {
  const records=[], directory=[];
  let pos=0;
  for(const [name,payload] of files) {
    const bytes=Buffer.from(payload),pack=store?bytes:deflateRawSync(bytes),filename=Buffer.from(name);
    const flags=descriptor?0x808:0x800,method=store?0:8;
    const info = Buffer.alloc(12);
    info.writeUInt32LE(crc32(bytes),0);info.writeUInt32LE(pack.length,4);info.writeUInt32LE(bytes.length,8);
    const lh=Buffer.alloc(30);
    lh.writeUInt32LE(0x04034b50);lh.writeUInt16LE(20,4);lh.writeUInt16LE(flags,6);lh.writeUInt16LE(method,8);
    if(!descriptor)info.copy(lh,14);
    lh.writeUInt16LE(filename.length,26);
    const cd=Buffer.alloc(46);cd.writeUInt32LE(0x02014b50);cd.writeUInt16LE(20,4);cd.writeUInt16LE(20,6);
    cd.writeUInt16LE(flags,8);cd.writeUInt16LE(method,10);info.copy(cd,16);cd.writeUInt16LE(filename.length,28);
    cd.writeUInt32LE(pos,42);
    records.push(lh,filename,pack);directory.push(cd,filename);
    if(descriptor)records.push(Buffer.from('504b0708','hex'),info);
    pos+=lh.length+filename.length+pack.length+(descriptor?16:0);
  }
  const index=Buffer.concat(directory);
  const tail=Buffer.alloc(22);tail.writeUInt32LE(0x06054b50);tail.writeUInt16LE(files.length,8);
  tail.writeUInt16LE(files.length,10);tail.writeUInt32LE(index.length,12);tail.writeUInt32LE(pos,16);
  return Buffer.concat([...records,index,tail]);
}
export const pack=(kind=0,metadata='ignored')=>archive([
  ['animation/',''],['animation/animation.json',JSON.stringify(geometry(kind))],
  ['animation/animation.json.overridden_metadata',metadata]
]);
