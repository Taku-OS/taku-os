// Browser + Node. Untrusted files are never unpacked to disk. Only the one
// animation payload is decompressed, bounded by its declared and actual length.
export const MAX_INPUT = 8 * 1024 * 1024;
const MAX_JSON = 2 * 1024 * 1024;
const utf8 = new TextDecoder('utf-8', { fatal: true });
const ascii = (bytes, pos, n) => String.fromCharCode(...bytes.subarray(pos, pos+n));
function requireOk(ok, reason) { if (!ok) throw new Error(reason); }
const crcTable = Uint32Array.from({length:256}, (_, n) => {
  for(let i=0;i<8;i++) n = (n>>>1) ^ (n&1 ? 0xedb88320 : 0);
  return n;
});
export function crc32(bytes) {
  let n = 0xffffffff;
  for (const b of bytes) n = crcTable[(n ^ b) & 255] ^ (n>>>8);
  return (~n) >>> 0;
}
export async function sha256(bytes) {
  const digest = await crypto.subtle.digest('SHA-256', bytes);
  return Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2,'0')).join('');
}

async function inflate(compressed, size) {
  const reader = new Blob([compressed]).stream().pipeThrough(new DecompressionStream('deflate-raw')).getReader();
  let cursor = 0;
  const result = new Uint8Array(size);
  try {
    while (true) {
      const {done, value} = await reader.read();
      if (done) break;
      requireOk(cursor + value.length <= size, 'WAS_INFLATION_LIMIT');
      result.set(value, cursor);
      cursor += value.length;
    }
    requireOk(cursor === size, 'WAS_BAD_SIZE');
  } finally {
    await reader.cancel().catch(()=>{});
  }
  return result;
}
export async function readWas(bytes) {
  requireOk(bytes.length >= 22 && bytes.length <= MAX_INPUT, 'WAS_ARCHIVE_SIZE');
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const u16 = at => view.getUint16(at, true);
  const u32 = at => view.getUint32(at, true);
  const end = bytes.length-22; // no comments, spanning volumes or ZIP64
  requireOk(u32(end)===0x06054b50 && u16(end+20)===0 && u32(end+4)===0, 'WAS_BAD_END');
  const count = u16(end+10), central = u32(end+16);
  requireOk(count > 0 && count <= 32 && u16(end+8)===count && central+u32(end+12)===end, 'WAS_BAD_DIRECTORY');
  let offset = central, target, expanded = 0;
  const names = new Set(), ranges=[];
  for (let i=0; i<count; i++) {
    requireOk(offset+46<=end && u32(offset)===0x02014b50,'WAS_BAD_ENTRY');
    const flags = u16(offset+8), method=u16(offset+10), crc=u32(offset+16);
    const packed=u32(offset+20), size=u32(offset+24), nameLen=u16(offset+28), local=u32(offset+42);
    const next = offset+46+nameLen+u16(offset+30)+u16(offset+32);
    requireOk(next<=end && nameLen>0 && nameLen<=256 && u16(offset+34)===0,'WAS_BAD_ENTRY');
    requireOk(!(flags & ~0x080e) && [0,8].includes(method) && ((u32(offset+38)>>>28)!==10), 'WAS_UNSAFE_ENTRY');
    const name = utf8.decode(bytes.subarray(offset+46,offset+46+nameLen));
    const segments = name.replace(/\/$/,'').split('/');
    requireOk(segments.every(s => /^[\w .-]+$/.test(s) && !['.','..'].includes(s)) && !names.has(name.toLowerCase()), 'WAS_BAD_NAME');
    names.add(name.toLowerCase());
    expanded+=size;
    requireOk(expanded<=MAX_INPUT && size<=MAX_JSON && size<=512*Math.max(1,packed), 'WAS_INFLATION_LIMIT');
    requireOk(local+30+nameLen<=central && u32(local)===0x04034b50 &&
      u16(local+6)===flags && u16(local+8)===method && u16(local+26)===nameLen &&
      utf8.decode(bytes.subarray(local+30, local+30+nameLen))===name,'WAS_LOCAL_MISMATCH');
    const start=local+30+nameLen+u16(local+28);
    requireOk(start+packed<=central && (method===8 || packed===size),'WAS_TRUNCATED');
    if (!(flags & 8)) requireOk(u32(local+14)===crc && u32(local+18)===packed && u32(local+22)===size, 'WAS_HEADER_MISMATCH');
    ranges.push([local,start+packed]);
    if(name==='animation/animation.json') target={start,packed,size,crc,method};
    offset=next;
  }
  ranges.sort((a,b)=>a[0]-b[0]);
  requireOk(offset===end && ranges.every((r,i)=>!i || ranges[i-1][1]<=r[0]),'WAS_OVERLAP');
  requireOk(target && target.size>0, 'WAS_PAYLOAD_MISSING');
  const part=bytes.subarray(target.start,target.start+target.packed);
  const raw=target.method===8 ? await inflate(part,target.size) : part;
  requireOk(crc32(raw)===target.crc,'WAS_CRC_MISMATCH');
  return raw;
}

