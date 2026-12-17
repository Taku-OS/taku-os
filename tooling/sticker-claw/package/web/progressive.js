import {CAST} from './toys.js'
import {originalLoader} from './originals.js'

// Only the offline APK template accepts embedded originals. Sites still checks each digest.
const getOriginal = __CLAW_PREVIEW__
  ? async k=>({url:CAST[k].image})
  : originalLoader(CAST.map(toy=>toy.image))
const renderedPrizes = new Map()
let scene, sceneReady
const sceneWait = new Promise(resolve => {sceneReady = resolve})
export function setScene(world) {
  scene=world
  sceneReady()
}
function renderPrize(k) {
  if (!renderedPrizes.has(k)) {
    const cv = document.createElement('canvas')
    cv.style.cssText = 'position:fixed;top:0;left:0;width:128px;height:128px;visibility:hidden;pointer-events:none'
    document.body.appendChild(cv)
    try {
      scene.prize(k, cv, -.17)
      renderedPrizes.set(k, cv)
    } finally { cv.remove() }
  }
  return renderedPrizes.get(k)
}
function modelThumb(target,k) {
  const src = renderPrize(k), cv = document.createElement('canvas')
  cv.width = src.width
  cv.height = src.height
  cv.getContext('2d').drawImage(src,0,0)
  if (target.id) cv.id = target.id
  cv.dataset.modelThumb = k
  cv.setAttribute('aria-hidden', 'true')
  target.replaceWith(cv)
  return cv
}
function active(el) {
  const dialog = el.closest('dialog')
  return el.isConnected && (!dialog || dialog.open)
}
function later(time, run) {
  // Never let a timer overflow turn a long Retry-After into an immediate poll.
  const wait = Math.max(0, time-Date.now())
  if (wait < 2147483647) setTimeout(run,wait)
}
export function showThumb(target,k) {
  target.style.visibility = 'hidden'
  let fallback
  const replace = async () => {
    await sceneWait
    if (!fallback && active(target)) fallback = modelThumb(target,k)
  }
  target.onload = () => {
    if (fallback?.isConnected) fallback.replaceWith(target)
    target.style.visibility = ''
    if (target.id === 'brandCat') document.querySelector('link[rel="icon"]').href = target.src
  }
  target.onerror = replace
  async function update(remaining) {
    const {url,retryAt} = await getOriginal(k)
    if (!(fallback || target).isConnected) return
    if (url) {target.src=url;return}
    await replace()
    if (retryAt && remaining && target.id !== 'previewCat') later(retryAt,()=>{
      if (active(fallback || target)) update(remaining-1)
    })
  }
  update(1)
}
// Only a verified PNG can be flipped into view. Surface an explicit retry
// after a persistent error and keep the 3D controls usable during recovery.
export function prepareOriginal(k,sticker,button,prize,retry) {
  function manual() {
    retry.disabled=false
    retry.textContent='Retry'
    retry.setAttribute('aria-label','Sticker unavailable. Try again.')
    retry.hidden=false
  }
  async function update(remaining) {
    retry.hidden=true
    const {url,retryAt}=await getOriginal(k)
    if (!active(sticker)) return
    if (url) {sticker.src=url;return}
    if (!retryAt) return manual()
    retry.disabled=true
    retry.hidden=false
    retry.textContent=remaining?'Retrying…':'Unavailable'
    retry.setAttribute('aria-label',retry.textContent)
    later(retryAt,()=>{
      if (active(sticker)) remaining ? update(remaining-1) : manual()
    })
  }
  retry.onclick=()=>update(1)
  sticker.onerror = () => {
    button.hidden = true
    sticker.hidden = true
    prize.style.visibility = 'visible'
    sticker.removeAttribute('src')
    manual()
  }
  sticker.onload = () => {button.hidden = !sticker.naturalWidth}
  update(2)
}
