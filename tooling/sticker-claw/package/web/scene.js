import * as T from 'three'
import {RoundedBoxGeometry} from 'three/addons/geometries/RoundedBoxGeometry.js'
import {mergeGeometries} from 'three/addons/utils/BufferGeometryUtils.js'
import {RoomEnvironment} from 'three/addons/environments/RoomEnvironment.js'
import {makeToy,board,config} from './toys.js'

const pi=Math.PI, tau=2*pi
const colors={red:0xf47659, dark:0x952e21,hot:0xf73839,light:0xff8876, peach:0xffb9aa,yellow:0xffc132, cream:0xffe7b2,white:0xfffbef,teal:0x82bbac,ink:0x522b30,shell:0xfdf1e0}
const palette=new Map()
const material=c=>{
 if(c?.isMaterial)return c
 if(!palette.has(c))palette.set(c,new T.MeshStandardMaterial({color:c,roughness:.36}))
 return palette.get(c)
}
function add(parent,obj,x=0,y=0,z=0){obj.position.set(x,y,z);parent.add(obj);return obj}
const group=(p,...v)=>add(p,new T.Group(),...v)
function mesh(p,g,c,x,y,z){return add(p,new T.Mesh(g,material(c)),x,y,z)}
function box(p,c,x,y,z,w,h,d,r=.08){return mesh(p,r?new RoundedBoxGeometry(w,h,d,3,Math.min(w/2,h/2,d/2,r)):new T.BoxGeometry(w,h,d),c,x,y,z)}
const sphere=new T.SphereGeometry(1,26,16)
function ball(p,c,x,y,z,w,h=w,d=w){const m=mesh(p,sphere,c,x,y,z);m.scale.set(w,h,d);return m}
function cyl(p,c,x,y,z,w,h,b=w){return mesh(p,new T.CylinderGeometry(w,b,h,36),c,x,y,z)}
function ring(p,c,x,y,z,w,r){let m=mesh(p,new T.TorusGeometry(w,r,10,52),c,x,y,z);m.rotation.x=pi/2;return m}
function rod(p,c,r,points){return mesh(p,new T.TubeGeometry(new T.CatmullRomCurve3(points.map(q=>new T.Vector3(...q))),points.length*4,r,9),c,0,0,0)}
function star(p,x,y,z,s,c=colors.yellow){let path=new T.Shape()
 for(let i=0;i<10;i++){
  const a=pi*.5+tau*i/10,rad=i%2===0?.84:.47
  path[i?'lineTo':'moveTo'](rad*Math.cos(a),rad*Math.sin(a))
 }
 path.closePath()
 let m=mesh(p,new T.ExtrudeGeometry(path,{depth:.12,bevelSegments:4,bevelSize:.121,bevelThickness:.1}),c,x,y,z)
 m.scale.setScalar(s)
 return m
}
function decal(w,h,f){
 const can=document.createElement('canvas');can.width=w;can.height=h
 const ctx=can.getContext('2d');ctx.textAlign='center';ctx.textBaseline='middle';ctx.lineJoin='round';f(ctx,w,h)
 const tex=new T.CanvasTexture(can);tex.colorSpace=T.SRGBColorSpace;tex.anisotropy=4
 return new T.MeshBasicMaterial({map:tex,transparent:true,depthWrite:false})
}
const rect=(p,x,y,z,w,h,m)=>mesh(p,new T.PlaneGeometry(w,h),m,x,y,z)
const print=(c,text,size,color,x,y,outline=0,stroke='#fff')=>{
 c.font='1000 '+size+'px "Arial Rounded MT Bold","Arial Black",Arial,sans-serif'
 if(outline){c.lineWidth=outline;c.strokeStyle=stroke;c.strokeText(text,x,y)}
 c.fillStyle=color;c.fillText(text,x,y)
}
function marquee(c,w){
 const txt=Array.from(config.marquee)
 const metrics=txt.map(x=>{c.font='1000 206px "Arial Rounded MT Bold","Arial Black",Arial,sans-serif';return c.measureText(x).width+35})
 const ratio=Math.min(1.12,(w-49)/metrics.reduce((s,x)=>s+x,0))
 for(let pass=0;pass<3;pass++){
  let offset=(w-metrics.reduce((s,x)=>s+x,0)*ratio)/2
  for(let i=0;i<txt.length;i++){
   const d=i%8
   const x=offset+metrics[i]*ratio/2, y=153+[2,-6,1,-2,3,0,-7,1][d]
   offset+=metrics[i]*ratio
   if(txt[i]===' ')continue
   c.save();c.translate(x,y);c.rotate([-.08,.035,-.06,.04,.095,-.095,.08,.12][d]);c.scale(.98*ratio,Math.min(1.07,ratio*1.25))
   const first=i<(txt.indexOf(' ')>0 ? txt.indexOf(' ') : Math.ceil(txt.length/2))
   const col=first?'#f34c45':'#654234'
   if(!pass)print(c,txt[i],206,'#efc39a',0,13,40,'#ecbc87')
   if(pass===1)print(c,txt[i],206,'#fff',0,2,43,'#fffdf2')
   if(pass===2){print(c,txt[i],206,col,0,8,18,first?'#c52d46':'#361f16');print(c,txt[i],206,col,0,0,17,col)}
   c.restore()
  }
 }
}
function back(c,w,h){
 let grad=c.createLinearGradient(0,0,0,h);grad.addColorStop(0,'#65b9b8');grad.addColorStop(.7,'#98dbc5');grad.addColorStop(1,'#d3fff5');c.fillStyle=grad;c.fillRect(0,0,w,h)
 c.save();c.translate(w*.5,h*.8)
 for(let i=0;i<18;i++){c.rotate(tau/18);c.fillStyle='#ffffff14';c.beginPath();c.moveTo(0,0);c.lineTo(-95,-1400);c.lineTo(90,-1400);c.fill()}
 c.restore()
 for(let [x,y,s] of [[128,346,1.2],[876,277,.99],[508,568,.74]]){
  c.fillStyle='#fffde7d6'
  for(let [a,b,d] of [[-60,0,33],[0,-16,54],[53,1,34],[80,10,25]]){
    c.beginPath();c.arc(x+a*s,y+b*s,s*d,0,tau);c.fill()
  }
 }
 for(let i=0;i<8;i++)for(let j=0;j<7;j++){c.fillStyle='#fff9dc8a';c.beginPath();c.arc(66+i*132+(j%2)*56,90+j*110,6,0,tau);c.fill()}
}
function printedPad(c){
 c.strokeStyle='#895b40';c.fillStyle='#fff3c9';c.lineWidth=10
 for(let i=0;i<4;i++){c.save();c.translate(256,256);c.rotate(i*pi/2);c.beginPath();c.moveTo(0,-246);c.lineTo(44,-202);c.lineTo(-44,-202);c.closePath();c.fill();c.stroke();c.restore()}
}
function paw(c){
 c.fillStyle='#fff9db'
 for(const [x,y,r,h,a] of [[85,215,44,61,-.52],[189,130,47,67,-.18],[322,130,47,67,.18],[427,215,44,61,.52],[256,321,108,91,0],[194,355,73,64,0],[318,355,73,64,0]]){
  c.beginPath();c.ellipse(x,y,r,h,a,0,tau);c.fill()
 }
}
function flatten(p){
 p.updateWorldMatrix(true,true)
 const bins=new Map()
 p.traverse(o=>{
  if(!o.isMesh||o.material.transparent)return
  const arr=bins.get(o.material)||[]
  const g=o.geometry.index?o.geometry.toNonIndexed():o.geometry.clone()
  g.applyMatrix4(o.matrixWorld)
  arr.push({o,g});bins.set(o.material,arr)
 })
 for(let [mat,a] of bins){
  if(a.length>1){
    const g=mergeGeometries(a.map(i=>i.g))
    if(g){a.forEach(i=>i.o.removeFromParent());mesh(p,g,mat,0,0,0)}
  }
  a.forEach(i=>i.g.dispose())
 }
}
export function createScene(canvas,order) {
 const R=new T.WebGLRenderer({canvas,antialias:true,alpha:true,powerPreference:'high-performance'})
 R.setClearColor(0x000000,0)
 const scene=new T.Scene(), cam=new T.PerspectiveCamera(25,1,.1,90)
 const env=new T.PMREMGenerator(R),room=new RoomEnvironment()
 scene.environment=env.fromScene(room,.037).texture;env.dispose();room.dispose()
 scene.environmentIntensity=.53
 const lamp=new T.DirectionalLight(0xfff3dc,1.15);add(scene,lamp,-4,8,5)
 add(scene,new T.HemisphereLight(0xfffcf9,0xffc2c2,.38))
 const rim=new T.DirectionalLight(0xfff5f2,.78);add(scene,rim,4,3,-6)
 const body=group(scene)
 const {red,dark,hot,light,peach,yellow,cream,white,teal,ink,shell}=colors
 const silver=new T.MeshStandardMaterial({color:0xebedfa,metalness:.84,roughness:.28})
 const gold=new T.MeshStandardMaterial({color:0xffbd27,metalness:.34,roughness:.3})
 const glow=new T.MeshBasicMaterial({color:0xfff4b4})
 const sh=decal(256,256,(c)=>{let gr=c.createRadialGradient(128,128,1,128,128,128);gr.addColorStop(0,'#7d3022a0');gr.addColorStop(.5,'#89382364');gr.addColorStop(1,'#6e271400');c.fillStyle=gr;c.fillRect(0,0,256,256)})
 function shadow(p,x,y,z,w,d,mat=sh){const m=rect(p,x,y,z,w,d,mat);m.rotation.x=-pi/2;return m}
 shadow(body,0,-.12,0,8.7,7.6)
 const base=group(body,0,-.625,0)
 for(const x of [-2.06,2.06]){
  box(base,dark,x,.16,.1,.96,.38,2.7,.17)
  box(base,red,x,.21,.1,.98,.29,2.72,.12)
 }
 box(base,dark,0,.52,0,5.52,.54,3.47,.2)
 box(base,red,0,1.65,0,5.57,2.77,3.55,.25)
 box(base,light,0,.52,0,5.6,.11,3.55,.05)
 box(base,peach,0,.62,0,5.6,.048,3.55,.02)
 // Prize return with recessed flap, raised brass edge and screws.
 box(base,dark,0,.95,1.779,2.36,.786,.09,.2)
 box(base,cream,0,.975,1.83,2.19,.688,.14,.24)
 box(base,0x742f37,0,.98,1.91,1.98,.50,.08,.12)
 box(base,0x451f2a,0,1.095,1.96,1.84,.22,.08,.07)
 rect(base,0,.965,2.01,1.49,.34,decal(640,140,c=>print(c,'P R I Z E',97,'#ffe4bc',320,76,4,'#ffe4bc')))
 for(let side of [-1,1]){
  for(let i=-1;i<=1;i++)box(base,dark,side*(1.92+i*.19),.96,1.782,.078,.395-.06*Math.abs(i),.049,.024)
  ball(base,gold,side*2.44,.79,1.765,.067,.067,.04)
 }
 box(body,0xffc09a,0,2.23,0,5.45,.24,3.56,.12)
 box(body,cream,0,2.335,0,5.19,.138,3.34,.06)
 box(body,teal,0,4.48,-1.61,5.38,4.56,.27,.11)
 rect(body,0,4.53,-1.461,5.15,4.48,decal(1024,920,back))
 for(const [x,y,s] of [[-1.83,5.8,.31],[-1.11,5.36,.16],[1.48,5.57,.235],[2.06,4.88,.14],[-2.19,4.54,.145],[.95,6.1,.16]]){
   star(body,x,y,-1.33,s).rotation.z=x*.18
 }
 for(let dir of [-1,1]){
   for(let z of [-1.47,1.47]){
    box(body,red,dir*2.53,4.56,z,.28,4.56,.34,.09)
    box(body,peach,dir*2.51,4.54,z+.154,.173,4.48,.046,.018)
    box(body,glow,dir*2.49,4.54,z+.179,.071,4.46,.022,.01)
    box(body,gold,dir*2.53,2.54,z,.31,.32,.38,.04)
   }
   box(body,cream,dir*2.46,4.7,-1.18,.1,4.4,.1,.03)
   box(body,new T.MeshPhysicalMaterial({color:0xbff3f4,opacity:.13,transparent:true,depthWrite:false,roughness:.25}),dir*2.56,4.55,0,.024,4.28,2.84,.01)
 }
 // Short flare strips on the glass.
 const flare=new T.MeshBasicMaterial({color:0xffffff,transparent:true,opacity:.24,depthWrite:false})
 for(let j of [0,1]){let b=box(body,flare,-2.0+j*.20,5.64,1.57,j?.065:.16,1.55,.005);b.rotation.z=-.43}
 box(body,flare,2.2,3.97,1.57,.042,2.4,.006)
 box(body,dark,0,6.72,0,5.53,.215,3.53,.09)
 box(body,red,0,6.86,0,5.74,.27,3.68,.13)
 box(body,gold,0,6.96,0,5.77,.063,3.69,.03)
 box(body,red,0,7.52,-.04,5.63,1.29,3.48,.37)
 box(body,light,0,7.75,-.1,5.57,.83,3.37,.38)
 box(body,dark,0,7.52,1.64,5.29,1.21,.31,.15)
 box(body,yellow,0,7.56,1.75,5.22,1.14,.28,.14)
 box(body,white,0,7.56,1.89,5.06,.984,.18,.09)
 rect(body,0,7.53,2.01,3.84,.84,decal(1536,311,marquee))
 for(const dir of [-1,1]){
  star(body,dir*2.17,7.56,2.04,.297,gold).rotation.z=-.16*dir
  for(let y of [7.08,7.46,7.85])ball(body,glow,dir*2.67,y,1.64,.06)
  function kittyEar(col,r,z) {
    const shape=new T.Shape()
    shape.moveTo(-.55,0)
    shape.quadraticCurveTo(-.35,.46,.10,.76)
    shape.quadraticCurveTo(.33,.93,.422,.68)
    shape.quadraticCurveTo(.51,.30,.49,0)
    shape.closePath()
    const ear=mesh(body,new T.ExtrudeGeometry(shape,{depth:.2,bevelSegments:6,bevelSize:.075,bevelThickness:.078}),col,dir*1.95,8.021,z)
    ear.scale.set(r,r,1);if(dir<0){ear.rotation.y=pi;ear.position.z+=.2}
  }
  kittyEar(red,1,.41)
  kittyEar(peach,.64,.54)
 }
 // Stepped toy pit, soft candy balls.
 const tiered=order.length>6
 if(tiered){
   for(const [z,top] of [[-1.12,3.64],[-.01,3.04]]){
     box(body,0xffbf77,0,(top+2.34)/2,z,4.95,top-2.44,1.10,.09)
     box(body,cream,0,top-.05,z,4.94,.1,1.10,.04)
   }
 }else if(order.length>3){
   box(body,0xffbf77,0,2.82,-.81,4.95,.83,1.53,.12)
   box(body,cream,0,3.25,-.81,4.94,.1,1.53,.04)
 }
 let seed=817
 function random(){seed=(seed*16807)%2147483647;return seed/2147483647}
 for(let row=0;row<4;row++)for(let j=0;j<11;j++){
   const z=[-1.22,-.25,.24,1.23][row],x=-2.28+.455*j
   const size=.19+.093*random()
   ball(body,[0xff997f,0xffce5c,0xffe8d2,0x91d9ce,0xffbcbd,0xcdc3fc][Math.floor(random()*6)],x, (tiered?[3.48,2.88,2.88,2.32][row]:row<2&&order.length>3?3.16:2.39)+size*.36,z+random()*.12,size)
 }
 const slots=[]
 for(let j=0;j<order.length;j++){
   const {x,z,rear,columns}=board.slots[j]
   const k=order[j], y=board.slots[j].height??(rear?3.30:2.44)
   const obj=makeToy(k), b=new T.Box3().setFromObject(obj,true),h=b.max.y-b.min.y
   const size=tiered?(j>=order.length-2?1.41:1.36):order.length===1?2.06:order.length===2?1.85:columns<3&&order.length===4?1.61:1.46
   const sc=Math.min(size,size/(b.max.x-b.min.x),(.975*size)/h)
   obj.scale.setScalar(sc)
   const cy=y+sc*h*.5+.066
   obj.rotation.set(-.15,-x*.073,[-.06,.04,-.10,.097,-.045,.07,-.095,.07][j])
   add(scene,obj,x,cy,z); const shade=shadow(body,x,y+.012,z,1.78,1.22,sh.clone())
   slots.push({k,x,z,y:cy,sc,half:sc*h/2,obj,shade,rest:obj.rotation.clone()})
 }
 box(body,red,0,2.36,1.65,5.59,.19,.30,.085)
 box(body,cream,0,2.42,1.803,5.41,.045,.03,.01)
 // Cantilevered console.
 const pad=group(body,0,1.898,2.25);pad.rotation.x=.40
 box(pad,dark,0,-.16,.02,5.57,.6,1.85,.26)
 box(pad,red,0,-.04,0,5.7,.56,1.86,.26)
 box(pad,yellow,0,.133,0,5.62,.263,1.8,.13)
 box(pad,cream,0,.223,-.01,5.48,.185,1.66,.09)
 const xpad=1.513
 const stickG=group(scene,0,1.898,2.25);stickG.rotation.x=.4
 const joystick=group(stickG,-xpad,.394,0)
 for(const x of [-xpad,xpad]){
  cyl(pad,0xf6be76,x,.32,0,.708,.05)
  cyl(pad,0xc88059,x,.35,0,.653,.09)
  cyl(pad,white,x,.403,0,.618,.08)
  ring(pad,white,x,.436,0,.571,.049)
 }
 cyl(pad,0x773943,-xpad,.448,0,.397,.05)
 ring(pad,0xffb323,-xpad,.48,0,.386,.038)
 rect(pad,-xpad,.457,0,1.44,1.44,decal(512,512,printedPad)).rotation.x=-pi/2
 cyl(joystick,silver,0,.275,0,.122,.57)
 ball(joystick,hot,0,.65,0,.405,.374,.405)
 ball(joystick,new T.MeshBasicMaterial({color:0xffd9b8}),-.154,.835,.303,.07,.044,.054)
 const button=group(stickG,xpad,.482,0)
 cyl(button,dark,0,0,0,.525,.135)
 cyl(button,hot,0,.116,0,.531,.172)
 ring(button,hot,0,.192,0,.47,.061)
 cyl(button,hot,0,.219,0,.47,.068)
 rect(button,0,.257,0,.72,.72,decal(512,512,paw)).rotation.x=-pi/2
 box(pad,0x643d37,0,.34,-.12,1.12,.12,.591,.058)
 box(pad,0x3c272b,0,.398,-.12,1.04,.064,.51,.032)
 const screen=rect(pad,0,.443,-.12,.97,.421,decal(440,175,(c)=>print(c,'GO!',137,'#ffd56a',220,96,5,'#f7ab40')))
 screen.rotation.x=-pi/2
 for(let i=-1;i<=1;i++)ball(pad,i?teal:yellow,i*.188,.343,.413,.064,.056,.064)
 for(let side of [-1,1])for(let dir of [-1,1])ball(pad,silver,2.49*side,.317,.53*dir,.055,.04,.055)
 const claw=group(scene,0,6.00,.77)
 const cable=cyl(scene,ink,0,0,0,.048,1)
 const rails=group(scene,0,6.514,0)
 for(let i of [-1,1])box(rails,silver,0,0,i*.153,5.12,.087,.098,.032)
 const motor=box(scene,dark,0,6.47,0,.52,.3,.47,.055)
 const hub=group(claw,0,0,0)
 cyl(hub,gold,0,.154,0,.167,.283)
 ball(hub,red,0,-.043,0,.377,.29,.377)
 cyl(hub,dark,0,-.145,0,.39,.158)
 ring(hub,cream,0,-.081,0,.365,.045)
 star(hub,0,-.033,.39,.138)
 const fingers=[]
 for(let a of [-pi/2+.34,pi/2-.34,pi]){
  const around=group(claw);around.rotation.y=a
  const finger=group(around,0,-.206,.22)
  ball(finger,gold,0,0,0,.092)
  rod(finger,silver,.067,[[0,0,0],[0,-.24,.31],[0,-.61,.36],[0,-.82,.255]])
  rod(finger,hot,.075,[[0,-.786,.272],[0,-.925,.16],[0,-.972,.052]])
  ball(finger,red,0,-.972,.052,.075)
  fingers.push(finger)
 }
 const target=group(scene)
 const guideMat=new T.MeshBasicMaterial({color:0xffbf19,transparent:true,opacity:.96,depthTest:false,depthWrite:false})
 for(let dir of [-1,1]) {
   const mark=mesh(target,new T.ConeGeometry(.073,.108,4),guideMat,.76*dir,0,.12)
   mark.rotation.z=dir*pi/2;mark.renderOrder=11
 }
 const halo=mesh(target,new T.TorusGeometry(.716,.026,8,72),guideMat,0,0,0)
 halo.rotation.x=1.365;halo.renderOrder=10
 flatten(body)

 function screenPos(v){
   const a=v.clone().project(cam)
   return {x:(a.x+1)*canvas.clientWidth/2,y:(1-a.y)*canvas.clientHeight/2}
 }
 function resize(){
   const w=canvas.clientWidth,h=canvas.clientHeight
   cam.aspect=w/h
   const vertical=Math.max(10.52,6.86/cam.aspect)
   cam.position.set(0,9.9,22.5);cam.lookAt(0,3.94,.20)
   cam.fov=2*Math.atan(vertical/46.4)*180/pi;cam.updateProjectionMatrix();cam.updateMatrixWorld()
   R.setPixelRatio(Math.min(2.25,devicePixelRatio||1));R.setSize(w,h,false)
   const stick=screenPos(stickG.localToWorld(new T.Vector3(-xpad,.67,.02)))
   const go=screenPos(stickG.localToWorld(new T.Vector3(xpad,.65,0)))
   const side=Math.abs(go.x-stick.x)*.54
   for(const [id,o] of [['stick',stick],['go',go]]){
     const el=document.getElementById(id)
     Object.assign(el.style,{left:o.x+'px',top:o.y+'px',width:side+'px',height:(side*1.0)+'px'})
   }
 }
 function nearestScreen(x,y){
   let dist=Infinity,hit=-1
   for(let i=0;i<slots.length;i++){
     const p=screenPos(new T.Vector3(slots[i].x,slots[i].y,slots[i].z))
     const d=Math.hypot(p.x-x,p.y-y)
     if(d<dist){hit=i;dist=d}
   }
   const unit=screenPos(new T.Vector3(1,3,1)).x-canvas.clientWidth*.5
   return dist<unit*1.28?hit:-1
 }
 const stage=new T.Scene(), showCam=new T.PerspectiveCamera(32,1,.05,12)
 stage.environment=scene.environment;stage.environmentIntensity=.7;stage.add(lamp.clone(),rim.clone(),new T.HemisphereLight(0xfffcf9,0xffc2c2,.38))
 showCam.position.set(0,.14,2.03);showCam.lookAt(0,0,0)
 let display
 function prize(index,cv,turn){
   if(!display||display.userData.id!==index){
    if(display)stage.remove(display)
    display=makeToy(index);display.userData.id=index;stage.add(display)
   }
   display.rotation.y=turn
   const c=cv.getContext('2d')
   cv.width=Math.round(cv.clientWidth*2);cv.height=Math.round(cv.clientHeight*2)
   showCam.aspect=cv.width/cv.height;showCam.updateProjectionMatrix()
   const w=canvas.width,h=canvas.height
   let ww=Math.min(w,h*showCam.aspect),hh=ww/showCam.aspect
   R.setViewport(0,0,ww/R.getPixelRatio(),hh/R.getPixelRatio())
   R.render(stage,showCam)
   c.drawImage(canvas,0,h-hh,ww,hh,0,0,cv.width,cv.height)
   R.setViewport(0,0,canvas.clientWidth,canvas.clientHeight)
   R.render(scene,cam)
 }
 function draw(s){
   const {x,z,y,grip,press,jx,jy,aim,t}=s
   motor.position.x=x;rails.position.z=motor.position.z=z
   claw.position.set(x,y,z);claw.scale.y=1-.19*Math.max(0,Math.min(1,(y-5.1)/.9));cable.position.set(x,(6.51+y)/2,z);cable.scale.y=6.51-y
   fingers.forEach(f=>f.rotation.x=-.37+grip*.82)
   joystick.rotation.z=-jx*.56;joystick.rotation.x=jy*.54
   button.position.y=.482-.147*press
   target.visible=aim>=0
   if(aim>=0){
    const slot=slots[aim]
    target.position.set(slot.x,slot.y-slot.half*.74,slot.z+.16)
    const scale=(1+.032*Math.sin(t*4))*Math.max(1,slot.sc/1.46);target.scale.set(scale,1,scale)
   }
   R.render(scene,cam)
 }
 return {slots,resize,nearestScreen,draw,prize,screenPos}
}
