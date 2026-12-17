import * as T from 'three'
import {GLTFLoader} from 'three/addons/loaders/GLTFLoader.js'
import {layout} from './lineup.js'

const payload = document.querySelector('#machine')
export const config = JSON.parse(payload.textContent)
payload.remove()
export const CAST = config.toys
export const board = layout(CAST.length)
const ready = []

export async function loadModels(progress){
 const manager = new T.LoadingManager()
 manager.setURLModifier(u=>{
   if(!u.startsWith('blob:'))throw new Error('请使用自包含的 GLB 文件')
   return u
 })
 const loader = new GLTFLoader(manager)
 let count=0, next=0
 async function worker(){
  while(next<CAST.length){
   const i=next++, toy=CAST[i]
   let bytes
   if(toy.embedded){
    const src=atob(toy.embedded)
    delete toy.embedded
    const buf=new Uint8Array(src.length)
    for(let j=0;j<src.length;j++)buf[j]=src.charCodeAt(j)
    bytes=buf.buffer
   }else{
    const res=await fetch(toy.model)
    if(!res.ok)throw Error('加载'+toy.name+'失败')
    bytes=await res.arrayBuffer()
   }
   const {scene}=await loader.parseAsync(bytes,'')
   const orientation=new T.Group()
   orientation.add(scene)
   orientation.rotation.y=T.MathUtils.degToRad(toy.yaw)
   const bounds=new T.Box3().setFromObject(orientation,true)
   const size=bounds.getSize(new T.Vector3())
   const extent=Math.max(size.x,size.y,size.z)
   if(!Number.isFinite(extent)||extent<=0)throw new Error('空模型 '+toy.name)
   const model=new T.Group(), pivot=new T.Group()
   model.add(orientation)
   model.scale.setScalar(1/extent)
   model.position.copy(bounds.getCenter(new T.Vector3())).multiplyScalar(-1/extent)
   pivot.name=toy.name
   pivot.add(model)
   ready[i]=pivot
   progress(++count)
  }
 }
 // Limit the number of concurrently decoded GLBs on mobile browsers.
 await Promise.all([worker(),worker()])
}
export function makeToy(i){return ready[i].clone()}
