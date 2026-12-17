import {arrangement} from './lineup.js'
import {createScene} from './scene.js'
import {CAST,loadModels,config,board} from './toys.js'
const $=s=>document.querySelector(s), cv=$('#game'),dlg=$('#panel'),content=$('#content')
const sym=id=>'<svg aria-hidden="true"><use href="#'+id+'"/></svg>'
const q=new URLSearchParams(location.search), key=q.get('set')||''
const N=CAST.length
const lineup=arrangement(N,key,config.lineup)
const THUMBS=CAST.map(a=>a.image)
const storageKey='pocket-claw-'+config.id+'-'
const escapeHTML=value=>String(value).replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'})[c])
const toyLabel=k=>[CAST[k].name,CAST[k].mood].filter(Boolean).join(' · ')
const order=Array.from(lineup,x=>Number(x)-1)
const online=/^https?:$/.test(location.protocol)
const isLocal=location.hostname==='localhost'||location.hostname==='[::1]'||location.hostname.startsWith('127.')
const base=online?location.origin+location.pathname+'?set='+lineup:null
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
const rival=Number(q.get('caught'))
if(Number.isInteger(rival)&&rival>0&&rival<=N)note('好友已收集 '+rival+'/'+N+'，轮到你啦！',5400)
const url=()=>base+(total()?'&caught='+total():'')
const wa=()=>{
 const msg=(total()?'我在「'+config.title+'」抓到了 '+total()+'/'+N+' 只玩偶！':'「'+config.title+'」里的表情变成娃娃啦！')+' 来挑战一下，看谁先集齐？\n'+url()
 return (/Android|iPhone|iPad/i.test(navigator.userAgent)?'whatsapp://send?text=':'https://wa.me/?text=')+encodeURIComponent(msg)
}
const shareBtn=()=>online&&!isLocal?'<a class="cta wa" id="whatsapp" href="'+escapeHTML(wa())+'">'+sym('wa')+' 分享到 WhatsApp</a>':''
function panel(html){
 content.innerHTML=html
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
 const faces=order.slice(0,3).map(i=>'<img src="'+escapeHTML(THUMBS[i])+'" alt="">').join('')
 const copy=online?'<button class="cta alt" id="copy">'+sym('link')+(isLocal?' 复制本地链接':' 复制挑战链接')+'</button>':''
 const info=online?(isLocal?'当前是本地预览，链接仅限本机使用。':'分享同一台娃娃机和你的成绩 '+total()+'/'+N+'。<br>各自收藏，看看谁先集齐。'):'这是离线版。可以把完整 HTML 文件发给朋友，在浏览器里打开。'
 panel('<h2 id="caption">'+(online&&!isLocal?'邀请好友来抓':'分享娃娃机')+'</h2><div class="friends">'+faces+'</div><p>'+info+'</p>'+shareBtn()+copy)
 if(!online)return
 $('#copy').onclick=async()=>{
   try{await navigator.clipboard.writeText(url());$('#copy').textContent='链接已复制'}
   catch{const inp=document.createElement('input');inp.readOnly=true;inp.value=url();$('#copy').replaceWith(inp);inp.select()}
 }
}
$('#share').onclick=share
function closet(){
 if(playing||!world)return
 panel('<h2 id="caption">我的收藏 · '+total()+'/'+N+'</h2><div id="grid" style="--cols:'+Math.min(N,3)+'">'+CAST.map(({name},k)=>'<button class="piece '+(bag[k]?'':'locked')+'" data-k="'+k+'"><img alt="" src="'+escapeHTML(THUMBS[k])+'">'+escapeHTML(name)+(bag[k]?'<span class="num">'+bag[k]+'</span>':'')+'</button>').join('')+'</div><p>'+(total()===N?'全员到齐！点开表情可以转动欣赏。':'点表情瞄准，抓到后可以转着看。')+'</p><button id="invite" class="cta">'+sym('send')+' 邀请好友挑战</button>')
 for(const el of content.querySelectorAll('.piece'))el.onclick=()=>{
   const k=+el.dataset.k
   if(bag[k])prize(k,'我的收藏 · ×'+bag[k],true)
   else{dlg.close();aim(order.indexOf(k))}
 }
 $('#invite').onclick=share
}
$('#closet').onclick=closet
function prize(k,label,fromBag=false){
 panel('<span class="medal">'+label+'</span><div class="hero"><button id="flip" aria-label="切换表情和三维玩偶">原表情</button><img id="sticker" hidden alt="原表情"><canvas id="prize" aria-label="拖动旋转'+escapeHTML(CAST[k].name)+'"></canvas></div><h2 id="caption">'+escapeHTML(toyLabel(k))+'</h2><p class="compact">左右滑动看一圈　·　已收集 '+total()+'/'+N+'</p><button id="again" class="cta">'+(fromBag?'返回收藏':'再抓一只')+'</button>'+shareBtn())
 const p=$('#prize')
 const flip=$('#flip'),sticker=$('#sticker')
 sticker.src=THUMBS[k]
 flip.onclick=()=>{
   const toFlat=sticker.hidden
   sticker.hidden=!toFlat
   p.style.visibility=toFlat?'hidden':'visible'
   flip.textContent=toFlat?'看 3D':'原表情'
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
const home=6.00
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
 hint('瞄准了'+toyLabel(order[i])+'，按红键抓取')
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
 if(!playing&&goal<0){const i=near();if(i>=0)aim(i);else hint('对准一只娃娃再按红键')}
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
 hint('抓紧啦…');ding(190);ding(340,.09);go.disabled=true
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
   goal=-1;s.x=limit(s.x+dt*s.jx*3.05,N>6?-1.70:-1.56,N>6?1.70:1.56);s.z=limit(s.z+dt*s.jy*2.8,N>6?-1.12:-.82,N>6?1.08:.77)
   const k=near()
   if(s.aim!==k){s.aim=k;hint(k>=0?'瞄准了'+CAST[order[k]].name+'，按红键抓取':'松开摇杆，对准娃娃')}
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
   if(u>1.74){playing=null;s.grip=0;go.disabled=false;hint('差一点！试试轻点想抓的娃娃');ding(188)}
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
   hint('轻点娃娃或拖动摇杆，按红键抓取')
   ;[523,659,784,1046].forEach((f,i)=>ding(f,.086*i,.36))
   prize(k,fresh?(total()===N?'集齐全套啦！':'抓到新朋友啦！'):'又见面啦 · ×'+bag[k])
 }
}
async function init(){
 $('#brandCat').src=THUMBS[0]
 $('#previewCat').src=THUMBS[0]
 await loadModels(n=>{$('#loader span').textContent='娃娃入场中　'+n+' / '+N})
 $('#stage').inert=false
 world=createScene(cv,order)
 function resize(){world.resize();world.draw(s);dirty=1}
 resize()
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
 $('#loader span').textContent='加载失败，请在支持 3D 的浏览器里刷新重试'
 $('#stage').inert=false
 $('#loader').style.pointerEvents='auto'
 $('#loader').onclick=()=>location.reload()
})
cv.addEventListener('webglcontextrestored',()=>location.reload())
