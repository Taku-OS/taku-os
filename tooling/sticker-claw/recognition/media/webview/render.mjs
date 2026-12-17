import {imageHeader, readWas, parseAnimation} from './decode.mjs';
const SIDE=512, SAMPLE=96;
function canvas(size) {
  const c=document.createElement('canvas');
  c.width=c.height=size;
  return c;
}
function candidates(count, samples) {
  const n=Math.min(samples,count);
  if(n===1) return [0];
  return Array.from({length:n},(_,i)=>Math.round((count-1)*i/(n-1)));
}
// Favor large, centered, non-clipped silhouettes. Temporal stability is a small
// tiebreaker: these metrics deliberately do not claim to identify expressions.
function score(pixels) {
  let weight=0,xsum=0,ysum=0,edge=0,detail=0;
  for (let y=0;y<SAMPLE;y++) for(let x=0;x<SAMPLE;x++) {
    const at=4*(y*SAMPLE+x);
    const a=pixels[at+3]/255;
    if (a<0.05) continue;
    xsum+=x*a; ysum+=y*a; weight+=a;
    if (Math.min(x,y,SAMPLE-1-x,SAMPLE-1-y)<2) edge+=a;
    if (x && y) for(const step of [4,SAMPLE*4]) {
      const delta=Math.abs(pixels[at]-pixels[at-step])+Math.abs(pixels[at+1]-pixels[at-step+1])+Math.abs(pixels[at+2]-pixels[at-step+2]);
      detail+=Math.min(1,delta/180)*a;
    }
  }
  if (weight<12) return -1;
  const center=Math.hypot(xsum/weight-47.5,ysum/weight-47.5)/SAMPLE;
  return Math.sqrt(weight)/SAMPLE - .30*center - .65*edge/(SAMPLE*8) + Math.min(.15,detail/weight*.32);
}
function distance(a,b) {
  if(!b) return 0;
  let sum=0;
  for(let i=0;i<a.length;i++)sum+=Math.abs(a[i]-b[i]);
  return sum/(255*a.length);
}

async function raster(bytes, ctx) {
  const {width,height,type}=imageHeader(bytes);
  const ratio=SIDE/Math.max(width,height);
  function draw(source) {
    const w=width*ratio,h=height*ratio;
    ctx.clearRect(0,0,SIDE,SIDE);
    ctx.drawImage(source,(SIDE-w)/2,(SIDE-h)/2,w,h);
  }
  if(!globalThis.ImageDecoder || !(await ImageDecoder.isTypeSupported(type))) {
    // Never turn an animation into its first frame silently.
    const riff=new DataView(bytes.buffer,bytes.byteOffset,bytes.byteLength);
    const animated=type==='image/gif' || (type==='image/webp' && riff.getUint32(12)===0x56503858 && (bytes[20]&2)) ||
      (type==='image/png' && new TextDecoder('latin1').decode(bytes).includes('acTL'));
    if(animated)throw new Error('ANIMATED_IMAGE_DECODER_REQUIRED');
    const image=await createImageBitmap(new Blob([bytes], {type}));
    return {frames:1,paint:()=>draw(image),close:()=>image.close()};
  }
  const decoder=new ImageDecoder({data:bytes,type,preferAnimation:true});
  try {
    await decoder.tracks.ready;
    const frames=decoder.tracks.selectedTrack.frameCount;
    if(!frames || frames>500 || frames*width*height>150_000_000) throw new Error('IMAGE_FRAME_LIMIT');
    return {frames,paint:async i=>{
      const {image}=await decoder.decode({frameIndex:i,completeFramesOnly:true});
      try {draw(image);} finally {image.close();}
    },close:()=>decoder.close()};
  } catch(e) {decoder.close();throw e;}
}

async function vector(bytes, ctx) {
  const anim=parseAnimation(await readWas(bytes));
  // lottie-web canvas treats "subtract" as "add". A single subtraction
  // is an inverted mask. Even-odd clipping removes its interior regardless
  // of path winding or a reflected layer transform. This context is local.
  let inverted=false, compound=false;
  for(const group of [anim,...(anim.assets||[])])for(const layer of group.layers||[]) {
    const masks=(layer.masksProperties||[]).filter(m=>m.mode!=='n');
    if(masks.length>1)compound=true;
    for(const mask of masks) {
      if(mask.mode==='s') {
        if(masks.length>1)throw new Error('LOTTIE_COMPOUND_MASK');
        mask.mode='a';
        mask.inv=!mask.inv;
      }
      if(mask.inv)inverted=true;
    }
  }
  if(inverted) {
    if(compound)throw new Error('LOTTIE_COMPOUND_MASK');
    const clip=ctx.clip.bind(ctx);
    ctx.clip=(...args)=>args.length?clip(...args):clip('evenodd');
  }
  const frames=Math.ceil(anim.op-anim.ip);
  const player=globalThis.lottie.loadAnimation({
    renderer:'canvas',loop:false,autoplay:false,animationData:anim,
    rendererSettings:{context:ctx,dpr:1,clearCanvas:true,preserveAspectRatio:'xMidYMid meet',progressiveLoad:false}
  });
  player.setSubframe(false);
  try {
    if(!player.isLoaded)await new Promise((ok,fail)=>{
      const timer=setTimeout(()=>fail(new Error('LOTTIE_TIMEOUT')),3500);
      player.addEventListener('DOMLoaded',()=>{clearTimeout(timer);ok();});
      player.addEventListener('data_failed',()=>{clearTimeout(timer);fail(new Error('LOTTIE_LOAD_FAILED'));});
    });
    return {frames,paint:i=>player.goToAndStop(i,true),close:()=>player.destroy()};
  } catch(e){ player.destroy();throw e; }
}

export async function renderSticker(bytes,samples=21) {
  if(!Number.isInteger(samples)||samples<3||samples>41)throw new Error('INVALID_SAMPLE_COUNT');
  const full=canvas(SIDE), ctx=full.getContext('2d',{willReadFrequently:true});
  const thumb=canvas(SAMPLE).getContext('2d',{willReadFrequently:true});
  const player=await (bytes[0]===80 && bytes[1]===75 ? vector(bytes,ctx) : raster(bytes,ctx));
  try {
    const evaluated=[];
    for (const frame of candidates(player.frames,samples)) {
      await player.paint(frame);
      thumb.clearRect(0,0,SAMPLE,SAMPLE);
      thumb.drawImage(full,0,0,SAMPLE,SAMPLE);
      const pixels=thumb.getImageData(0,0,SAMPLE,SAMPLE).data;
      evaluated.push({frame,quality:score(pixels),pixels});
    }
    let best;
    for (let i=0;i<evaluated.length;i++) {
      const v=evaluated[i];
      if (v.quality<0) continue;
      const movement=(distance(v.pixels,evaluated[i-1]?.pixels)+distance(v.pixels,evaluated[i+1]?.pixels))/2;
      const rank=v.quality-.2*movement;
      if(!best || rank>best.rank)best={frame:v.frame,rank};
    }
    if(!best)throw new Error('NO_VISIBLE_FRAME');
    await player.paint(best.frame);
    return {frame:best.frame,frameCount:player.frames,sampled:evaluated.length,
      png:full.toDataURL('image/png').split(',')[1]};
  } finally { player.close(); }
}