export function parseAnimation(payload) {
  requireOk(payload.length<=MAX_JSON,'LOTTIE_JSON_SIZE');
  const data = JSON.parse(utf8.decode(payload));
  requireOk(data && Array.isArray(data.layers) && Array.isArray(data.assets ?? []),'LOTTIE_STRUCTURE');
  requireOk([data.w,data.h].every(n=>Number.isInteger(n) && n>0 && n<=2048)
    && Number.isFinite(data.fr) && data.fr>0 && data.fr<=120
    && Number.isFinite(data.ip) && Number.isFinite(data.op)
    && data.op>data.ip && data.op-data.ip<=1200, 'LOTTIE_TIMING_OR_DIMENSIONS');
  let nodes = 0;
  function validate(value, level=0) {
    requireOk(level<90 && ++nodes<350000, 'LOTTIE_COMPLEXITY');
    if (typeof value==='number') requireOk(Number.isFinite(value) && Math.abs(value)<=1e10,'LOTTIE_NUMBER');
    if (value && typeof value==='object') for (const [k,v] of Object.entries(value)) {
      requireOk(!['__proto__','constructor','prototype'].includes(k), 'LOTTIE_BAD_KEY');
      requireOk(!(k==='x' && typeof v==='string' && v.trim()), 'LOTTIE_EXPRESSION');
      requireOk(!(value.ty==='rp' && k==='c' && (!Number.isInteger(v?.k) || v.k>64)), 'LOTTIE_COMPLEXITY');
      validate(v,level+1);
    }
  }
  validate(data);
  requireOk(!data.fonts?.list?.length && !data.chars?.length,'LOTTIE_FONTS_UNSUPPORTED');
  const assets = new Map();
  for (const asset of data.assets || []) {
    requireOk(asset && !('p' in asset) && !('u' in asset) && Array.isArray(asset.layers),'LOTTIE_EXTERNAL_ASSET');
    requireOk(!assets.has(asset.id),'LOTTIE_DUPLICATE_ASSET');
    assets.set(asset.id,asset.layers);
  }
  let expanded=0;
  function layers(list, trail) {
    const byId = new Map(list.map(layer=>[layer.ind,layer]));
    for (const layer of list) {
      requireOk(++expanded<=1024 && trail.length<=18,'LOTTIE_LAYER_LIMIT');
      requireOk([0,1,3,4].includes(layer.ty), 'LOTTIE_LAYER_UNSUPPORTED');
      const parents = new Set();
      let parent=layer;
      while (parent && parent.parent != null) {
        requireOk(!parents.has(parent) && parents.size<64,'LOTTIE_PARENT_CYCLE');
        parents.add(parent);
        parent=byId.get(parent.parent);
      }
      if (layer.ty===0) {
        requireOk(assets.has(layer.refId) && !trail.includes(layer.refId),'LOTTIE_ASSET_CYCLE');
        layers(assets.get(layer.refId), [...trail,layer.refId]);
      }
    }
  }
  layers(data.layers,[]);
  return data;
}

export function imageHeader(b) {
  requireOk(b.length>=14 && b.length<=MAX_INPUT,'IMAGE_SIZE');
  const view=new DataView(b.buffer,b.byteOffset,b.byteLength);
  const width16 = i=>view.getUint16(i,true);
  const le24 = i=>width16(i)+b[i+2]*65536;
  function check(type,width,height) {
    requireOk(width>0 && height>0 && width<=4096 && height<=4096 && width*height<=9437184, 'IMAGE_DIMENSIONS');
    return {type,width,height};
  }
  if (b.length>=24 && view.getUint32(0)===0x89504e47 && view.getUint32(4)===0x0d0a1a0a && ascii(b,12,4)==='IHDR')
    return check('image/png',view.getUint32(16),view.getUint32(20));
  if (['GIF87a','GIF89a'].includes(ascii(b,0,6))) return check('image/gif',width16(6),width16(8));
  if (ascii(b,0,4)==='RIFF' && ascii(b,8,4)==='WEBP' && b.length>=30) {
    const chunk=ascii(b,12,4);
    if (chunk==='VP8X') return check('image/webp',le24(24)+1,le24(27)+1);
    if (chunk==='VP8 ') return check('image/webp',width16(26)&16383,width16(28)&16383);
    if (chunk==='VP8L') {
      const v=view.getUint32(21,true);
      return check('image/webp',(v&16383)+1,((v>>>14)&16383)+1);
    }
  }
  if (b[0]===255 && b[1]===216) {
    let i=2;
    while(i+9<b.length && b[i]===255) {
      while(i<b.length && b[i]===255) i++;
      const marker=b[i++], length=view.getUint16(i);
      if (length<2 || i+length>b.length) break;
      if ([192,193,194].includes(marker) && length>=8) return check('image/jpeg',view.getUint16(i+5),view.getUint16(i+3));
      i+=length;
    }
  }
  throw new Error('UNSUPPORTED_STICKER_FORMAT');
}
export async function inspect(bytes) {
  requireOk(bytes.length<=MAX_INPUT && bytes.length>=14,'STICKER_SIZE');
  if (ascii(bytes,0,4)==='PK\x03\x04') {
    const payload = await readWas(bytes);
    const animation = parseAnimation(payload);
    return {type:'application/whatsapp-sticker',width:animation.w,height:animation.h,contentKey:await sha256(payload)};
  }
  return {...imageHeader(bytes),contentKey:await sha256(bytes)};
}
