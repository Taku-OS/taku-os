// All that a plain page has beside the platform: a kept localStorage and `taku`. It runs before the page's own script.
// Home decides what is read, opened and stored. Nothing here has to be trusted.
(() => {
  'use strict'
  const post = Function.call.bind(MessagePort.prototype.postMessage)
  const receive = Function.call.bind(Object.getOwnPropertyDescriptor(MessagePort.prototype,'onmessage').set)
  const {parse,stringify} = JSON
  const boot = window.__boot, s = boot.store
  delete window.__boot
  document.currentScript.remove()
  // What the page does before the port is there waits for it.
  let port, waiting = []
  const send = value => port ? post(port,stringify(value)) : waiting.push(value)

  // CardService closes a page that sends more than 160 messages a second, and a message or a store over 64 KB is refused.
  const LIMIT = 60000, PAUSE = 50
  let changed = {}, saved = -PAUSE, timer = 0
  const save = () => { timer = 0; saved = performance.now(); send({event:'store',values:changed}); changed = {} }
  const wrote = (k,v) => {
    changed[k] = v
    if (!timer) performance.now()-saved >= PAUSE ? save() : timer = setTimeout(save,PAUSE)
  }
  const own = {
    getItem:k => Object.hasOwn(s,k) ? s[k] : null,
    setItem(k,v) {
      v = String(v)
      if (s[k] === v) return
      if (new TextEncoder().encode(stringify({...s,[k]:v})).length > LIMIT) throw new DOMException('localStorage is full','QuotaExceededError')
      s[k] = v
      wrote(k,v)
    },
    removeItem(k) { if (Object.hasOwn(s,k)) { delete s[k]; wrote(k,null) } }, clear() { Object.keys(s).forEach(own.removeItem) },
    key:i => Object.keys(s)[i] ?? null, get length() { return Object.keys(s).length }}
  Object.defineProperty(window,'localStorage',{value:new Proxy(own,{
    get:(t,k) => k in t ? t[k] : Object.hasOwn(s,k) ? s[k] : undefined,
    set:(t,k,v) => (own.setItem(k,v),true), deleteProperty:(t,k) => (own.removeItem(k),true),
    has:(t,k) => k in t || Object.hasOwn(s,k), ownKeys:() => Object.keys(s),
    getOwnPropertyDescriptor:(t,k) => Object.hasOwn(s,k) ? {value:s[k],writable:true,enumerable:true,configurable:true} : undefined})})

  // One request to Home for every source with its arguments, however many listeners it has. A single read is its own.
  const asked = new Map()
  const call = (fn,o) => { try { fn(structuredClone(o)) } catch (e) { reportError(e) } }
  function ask(id,args,once) {
    const name = [id,args && Object.keys(args).length ? stringify(args) : '',once ? 'once' : ''].filter(Boolean).join(' ')
    if (!asked.has(name)) {
      const known = boot.sources.includes(id)
      asked.set(name,{name,listeners:new Set(),now:{status:known ? 'pending' : 'unavailable',value:null,observedAt:null,source:{id}}})
      if (known) send({event:'watch',name,source:id,args:args ?? {},once})
    }
    return asked.get(name)
  }
  function drop(entry) {
    if (asked.get(entry.name) !== entry) return
    asked.delete(entry.name)
    send({event:'unwatch',name:entry.name})
  }
  const effect = (kind,what) => {
    if (!navigator.userActivation.isActive) throw Error('taku.'+kind+' needs a click')
    if (String(what).length > 8000) throw Error('taku.'+kind+' takes at most 8000 characters')
    send({event:'effect',kind,what:String(what)})
  }
  window.taku = Object.freeze({
    watch(id,fn,args) {
      const entry = ask(id,args,false), listener = o => call(fn,o)
      entry.listeners.add(listener)
      queueMicrotask(() => { if (entry.listeners.has(listener)) listener(entry.now) })
      return () => { if (entry.listeners.delete(listener) && !entry.listeners.size) drop(entry) }
    },
    read(id,args) {
      const entry = ask(id,args,true)
      if (entry.now.status !== 'pending') { asked.delete(entry.name); return Promise.resolve(structuredClone(entry.now)) }
      return new Promise(resolve => entry.listeners.add(o => { asked.delete(entry.name); resolve(structuredClone(o)) }))
    },
    open:what => effect('open',what), ask:what => effect('ask',what), share:what => effect('share',what)})
  addEventListener('submit',e => e.preventDefault(),true)

  let failed = false
  const fault = () => { failed = true }
  for (const kind of ['error','unhandledrejection']) addEventListener(kind,fault)
  const main = () => document.querySelector('main') ?? document.body
  /** A large card is as tall as its content. A height that moves only because the card was resized is not followed. */
  function follow() {
    let height = 0, width = 0, edited = true, frame = 0
    const measure = () => {
      const next = Math.ceil(main().getBoundingClientRect().height)
      if (next === height || !edited && innerWidth === width) return
      height = next
      width = innerWidth
      edited = false
      if (!frame) frame = requestAnimationFrame(() => { frame = 0; send({event:'size',height}) })
    }
    const now = () => { edited = true; measure() }
    new MutationObserver(now).observe(document.body,{childList:true,subtree:true,attributes:true,characterData:true})
    addEventListener('input',() => { edited = true })
    addEventListener('toggle',() => { edited = true },true)
    document.fonts.ready.then(now)
    new ResizeObserver(measure).observe(main())
  }
  /** A square card that is too full becomes a large one. */
  function fit() {
    let full = false
    const check = () => {
      if (full || !innerHeight || main().scrollHeight <= innerHeight+1 && document.documentElement.scrollWidth <= innerWidth+1) return
      full = true
      send({event:'full'})
    }
    document.fonts.ready.then(check)
    new ResizeObserver(check).observe(main())
    new MutationObserver(check).observe(document.body,{childList:true,subtree:true,characterData:true})
    addEventListener('resize',check)
  }
  // First of all listeners, so the port is not the page's to take.
  addEventListener('message',function init(event) {
    if (!event.ports[0]) return
    event.stopImmediatePropagation()
    removeEventListener('message',init,true)
    port = event.ports[0]
    receive(port,e => {
      const m = parse(e.data), entry = m.event === 'observation' && asked.get(m.name)
      if (!entry) return
      const first = !entry.shown && ['ok','stale'].includes(m.value.status)
      entry.now = {...m.value,value:m.value.value ?? null}
      for (const listener of [...entry.listeners]) listener(entry.now)
      if (first) { entry.shown = true; requestAnimationFrame(() => send({event:'frame',name:m.name})) }
    })
    waiting.forEach(send)
    waiting = null
    send({event:'ready',failed})
    document.documentElement.dataset.size === 'large' ? follow() : fit()
  },true)
})()
