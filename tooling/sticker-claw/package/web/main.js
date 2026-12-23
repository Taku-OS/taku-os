import {showThumb, prepareOriginal, setScene} from './progressive.js'
import {arrangement} from './lineup.js'
import {createScene} from './scene.js'
import {CAST,loadModels,config,board} from './toys.js'
const $=s=>document.querySelector(s), cv=$('#game'),dlg=$('#panel'),content=$('#content')
const sym=id=>'<svg aria-hidden="true"><use href="#'+id+'"/></svg>'
const N=CAST.length
// The signed export uses fixed Chinese defaults. Local user-chosen names stay intact.
if (__CLAW_PREVIEW__) {
 config.title='Claw Club'
 CAST.forEach((toy,i)=>{if(toy.name==='玩偶 '+(i+1))toy.name='Toy #'+(i+1)})
}
const lineup=arrangement(N,config.lineup)
const storageKey='pocket-claw-'+config.id+'-'
const escapeHTML=value=>String(value).replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'})[c])
const toyLabel=k=>[CAST[k].name,CAST[k].mood].filter(Boolean).join(' · ')
const order=Array.from(lineup,x=>Number(x)-1)
// The build inserts the only path that may be shared. Drop untrusted query strings and fragments.
const online=location.protocol==='https:'&&!location.port&&
  /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.taku\.site$/.test(location.hostname)&&
  /^\/works\/[a-f0-9]{64}\/$/.test(config.workPath||'')&&
  [config.workPath,config.workPath+'index.html','/'].includes(location.pathname)
const url=()=>online ? location.origin+config.workPath : null
const limit=(x,a=0,b=1)=>Math.min(b,Math.max(a,x))
const smooth=x=>limit(x)**2*(3-2*limit(x))
const mix=(a,b,t)=>a+(b-a)*t
const read=k=>{try{return localStorage.getItem(storageKey+k)}catch{}}
const write=(k,v)=>{try{localStorage.setItem(storageKey+k,v)}catch{}}
const bag=CAST.map((a,k)=>limit(Number(read(k))||0,0,999))
const total=()=>bag.filter(Boolean).length
const count=()=>$('#count').textContent=total()+'/'+N
count()
let notes,ctx,muted=read('silent')==='yes'
function soundIcon(){$('#audio').innerHTML=sym(muted?'muted':'sound');$('#audio').setAttribute('aria-pressed',!muted)}
soundIcon()
function ding(freq=540,after=0,d=.17){
 if(muted)return
 try{
   ctx??=new (window.AudioContext||window.webkitAudioContext)()
   if(ctx.state==='suspended')ctx.resume()
   const o=ctx.createOscillator(),g=ctx.createGain(),at=ctx.currentTime+after
   o.type='sine';o.frequency.value=freq
   g.gain.setValueAtTime(.0001,at);g.gain.exponentialRampToValueAtTime(.086,at+.012);g.gain.exponentialRampToValueAtTime(.0001,at+d)
   o.connect(g);g.connect(ctx.destination);o.start(at);o.stop(at+d+.01)
 }catch{}
}
$('#audio').onclick=()=>{muted=!muted;write('silent',muted?'yes':'no');soundIcon();ding()}
function hint(t){$('#hint').textContent=t}
function note(t,ms=2800){
 const el=$('#note');el.hidden=false;el.textContent=t;clearTimeout(notes)
 notes=setTimeout(()=>el.hidden=true,ms)
}
const wa=()=>{
 const msg=(total()?'I caught '+total()+'/'+N+' toys in Claw Club!':'My stickers came to life in Claw Club!')+' Can you catch them all?\n'+url()
 return (/Android|iPhone|iPad/i.test(navigator.userAgent)?'whatsapp://send?text=':'https://wa.me/?text=')+encodeURIComponent(msg)
}
const shareBtn=()=>__CLAW_PREVIEW__
 ? '<a class="cta wa" id="whatsapp" href="https://claw.invalid/share">'+sym('wa')+' Share on WhatsApp</a>'
 : online?'<a class="cta wa" id="whatsapp" href="'+escapeHTML(wa())+'">'+sym('wa')+' Share on WhatsApp</a>':''
