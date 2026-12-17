import {inspect,MAX_INPUT,sha256} from './decode.mjs';
import {renderSticker} from './render.mjs';

function decodeBase64(data) {
  if(typeof data!=='string' || data.length>4*Math.ceil(MAX_INPUT/3))throw new Error('INPUT_SIZE');
  return Uint8Array.from(atob(data),x=>x.charCodeAt(0));
}

// The host grants file access separately. This library only accepts byte strings.
// It has no JS-to-native callbacks or network capability.
let running=false, queued=false, answer=null;
globalThis.TakuSticker=Object.freeze({
  version:1,
  // Native evaluateJavascript obtains a boolean immediately. Poll take() for
  // null or exactly one JSON object. Never return untrusted exception text.
  start(data,samples=21) {
    if(queued || running || answer!==null)return false;
    queued=true;
    globalThis.TakuSticker.renderBase64(data,samples).then(
      result=>{answer={ok:true,...result};},
      e=>{const code=String(e?.message || '');
        answer={ok:false,error:/^(?:WAS_|LOTTIE_|STICKER_|UNSUPPORTED_|IMAGE_|INPUT_|NO_VISIBLE_|INVALID_SAMPLE_|ANIMATED_)[A-Z_]{1,52}$/.test(code)?code:'DECODE_FAILED'};}
    ).finally(()=>{queued=false;});
    return true;
  },
  take() {
    if(queued || answer===null)return null;
    const result=answer;
    answer=null;
    return result;
  },
  async inspectBase64(data) {
    const bytes=decodeBase64(data);
    return {...await inspect(bytes),sourceSha256:await sha256(bytes)};
  },
  async renderBase64(data, samples=21) {
    if(running)throw new Error('BUSY');
    running=true;
    try {
      const bytes=decodeBase64(data);
      const info=await inspect(bytes);
      const {png,...timing}=await renderSticker(bytes,samples);
      return {...info,...timing,sourceSha256:await sha256(bytes),sha256:await sha256(decodeBase64(png)),
        mime:'image/png',outputWidth:512,outputHeight:512,pngBase64:png};
    } finally {running=false;}
  }
});
