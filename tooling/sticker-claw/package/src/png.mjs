import {crc32} from 'node:zlib';
import {check} from './archive.mjs';

// Accept decoded sticker PNGs only. No text, EXIF, private chunks, trailing data or animation.
export function inspectPng(bytes) {
  check(bytes.length>=45&&bytes.toString('hex',0,16)==='89504e470d0a1a0a0000000d49484452','INVALID_PNG');
  const width=bytes.readUInt32BE(16),height=bytes.readUInt32BE(20);
  check(width>0&&height>0&&width<=4096&&height<=4096,'PNG_DIMENSIONS');
  let pixels=false;
  for(let pos=8;pos+12<=bytes.length;){
    const n=bytes.readUInt32BE(pos),tag=bytes.toString('latin1',pos+4,pos+8),end=pos+8+n;
    check(end+4<=bytes.length&&crc32(bytes.subarray(pos+4,end))===bytes.readUInt32BE(end),'INVALID_PNG_CRC');
    if(tag==='IEND'){
      check(n===0&&pixels&&end+4===bytes.length,'INVALID_PNG_END');
      return;
    }
    if(tag==='IDAT'&&n>0)pixels=true;
    check((tag==='IHDR'&&pos===8)||['IDAT','PLTE','tRNS','cHRM','gAMA','pHYs','sBIT','sRGB','iCCP'].includes(tag),
      'UNSUPPORTED_PNG_CHUNK');
    pos=end+4;
  }
  throw Error('MISSING_PNG_END');
}