function panel(html){
 content.innerHTML=html
 for(const el of content.querySelectorAll('img[data-toy]'))showThumb(el,Number(el.dataset.toy))
 if(!dlg.open)dlg.showModal()
 dlg.scrollTop=0
}
$('#closePanel').onclick=()=>dlg.close()
dlg.onclick=e=>{if(e.target===dlg&&document.elementFromPoint(e.clientX,e.clientY)===dlg){
 const r=dlg.getBoundingClientRect()
 if(e.clientX<r.left||e.clientX>r.right||e.clientY<r.top||e.clientY>r.bottom)dlg.close()
}}
function share(){
 if(playing||!world)return
 if(!online){note('Open Claw Club to publish and share this game.');return}
 const faces=order.slice(0,3).map(i=>'<img data-toy="'+i+'" alt="">').join('')
 const copy='<button class="cta alt" id="copy">'+sym('link')+' Copy game link</button>'
 const info='You’ve caught '+total()+'/'+N+'.<br>Challenge your friends to catch them all!'
 panel('<h2 id="caption">Invite friends</h2><div class="friends">'+faces+'</div><p>'+info+'</p>'+shareBtn()+copy)
 $('#copy').onclick=async()=>{
   try{await navigator.clipboard.writeText(url());$('#copy').textContent='Link copied'}
   catch{const inp=document.createElement('input');inp.readOnly=true;inp.value=url();$('#copy').replaceWith(inp);inp.select()}
 }
}
$('#share').onclick=async()=>{
 if(playing||!world)return
 if(!online||typeof navigator.share!=='function'){share();return}
 try{await navigator.share({title:config.title,text:'Our stickers came to life in Claw Club! Can you catch them all?',url:url()})}
 catch(e){if(e.name!=='AbortError')share()}
}
function closet(){
 if(playing||!world)return
 panel('<h2 id="caption">My collection · '+total()+'/'+N+'</h2><div id="grid" style="--cols:'+Math.min(N,3)+'">'+CAST.map(({name},k)=>'<button class="piece '+(bag[k]?'':'locked')+'" data-k="'+k+'"><img alt="" data-toy="'+k+'">'+escapeHTML(name)+(bag[k]?'<span class="num">'+bag[k]+'</span>':'')+'</button>').join('')+'</div><p>'+(total()===N?'You got them all! Tap a toy to see it in 3D.':'Tap a sticker to aim or a toy to see it in 3D.')+'</p><button id="invite" class="cta">'+sym('send')+' Invite friends</button>')
 for(const el of content.querySelectorAll('.piece'))el.onclick=()=>{
   const k=+el.dataset.k
   if(bag[k])prize(k,'My collection · ×'+bag[k],true)
   else{dlg.close();aim(order.indexOf(k))}
 }
 $('#invite').onclick=share
}
$('#closet').onclick=closet
function prize(k,label,fromBag=false){
 panel('<span class="medal">'+label+'</span><div class="hero"><button id="flip" hidden aria-label="Switch between sticker and 3D toy">Sticker</button><button id="retryOriginal" hidden aria-label="Sticker unavailable. Try again.">Retry</button><img id="sticker" hidden alt="Sticker"><canvas id="prize" aria-label="Drag to rotate '+escapeHTML(CAST[k].name)+'"></canvas></div><h2 id="caption">'+escapeHTML(toyLabel(k))+'</h2><p class="compact">Swipe to rotate · '+total()+'/'+N+' collected</p><button id="again" class="cta">'+(fromBag?'Back to collection':'Play again')+'</button>'+shareBtn())
 const p=$('#prize')
 const flip=$('#flip'),sticker=$('#sticker')
 prepareOriginal(k,sticker,flip,p,$('#retryOriginal'))
 flip.onclick=()=>{
   if(flip.hidden||!sticker.naturalWidth)return
   const toFlat=sticker.hidden
   sticker.hidden=!toFlat
   p.style.visibility=toFlat?'hidden':'visible'
   flip.textContent=toFlat?'View 3D':'Sticker'
   ding(524)
 }
 let yaw=-.17,prev=null
 function turn(){world.prize(k,p,yaw)}
 turn()
 p.onpointerdown=e=>{p.setPointerCapture(e.pointerId);prev=e.clientX}
 p.onpointermove=e=>{if(prev===null)return;yaw+=(e.clientX-prev)*.023;prev=e.clientX;turn()}
 p.onlostpointercapture=()=>prev=null
 $('#again').onclick=()=>fromBag?closet():dlg.close()
}
const home=6.00, reach=N>6?1.70:1.56
let world,playing=null,joystick=null,goal=board.home,dirty=1
const s={x:board.slots[goal].x,z:board.slots[goal].z,y:home,grip:0,jx:0,jy:0,press:0,aim:goal,t:0}
const keys=new Set(),go=$('#go'),stick=$('#stick')
function near(){
 let dist=.69,index=-1
 world.slots.forEach((v,i)=>{const d=Math.hypot(s.x-v.x,s.z-v.z);if(d<dist){dist=d;index=i}})
 return index
}
function aim(i){
 if(playing||i<0)return
 goal=i;s.aim=i;dirty=1
 hint(toyLabel(order[i])+' · Press the red button!')
 ding(466+i*38)
}
function move(e){
 const b=cv.getBoundingClientRect()
 const i=world.nearestScreen(e.clientX-b.left,e.clientY-b.top)
 if(i!==-1&&(i!==goal||e.type==='pointerdown'))aim(i)
}
cv.onpointerdown=e=>{if(!playing){cv.setPointerCapture(e.pointerId);move(e)}}
cv.onpointermove=e=>{if(cv.hasPointerCapture(e.pointerId))move(e)}
stick.onpointerdown=e=>{
 if(playing||joystick)return
 stick.setPointerCapture(e.pointerId)
 joystick={id:e.pointerId,x:e.clientX,y:e.clientY};ding(320)
}
stick.onpointermove=e=>{
 if(joystick?.id!==e.pointerId)return
 const x=(e.clientX-joystick.x)/34,y=(e.clientY-joystick.y)/34,d=Math.max(1,Math.hypot(x,y))
 s.jx=x/d;s.jy=y/d
}
function stop(){
 if(!joystick&&!keys.size)return
 joystick=null;keys.clear();s.jx=s.jy=0
 if(!playing&&goal<0){const i=near();if(i>=0)aim(i);else hint('Aim at a toy, then press the red button.')}
}
stick.onlostpointercapture=stop
window.addEventListener('blur',stop)
const arrows=['ArrowLeft','ArrowRight','ArrowUp','ArrowDown','KeyA','KeyD','KeyW','KeyS']
window.addEventListener('keydown',e=>{
 if(dlg.open||playing||!world)return
 if(arrows.includes(e.code)){e.preventDefault();keys.add(e.code)}
 if(e.code==='Space'&&!e.repeat&&e.target.tagName!=='BUTTON'){e.preventDefault();drop()}
})
window.addEventListener('keyup',e=>{if(keys.has(e.code)){if(keys.size===1)stop();else keys.delete(e.code)}})
function drop(){
 if(playing||dlg.open||!world)return
 const which=goal>=0?goal:near()
 playing={slot:world.slots[which],sx:s.x,sz:s.z,elapsed:0,sound:0}
 goal=-1;s.aim=-1;stop()
 hint('Here we go…');ding(190);ding(340,.09);go.disabled=true
}
go.onclick=drop
function animate(dt){
 if(!playing){
  if(keys.size){
   const key=(a,b)=>+(keys.has(a)||keys.has(b))
   s.jx=key('ArrowRight','KeyD')-key('ArrowLeft','KeyA')
   s.jy=key('ArrowDown','KeyS')-key('ArrowUp','KeyW')
  }
  if(Math.hypot(s.jx,s.jy)>.09){
   goal=-1;s.x=limit(s.x+dt*s.jx*3.05,-reach,reach);s.z=limit(s.z+dt*s.jy*2.8,N>6?-1.12:-.82,N>6?1.08:.77)
   const k=near()
   if(s.aim!==k){s.aim=k;hint(k>=0?CAST[order[k]].name+' · Press the red button!':'Release the joystick to aim.')}
  }else if(goal>=0){
   const v=world.slots[goal],f=1-Math.exp(-dt*15)
   s.x=mix(s.x,v.x,f);s.z=mix(s.z,v.z,f)
  }
  return
 }
 const a=playing,v=a.slot,u=a.elapsed+=dt
 const low=v?v.y+v.half+.09:3.75
 const line=smooth(u/.22),down=smooth((u-.18)/.64),up=smooth((u-1.07)/.65),travel=smooth((u-1.72)/.6),release=smooth((u-2.32)/.18),fall=limit((u-2.39)/.47)**2
 s.press=1-smooth(u/.32)
 s.x=mix(mix(a.sx,v?.x??a.sx,line),0,travel)
 s.z=mix(mix(a.sz,v?.z??a.sz,line),1.02,travel)
 s.y=mix(home,low,down-up);s.grip=smooth((u-.80)/.27)*(1-release)
 if(u>.82&&a.sound===0){ding(265);a.sound++}
 if(!v){
   if(u>1.74){playing=null;s.grip=0;go.disabled=false;hint('So close! Tap a toy to aim.');ding(188)}
   return
 }
 if(u>1.07){
   v.obj.position.set(s.x,v.y+(home-low)*up-fall*4.15,s.z)
   v.obj.rotation.z=v.rest.z+.14*Math.sin(travel*Math.PI*1.65)+.6*fall
   v.obj.scale.setScalar(v.sc*(1-.88*fall))
 }
 if(u>2.36&&a.sound===1){ding(623);a.sound++}
 if(u>=2.86){
   const k=v.k
   const fresh=bag[k]===0
   bag[k]=Math.min(999,bag[k]+1);write(k,bag[k]);count()
   v.obj.position.set(v.x,v.y,v.z);v.obj.rotation.copy(v.rest);v.obj.scale.setScalar(v.sc)
   go.disabled=false;playing=null
   goal=order.findIndex(i=>!bag[i]);if(goal<0)goal=board.home
   s.aim=goal;s.x=world.slots[goal].x;s.z=world.slots[goal].z
   hint('Tap a toy or drag to aim. Press the red button!')
   ;[523,659,784,1046].forEach((f,i)=>ding(f,.086*i,.36))
   prize(k,fresh?(total()===N?'You got them all!':'You caught a new friend!'):'Caught again · ×'+bag[k])
 }
}
async function init(){
 showThumb($('#brandCat'),0)
 showThumb($('#previewCat'),0)
 await loadModels(n=>{$('#loader span').textContent='Loading toys · '+n+' / '+N})
 $('#stage').inert=false
 world=createScene(cv,order)
 function resize(){world.resize();world.draw(s);dirty=1}
 resize()
 setScene(world)
 $('#loader').hidden=true
 new ResizeObserver(resize).observe(cv)
 let before=performance.now()
 function tick(now){
  requestAnimationFrame(tick)
  const ms=now-before
  if(dlg.open||document.hidden){before=now;return}
  const rest=goal<0||Math.hypot(world.slots[goal].x-s.x,world.slots[goal].z-s.z)<.003
  if(!playing&&rest&&!joystick&&!keys.size&&!dirty){before=now;return}
  before=now;dirty=0;s.t=now/1000
  animate(Math.min(.13,ms/1000));world.draw(s)
 }
 requestAnimationFrame(tick)
}
init().catch(e=>{
 console.error(e)
 $('#loader span').textContent='Couldn’t load the game. Tap to retry in a 3D browser.'
 $('#stage').inert=false
 $('#loader').style.pointerEvents='auto'
 $('#loader').onclick=()=>location.reload()
})
cv.addEventListener('webglcontextrestored',()=>location.reload())
