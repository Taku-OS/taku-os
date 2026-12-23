(() => {
  'use strict'
  // Save the transport before evaluating either authored module. Never look up
  // port methods, setters or the JSON codec on a model-modifiable prototype.
  const post = Function.call.bind(MessagePort.prototype.postMessage)
  const receive = Function.call.bind(Object.getOwnPropertyDescriptor(MessagePort.prototype,'onmessage').set)
  const {parse,stringify} = JSON
  const root = document.querySelector('main')
  document.currentScript.remove()
  const cut = (value,size=1200) => { const s = typeof value === 'string' ? value : stringify(value) ?? ''; return s.length > size ? s.slice(0,size)+'…' : s }
  /** A broken requirement: what it is, the part of the document that breaks it and the form the gate accepts. */
  const broken = (fault,message,expected,fragment,overflow=false) => Object.assign(Error(message),{fault,expected,fragment:cut(fragment ?? ''),overflow})
  const PRESS = 'button,[role=button],[role=link]'
  /** <taku-component type="ID">: one component of the library, drawn from its data property. A data attribute holds the first value as JSON. Null data shows no reading. */
  async function defineComponent() {
    const {entries,blank,mount} = await import('/components.js')
    const sheet = new CSSStyleSheet()
    const own = [...document.styleSheets].find(s => s.href?.endsWith('/components.css'))
    sheet.replaceSync([...own.cssRules].map(rule => rule.cssText).join('\n')+'\nimg:not([src]),img[src=""]{display:none!important}')
    const has = (o,key) => o != null && Object.hasOwn(o,key)
    /** The value as the component's type wants it, over the library's blank default. A missing or wrong field is an error. */
    function fill(spec,value,base,at) {
      const wrong = want => { throw Error((at || '数据')+' '+want) }
      if (spec.image) {
        // The catalog's own name for the drawn symbol keeps it.
        if (value == null || value === spec.image || value.image === spec.image) return base
        const url = typeof value === 'string' ? value : value.light
        // No picture, rather than the design's own. What would have held it takes no room.
        if (url === '') return typeof base === 'string' ? '' : {light:'',dark:''}
        if (!/^data:image\//i.test(url)) wrong('应省略，或为 data:image 图片')
        return typeof base === 'string' ? url : {light:url,dark:url}
      }
      if (spec.fields) {
        if (value != null && typeof value !== 'object') wrong('应为对象')
        const result = {...base}
        for (const [key,field] of Object.entries(spec.fields)) {
          if (!has(value,key) && field.optional) continue
          result[key] = fill(field,value?.[key],base?.[key],at ? at+'.'+key : key)
        }
        return result
      }
      if (value == null) wrong('缺失')
      if (spec.list) return Array.isArray(value) ? value.map((item,i) => fill(spec.list,item,undefined,at+'['+i+']')) : wrong('应为数组')
      if (spec.enum) return spec.enum.includes(value) ? value : wrong('只能是 '+spec.enum.join('、'))
      if (spec.type === 'number') return typeof value === 'number' && Number.isFinite(value) ? value : wrong('应为数字')
      if (spec.type === 'boolean') return typeof value === 'boolean' ? value : wrong('应为 true 或 false')
      return ['string','number'].includes(typeof value) ? String(value) : wrong('应为文字')
    }
    const leaves = value => value == null ? [] : typeof value === 'object' ? Object.values(value).flatMap(leaves) : [String(value)]
    customElements.define('taku-component',class extends HTMLElement {
      #value; #view; #box; #fault
      connectedCallback() {
        if (this.#box) return
        const entry = entries.find(e => e.id === this.getAttribute('type'))
        if (!entry) { this.#fault = '没有这个组件'; return }
        this.style.setProperty('--component-width',entry.width+'px')
        this.style.setProperty('--component-height',entry.height+'px')
        this.fit()
        const shadow = this.attachShadow({mode:'open'})
        shadow.adoptedStyleSheets = [sheet]
        this.#box = document.createElement('div')
        this.#box.dataset.theme = document.documentElement.dataset.theme
        shadow.append(this.#box)
        if (this.hasAttribute('data')) try { this.data = parse(this.getAttribute('data')) } catch (error) { this.#fault = error.message }
      }
      /** As wide as the card, it goes to the card's edges. */
      fit() { this.toggleAttribute('full',entries.find(e => e.id === this.getAttribute('type')).width > innerWidth-24) }
      get data() { return this.#value }
      set data(value) {
        if (!this.#box) throw Error(this.#fault)
        const entry = entries.find(e => e.id === this.getAttribute('type'))
        const next = value == null ? null : fill(entry,value,blank(entry.id),'')
        this.#value = value == null ? null : structuredClone(value)
        if (next === null) {
          this.#view?.unmount()
          this.#view = null
          this.#box.textContent = '暂无数据'
          // It keeps the design's room, so a reading that arrives or goes away does not move the card.
          this.#box.style.cssText = `display:grid;place-items:center;width:${entry.width}px;height:${entry.height}px;max-width:100%;color:var(--labels-tertiary)`
        } else if (this.#view) this.#view.update(next)
        else {
          this.#box.textContent = ''
          this.#box.style.cssText = ''
          this.#view = mount(this.#box,entry.id,next,this.#box.dataset.theme)
        }
        // Read aloud, and seen by the page's observers, which do not look inside a shadow root.
        this.role = 'group'
        this.ariaLabel = this.text
      }
      get expected() {
        const entry = entries.find(e => e.id === this.getAttribute('type'))
        return entry ? 'data is one object with these fields: '+stringify(entry.fields) : 'type is one of: '+entries.map(e => e.id).join(', ')
      }
      get text() { return this.#value === null ? '暂无数据' : leaves(this.#value).join(' ') }
      /** Why this element cannot be admitted and what would be, from its box and its catalog entry alone. */
      problem(local) {
        if (this.#value === undefined) return [this.#fault ?? '没有设置 data',this.expected]
        const press = this.#box.querySelector(PRESS), name = this.getAttribute('name')
        if (press && !local.includes(name)) return ['它的按钮需要 name 指向一个 script 操作','This design draws its own button. The element says which action that button runs: name="'+(local[0] ?? 'ACTION')+'"'+(local.length ? ', one of '+local.join(', ') : ', with ACTION declared in actions as capability script')+'. A text in data is only what is written on it.']
        if (!press && name && this.#view) return ['它没有按钮，不能有 name','This design has no button. Leave out the name attribute, and put an action on a <button> of your own.']
        const written = value => typeof value === 'string' ? [value] : value && typeof value === 'object' ? Object.values(value).flatMap(written) : []
        const edge = this.getBoundingClientRect(), range = document.createRange()
        const walker = document.createTreeWalker(this.#box,NodeFilter.SHOW_TEXT)
        while (walker.nextNode()) {
          range.selectNodeContents(walker.currentNode)
          const r = range.getBoundingClientRect()
          if (!r.width || r.left >= edge.left-1 && r.right <= edge.right+1) continue
          // A reel of digits is the design's own drawing. Nobody can shorten it, only ask for less of it.
          if (!written(this.#value).some(text => text && (text.includes(walker.currentNode.data) || walker.currentNode.data.includes(text))))
            return ['画出来的内容比这个设计宽','The design has no room for what the numbers in data ask it to draw, such as this many digits or items. Use a smaller number there, or do without this design. Data was '+stringify(this.#value)]
          return ['文字太长，放不下：'+walker.currentNode.data.slice(0,30),'Texts about as long as their form. '+this.expected]
        }
      }
    })
  }
  /** Elements and attributes a document of an author's never has here. The gate refuses them, a draft is painted without them. */
  const foreign = el => /^(script|iframe|frame|object|embed|base|link|meta|style|audio|video)$/i.test(el.localName)
  function barred(el,attr) {
    if (/^(on|srcdoc|formaction|action|is$)/i.test(attr.name)) return ['不能使用属性 '+attr.name,'No inline on* handlers and no srcdoc, formaction, action or is attributes. A button names its action with name.']
    if (attr.localName === 'src' && !(el.localName === 'img' && /^data:image\//i.test(attr.value))) return ['src 只能是 data:image 图片','src is allowed only on img and only as a data:image/ URL.']
    if (attr.localName === 'href' && !attr.value.startsWith('#')) return ['href 只能指向卡片内部','href may only be #fragment. To open a page declare an open-url action.']
  }
  /** The browser's own parser reads what an author writes, in a document that shows, loads and runs nothing. */
  function unopened() {
    const source = document.implementation.createHTMLDocument('')
    source.write('<!doctype html><body>')
    return source
  }
  const sheets = (source,main) => [...source.querySelectorAll('style')].filter(el => !main?.contains(el)).map(el => el.textContent)
  /** The parts of a whole reply. The data stays text, and [whole] says that both parts are there and closed. */
  function read(text) {
    const source = unopened()
    source.write(text)
    source.close()
    const main = source.querySelector('main'), rest = source.querySelector('script[type="application/json"]')
    const offered = [...main?.querySelectorAll('button,input,select,textarea,taku-component[name]') ?? []].filter(el => el.type !== 'hidden' && !el.hidden)
    return {
      whole:!!main && !!rest && !main.contains(rest),
      html:main?.innerHTML.trim() ?? '',css:sheets(source,main).join('\n'),size:main?.dataset.size ?? '',rest:rest?.textContent ?? '',
      controls:offered.map(el => el.localName === 'taku-component' ? 'button' : el.localName),
      names:[...new Set([...main?.querySelectorAll('[name]') ?? []].map(el => el.getAttribute('name')))]
    }
  }
  /** The parts of a plain page. The parser reads the reply, and what a card may never have is taken out. */
  function clean(text) {
    const fence = text.match(/```(?:html)?\s*\n([\s\S]*?)```/); if (fence) text = fence[1]
    const at = text.search(/<(!doctype|html|head|title|main|style|body)\b/i); if (at > 0) text = text.slice(at)
    const d = document.implementation.createHTMLDocument(''); d.open(); d.write(text); d.close()
    const title = d.querySelector('title')?.textContent.trim() ?? '', removed = []
    const css = [...d.querySelectorAll('style')].map(e => (e.remove(),e.textContent)).join('\n')
    const scripts = [...d.querySelectorAll('script')].filter(e => { if (e.src) removed.push('script src'); return !e.src && !/json/.test(e.type) })
    const module = scripts.some(e => e.type === 'module'), script = scripts.map(e => e.textContent).join('\n;\n')
    d.querySelectorAll('script,iframe,frame,object,embed,base,link,meta,title,audio,video').forEach(e => { if (!/^(script|title|meta)$/i.test(e.localName)) removed.push(e.localName); e.remove() })
    for (const e of d.querySelectorAll('*')) for (const a of [...e.attributes])
      if (/^(on|srcdoc|formaction|action$)/i.test(a.name) || a.localName === 'src' && !/^data:image\//i.test(a.value) || a.localName === 'href' && !a.value.startsWith('#')) { removed.push(e.localName+' '+a.name); e.removeAttribute(a.name) }
    const main = d.querySelector('main') ?? d.body
    if (main === d.body && !d.querySelector('main')) { const m = d.createElement('main'); m.append(...d.body.childNodes); d.body.append(m) }
    const m = d.querySelector('main'); [...d.body.children].filter(e => e !== m && !e.contains(m)).forEach(e => m.append(e))
    return {title,size:m.dataset.size ?? 'large',html:m.outerHTML,css,script,module,removed,unmet:[...m.querySelectorAll('[data-unmet]')].map(e => e.textContent.trim()),
      empty:!m.textContent.trim() && !m.querySelector('input,button,svg,canvas'),closed:(text.match(/<script/gi)??[]).length <= (text.match(/<\/script/gi)??[]).length}
  }
  /**
   * Paints what an author is writing as it arrives: the page gets a cleaned copy of the author's <main>, without the
   * places of readings filled in. The data after it is never copied.
   */
  function draft(port) {
    const send = value => post(port,stringify(value))
    let source, page = root, styles = [], round = 0, height = 0, size, drawn = false
    root.inert = true
    defineComponent().catch(() => {})
    // The place of a draft is known only once its size is, after it was painted.
    addEventListener('resize',() => page.querySelectorAll('taku-component').forEach(el => el.fit?.()))
    const observer = new ResizeObserver(() => {
      const now = Math.ceil(page.getBoundingClientRect().height)
      if (now !== height && drawn) send({event:'size',height:height = now})
    })
    receive(port,e => {
      const m = parse(e.data)
      if (m.event !== 'draft') return
      if (m.round !== round) {
        round = m.round
        source = unopened()
      }
      source.write(m.text)
      const main = source.querySelector('main')
      if (!main) return
      if (main.dataset.size && main.dataset.size !== size) send({event:'chosen',size:size = main.dataset.size})
      // The one before stays until there is something of this one to see.
      if (!main.textContent.trim() && !main.querySelector('input,button,svg,taku-component')) return
      document.documentElement.dataset.draft = m.parts ? 'parts' : ''
      const copy = main.cloneNode(true)
      for (const el of copy.querySelectorAll('*')) {
        if (foreign(el) || el.localName === 'template') el.remove()
        else for (const attr of [...el.attributes]) if (barred(el,attr)) el.removeAttributeNode(attr)
        // Nothing has been read yet, so whatever stands here is the author's.
        // Prepared parts start with what a card starts with, never with a reading.
        if (el.localName === 'taku-component') { if (!m.parts) el.removeAttribute('data') }
        else if (el.matches('output[data-field]')) el.textContent = ''
      }
      for (const attr of [...copy.attributes]) copy.removeAttributeNode(attr)
      copy.inert = true
      styles.forEach(el => el.remove())
      styles = sheets(source,main).map(css => {
        const style = document.createElement('style')
        style.textContent = css
        return style
      })
      document.head.append(...styles)
      observer.disconnect()
      page.replaceWith(document.adoptNode(copy))
      page = copy
      observer.observe(page)
      if (!drawn) { drawn = true; send({event:'drawn'}) }
    })
    send({event:'ready'})
  }
  addEventListener('message', async function init(event) {
    if (!event.ports[0]) return
    removeEventListener('message', init)
    const port = event.ports[0]
    const send = value => post(port,stringify(value))
    const doc = parse(event.data)
    if (doc.draft) return draft(port)
    if (doc.read) return send({event:'review',ok:true,...read(doc.read)})
    if (doc.page) return send({event:'review',ok:true,...clean(doc.page)})
    const data = Object.create(null)
    let stage = '布局'
    const NULLS = 'Before data arrives and when access is denied an observation is {"status":"pending" or "denied","value":null,"observedAt":null}. The module must not throw then: it sets each reading to 暂无数据 and returns.'
    const FORM = {
      '展示模块':'presentation is one ES module without imports: export default function (observations,root) {...}. Use "" when bound outputs are enough.',
      '等待数据时的展示模块（value 为 null）':NULLS,
      '展示模块的数据绑定':NULLS,
      '行为模块':'script is one ES module without imports: export default async function attach(taku) {...}. It must not throw while attaching.'
    }
    // What a component shows is the data it was given, so that is its text here. Its drawing is its own.
    const components = () => [...root.querySelectorAll('taku-component')]
    const shown = () => [root.innerText,...components().map(el => el.text)].join('\n').trim()
    // A preview holds only fixtures, so the author may hear what went wrong.
    const FAULTS = {'布局':'layout','控件':'controls','组件':'component','展示模块':'presentation','等待数据时的展示模块（value 为 null）':'presentation-empty','展示模块的数据绑定':'binding','行为模块':'script'}
    const fail = error => send(doc.preview ? {event:'review',ok:false,fault:error?.fault ?? FAULTS[stage],reason:stage+'加载失败'+(error?.message ? '：'+String(error.message).slice(0,180) : ''),
      expected:error?.expected ?? FORM[stage],fragment:error?.fragment ?? ({'展示模块':cut(doc.presentation),'行为模块':cut(doc.script)}[stage] ?? '')} : {event:'error'})
    try {
      const content = document.createElement('template')
      content.innerHTML = doc.html
      const inspect = fragment => { for (const el of fragment.querySelectorAll('*')) {
        if (el.tagName === 'TEMPLATE') inspect(el.content)
        if (foreign(el)) throw broken('element','不能使用 <'+el.localName+'>','html must not contain script, iframe, frame, object, embed, base, link, meta, style, audio or video. Put styles in css.',el.outerHTML)
        for (const attr of el.attributes) {
          const wrong = barred(el,attr)
          if (wrong) throw broken('attribute',...wrong,el.outerHTML)
        }
      }
      }
      inspect(content.content)
      if (content.content.querySelector('taku-component')) {
        stage = '组件'
        await defineComponent()
        stage = '布局'
      }
      root.addEventListener('submit',event=>event.preventDefault(),true)
      root.append(content.content)
      const say = (el,value) => {
        if (el.type === 'checkbox') el.checked = value
        else if (el.type === 'radio') el.checked = el.value === String(value)
        // A list or an object is for the behavior to draw.
        else if (el.localName !== 'output') el.value = value
        else if (value === null || typeof value !== 'object') el.value = value ?? ''
      }
      const saved = doc.state ?? doc.initial
      for (const el of root.querySelectorAll('input,select,textarea,output')) {
        if (el.type === 'button' || !Object.hasOwn(saved,el.name)) continue
        // What the author wrote in an output is how the start value reads. It holds until the value is another one.
        if (el.localName === 'output' && el.textContent.trim() && stringify(saved[el.name]) === stringify(doc.initial[el.name])) continue
        say(el,saved[el.name])
      }
      root.addEventListener('input', e => {
        const el = e.target
        if (e.isTrusted && el.name) send({event:'input',name:el.name,value:el.type === 'checkbox' ? el.checked : el.value})
      })
      let render
      if (doc.presentation) {
        stage = '展示模块'
        // Support the registration convention of stored v1 documents only.
        if (!doc.presentation.includes('export default')) {
          Object.defineProperty(window,'present',{value:fn => { render = fn }})
        }
        const module = await import('/presentation.js')
        render = module.default ?? render
        if (typeof render !== 'function') throw Error('需要 export default 函数')
      }
      stage = '控件'
      let sequence = 0
      const requests = new Map()
      function call(method,params = {}) {
        const id = String(++sequence)
        return new Promise((resolve,reject) => {
          requests.set(id,{resolve,reject})
          send({id,method,params})
        })
      }
      const changes = new Set(), deadlines = new Set()
      const subscribe = (listeners,fn) => {
        listeners.add(fn)
        return () => listeners.delete(fn)
      }
      const handlers = new Map()
      const watchers = new Map()
      const listen = async (name,fn) => {
        if (!Object.hasOwn(doc.needs,name)) throw Error('undeclared')
        if (!watchers.has(name)) watchers.set(name,new Set())
        watchers.get(name).add(fn)
        if (data[name]) fn(data[name])
        return () => watchers.get(name).delete(fn)
      }
      const api = Object.freeze({
        actions: {
          on(name,fn) {
            if (doc.actions[name]?.capability !== 'script' || typeof fn !== 'function' || handlers.has(name)) throw Error('undeclared')
            handlers.set(name,fn)
          },
          invoke: (name,values) => call('actions.invoke',{name,values})
        },
        state: {watch: fn => subscribe(changes,fn),get: () => call('state.get'),set: (values,version) => call('state.set',{values,version})},
        data: {read: async name => {
          if (!Object.hasOwn(doc.needs,name)) throw Error('undeclared')
          return data[name] ?? {status:'unavailable',value:null,observedAt:null,source:{id:doc.needs[name].source}}
        },watch: listen},
        time: {onDue: fn => subscribe(deadlines,fn),schedule: (key,at) => call('time.schedule',{key,at}),cancel: key => call('time.cancel',{key})}
      })
      if (!doc.preview && !doc.localAction && doc.size === 'large') {
        // The card is as tall as its content. A height that moves only because we resized the card (viewport units) is
        // not followed; one that moves with the document or the width is.
        let height = 0, width = 0, edited = true, frame = 0
        const measure = () => {
          const next = Math.ceil(root.getBoundingClientRect().height)
          if (next === height || !edited && innerWidth === width) return
          height = next
          width = innerWidth
          edited = false
          if (!frame) frame = requestAnimationFrame(() => { frame = 0; send({event:'size',height}) })
        }
        new MutationObserver(() => { edited = true; measure() }).observe(root,{childList:true,subtree:true,attributes:true,characterData:true})
        root.addEventListener('input',() => { edited = true })
        root.addEventListener('toggle',() => { edited = true },true)
        document.fonts.ready.then(() => { edited = true; measure() })
        new ResizeObserver(measure).observe(root)
      }
      if (!doc.preview && !doc.localAction) {
        const slots = Object.entries(doc.regions || {})
        const report = () => {
          const occupied = []
          for (const [slot,spec] of slots) {
            const el = document.getElementById(slot)
            const hidden = () => send({event:'region',slot,visible:false})
            if (!el || el.localName !== 'taku-'+spec.kind) { hidden(); continue }
            const r = el.getBoundingClientRect()
            const overlaps = occupied.some(other => r.left < other.right && r.right > other.left && r.top < other.bottom && r.bottom > other.top)
            const top = document.elementFromPoint(r.left+r.width/2,r.top+r.height/2)
            if (overlaps || top !== el || !el.checkVisibility({opacityProperty:true,visibilityProperty:true}) ||
                getComputedStyle(el).transform !== 'none' || r.top < 0 || r.left < 0 ||
                r.right > innerWidth+1 || r.bottom > innerHeight+1) { hidden(); continue }
            occupied.push(r)
            send({event:'region',slot,visible:true,x:r.x,y:r.y,width:r.width,height:r.height,scale:devicePixelRatio,viewport:innerWidth})
          }
        }
        if (slots.length) {
          let frame = 0
          const schedule = () => { if (!frame) frame = requestAnimationFrame(()=>{frame=0;report()}) }
          const observer = new ResizeObserver(schedule)
          for (const kind of ['widget','workspace']) customElements.define('taku-'+kind, class extends HTMLElement {
            connectedCallback() { observer.observe(this); schedule() }
            disconnectedCallback() { observer.unobserve(this); schedule() }
          })
          observer.observe(root)
          addEventListener('resize',schedule)
          addEventListener('scroll',schedule,true)
          new MutationObserver(schedule).observe(root,{childList:true,subtree:true,attributes:true})
          schedule()
        }
      }
      const buttons = [...root.querySelectorAll('button,input[type=button]')]
      const local = Object.keys(doc.actions).filter(name => doc.actions[name].capability === 'script')
      for (const button of buttons) {
        if (!Object.hasOwn(doc.actions,button.name)) throw broken('undeclared-button','按钮 '+(button.name || '没有 name')+' 没有声明操作','Every button name is a key of actions. Declared actions: '+stringify(Object.keys(doc.actions))+'. Add {"capability":"script","label":"...","args":{}} for it or remove the button.',button.outerHTML)
        if (local.includes(button.name)) {
          button.ariaBusy = 'true'
          button.style.opacity = 'var(--taku-opacity-disabled)'
        } else button.hidden = true
      }
      const pending = new Set(local)
      // A component has at most one press of its own; the element's name says which action it is.
      const pressed = e => e.target.localName === 'taku-component' && e.composedPath().some(n => n.matches?.(PRESS)) &&
        e.target.hasAttribute('name') ? {name:e.target.getAttribute('name')} : null
      root.addEventListener('click',e => {
        const button = e.target.closest('button,input[type=button]') ?? pressed(e)
        if (!e.isTrusted || !button || !local.includes(button.name)) return
        send({event:'press',name:button.name})
      })
      let attaching = false
      async function attach() {
        if (attaching) return
        attaching = true
        try {
          const controls = [...root.querySelectorAll('button,input,textarea,select')]
          const labels = controls.map(b => [b.id,b.name,b.textContent,b.value])
          const first = root.firstElementChild
          const {default:connect} = await import('/behavior.js')
          Object.defineProperty(window,'taku',{value:api})
          await connect(api)
          if (first !== root.firstElementChild || local.some(name => !handlers.has(name)) ||
              controls.some((b,i) => b !== root.querySelectorAll('button,input,textarea,select')[i] ||
                b.id !== labels[i][0] || b.name !== labels[i][1] || b.textContent !== labels[i][2])) throw Error('mismatch')
          // Each comes alive on its own, the primary action, which is the last of the footer, first.
          const waiting = buttons.filter(b => pending.has(b.name))
          const primary = waiting.findLast(b => b.parentElement?.localName === 'footer') ?? waiting[0]
          ;[primary,...waiting.filter(b => b !== primary)].forEach((b,i) => b && setTimeout(() => { b.ariaBusy = 'false'; b.style.opacity = '' },i*70))
          send({event:'attached',names:local})
        } catch (error) { fail(error) }
      }
      const numbers = new Intl.NumberFormat(undefined,{maximumFractionDigits:2})
      for (const [alias,need] of Object.entries(doc.needs)) {
        data[alias] = {status:'pending',value:null,observedAt:null,source:{id:need.source}}
      }
      // One subscription may drive several RFC 6901 pointers. Old documents
      // stored the pointer on the need.
      const aliases = Object.keys(doc.needs)
      const binding = el => el.getAttribute('name') ?? (aliases.length === 1 ? aliases[0] : null)
      const bindings = name => [...root.querySelectorAll('output[name],output[data-field]')].filter(el => binding(el) === name)
      function pointed(el,value) {
        const path = el.dataset.field ?? doc.needs[binding(el)].field ?? ''
        if (!/^(\/([^~/]|~[01])*)*$/.test(path)) throw broken('data-field','data-field 不是有效的 JSON Pointer','data-field starts with / and names one property of the observation value, for example /percent.',el.outerHTML)
        for (const token of path.split('/').slice(1)) {
          const key = token.replaceAll('~1','/').replaceAll('~0','~')
          if (value == null || typeof value !== 'object' || !Object.hasOwn(value,key)) return
          value = value[key]
        }
        return value
      }
      function observe(name,o) {
        data[name] = o
        for (const el of bindings(name)) {
          const v = pointed(el,o.value)
          const value = v == null || typeof v === 'object' ? '暂无数据' : typeof v === 'number' ? numbers.format(v) : String(v)
          if (el.textContent !== value) el.textContent = value
        }
        render?.(data,root)
        watchers.get(name)?.forEach(fn => fn(o))
      }
      stage = '等待数据时的展示模块（value 为 null）'
      render?.(data,root)
      async function runIsolated(action) {
        stage = '行为模块'
        const fixtureState = structuredClone(doc.initial)
        const logic = await import('/behavior.js')
        // A suspended local action gets only an isolated state snapshot. Native
        // checks the revision and event ID before committing the result.
        let executing = false
        let version = action?.version ?? 0
        const snapshotState = () => ({values:structuredClone(fixtureState),version})
        const waiting = new Map()
        const isolated = doc.preview ? {
          time:{...api.time,schedule:async(key,at)=>{ waiting.set(key,at); return {key,at} },cancel:async key=>{ waiting.delete(key); return {key,at:null} }},
          actions:{...api.actions,invoke:async()=>({status:'queued'})}
        } : {}
        // Frozen like the real one, so a module that writes to it fails here and not on the card.
        await logic.default(Object.freeze({...api,...isolated,state:{...api.state,
          get:async()=>snapshotState(),
          set:async(values,base)=>{
            if (!executing || base !== version) throw Error('state conflict')
            Object.assign(fixtureState,structuredClone(values))
            version++
            return snapshotState()
          }
        }}))
        if (action) {
          executing = true
          await handlers.get(action.event.name)(action.event)
          send({event:'actionResult',ok:true,values:fixtureState})
        }
        return async () => {
          executing = true
          // Every press reaches its handler and none throws. What a press is worth is not this check's to judge.
          // The second round meets the state the first one left, with the buttons that are enabled in it.
          const off = name => { const all = buttons.filter(b => b.name === name); return all.length && all.every(b => b.matches(':disabled')) }
          // In the third, what a press has scheduled comes due before anything can cancel it.
          for (const round of [1,2,3]) for (const name of local) {
            if (round > 1 && off(name)) continue
            await handlers.get(name)({name,values:snapshotState().values,at:Date.now()})
            for (const fn of changes) await fn(snapshotState())
            if (round === 3) for (const [key,at] of [...waiting]) {
              waiting.delete(key)
              for (const fn of deadlines) await fn({event:'due',key,at})
              for (const fn of changes) await fn(snapshotState())
            }
          }
        }
      }
      if (doc.localAction) return await runIsolated(doc.localAction)
      if (doc.look) {
        // Only how the card looks is asked, for comparing two files: with readings, before any press, motion held at its start.
        for (const name of Object.keys(doc.needs)) await observe(name,{status:'ok',value:doc.samples[name][0],observedAt:1700000000000,source:{id:doc.needs[name].source}})
        if (doc.script) await runIsolated()
        await document.fonts.ready
        for (const motion of document.getAnimations()) { motion.pause(); motion.currentTime = 0 }
        return send({event:'review',ok:true})
      }
      if (doc.preview) {
        // overflow: the same document could pass at a larger size.
        // [fault] is what a refusal is about, for comparing two of them. The rest is for reading.
        const report = (fault,reason,expected='',fragment='',overflow=false) => send({event:'review',ok:false,fault,reason,expected,fragment:cut(fragment),overflow})
        const reuse = Array.isArray(doc.reuseTargets)
        const discard = () => send({event:'review',ok:true,reused:false})
        // CardService cancels dialogs, refuses windows, mutes sound and holds no permission. On a card these calls do
        // nothing and say nothing, so one that is made here ends the check. The host takes the first verdict.
        for (const [owner,names] of [[window,['alert','confirm','prompt','print','open']],[window.Navigator?.prototype,['vibrate','share']],
          [window.Clipboard?.prototype,['write','writeText']],[window.HTMLMediaElement?.prototype,['play']],
          [window.AudioScheduledSourceNode?.prototype,['start']],[window.SpeechSynthesis?.prototype,['speak']]]) {
          for (const name of names) if (owner && name in owner) Object.defineProperty(owner,name,{value:() => {
            if (reuse) discard()
            else report('effect','卡片做不到的效果：'+name,'A card has no effect outside its page: no dialog, window, vibration, sound or clipboard. Show the result on the card, use a declared action or source for anything else, and name what the request still lacks in unmet. Do not call '+name+'.',doc.script || doc.presentation)
          }})
        }
        const tile = ['medium','small'].includes(doc.size)
        const wide = () => document.documentElement.scrollWidth > innerWidth+2
        root.getBoundingClientRect()
        await document.fonts.ready
        const text = shown
        if (!text() && !buttons.length && !root.querySelector('input,button,textarea,select,canvas,progress,taku-widget,taku-workspace,taku-component') && !doc.script) return report('empty','卡片内容为空','html shows text, a control or an output with the text 等待读取 before any data arrives.',doc.html)
        for (const [slot,spec] of Object.entries(doc.regions || {})) {
          if (document.getElementById(slot)?.localName !== 'taku-'+spec.kind) return report('region','缺少原生区域','Each key of regions is the id of a taku-widget or taku-workspace element. Use "regions":{} when the request supplies no native ID.',doc.regions)
        }
        const targets = [...root.querySelectorAll('[id],[name]')].map(el => stringify([
          el.tagName, el.type, el.id, el.getAttribute('name'),
          el.options ? [...el.options].map(option => option.value).sort() : null
        ])).sort()
        const before = text()
        const elements = () => [...root.querySelectorAll('*')]
        const controls = elements().filter(el => el.matches('button,input,textarea,select'))
        const nameless = controls.filter(el => !el.name)
        if (nameless.length) return report('nameless-control','控件缺少名稱','Every button, input, textarea and select has a name.',nameless.map(el => el.outerHTML).join('\n'))
        // A name is one saved value, so two inputs with one name would always say the same.
        const inputs = controls.filter(el => el.matches('input:not([type=radio],[type=button]),textarea,select'))
        const twins = inputs.filter(el => inputs.some(other => other !== el && other.name === el.name))
        if (twins.length) return report('control-name','控件名称重复：'+[...new Set(twins.map(el => el.name))].join('、'),'Every input, textarea and select has a name of its own, because the name is the key of its saved value. Only radio buttons of one choice share a name.',twins.map(el => el.outerHTML).join('\n'))
        // Handlers and Agents read the state, so a value only the page knows counts for nothing until it is touched.
        const untold = controls.filter(el => !['button','submit','reset'].includes(el.type) && !Object.hasOwn(doc.initial,el.name) &&
          (['checkbox','radio'].includes(el.type) ? el.checked : el.value !== ''))
        if (untold.length) return report('control-state','控件显示的值不在状态里：'+[...new Set(untold.map(el => el.name))].join('、'),'A control that shows a value from the start has the same value under its name in initial: '+stringify(Object.fromEntries(untold.map(el => [el.name,el.type === 'checkbox' ? true : el.value])))+'.',untold.map(el => el.outerHTML).join('\n'))
        const names = Object.keys(doc.actions)
        const has = name => buttons.some(b => b.name === name) || components().some(el => el.getAttribute('name') === name)
        const idle = names.filter(name => !has(name))
        if (idle.length) return report('idle-action','操作与按钮不匹配：'+idle.join('、'),'Every key of actions is the name of a <button type="button"> in html. Button names in html: '+stringify(buttons.map(b => b.name))+'. Add the missing button or remove the action. Inputs are bound by their own name and take no action.',Object.fromEntries(idle.map(name => [name,doc.actions[name]])))
        // Without a source directory on the card, data attributes belong to its local JS.
        const needs = Object.entries(doc.needs)
        if (needs.length) for (const output of root.querySelectorAll('output[data-field]')) {
          if (!binding(output) || !Object.hasOwn(doc.needs,binding(output))) return report('binding-name','数据绑定缺少已声明的来源名称：'+output.name,'Each output with data-field names its observation: <output name="ALIAS" data-field="/PROPERTY">. Declared aliases: '+stringify(aliases)+'. A value computed on the card uses an output with an id and no data-field.',output.outerHTML)
        }
        // Vary one input at a time. A working binding must not mask a stale sibling.
        const sample = (name,status,value=null) => observe(name,{
          status,value,observedAt:value ? 1700000000000 : null,source:{id:doc.needs[name].source}
        })
        const html = list => list.map(el => el.outerHTML).join('\n')
        const drawn = outputs => html(outputs)+(doc.presentation ? '\n'+doc.presentation : '')
        const tested = name => name+' is tested with '+doc.samples[name].map(value => cut(value,400)).join(' and ')+'.'
        const pointers = (value,at='') => value !== null && typeof value === 'object'
          ? Object.entries(value).slice(0,Array.isArray(value) ? 1 : undefined).flatMap(([key,item]) => pointers(item,at+'/'+key.replaceAll('~','~0').replaceAll('/','~1')))
          : [at]
        async function checkBindings() {
          for (const [name] of needs) await sample(name,'pending')
          stage = '展示模块的数据绑定'
          for (const [name] of needs) await sample(name,'ok',doc.samples[name][0])
          for (const [name] of needs) {
            const [a,b] = doc.samples[name]
            const outputs = bindings(name)
            const first = text()
            const readings = outputs.map(el => el.innerText)
            if (outputs.some(el => !el.checkVisibility({opacityProperty:true,visibilityProperty:true}) ||
              [a,b].every(value => pointed(el,value) == null || typeof pointed(el,value) === 'object')))
              throw broken('binding',name+' 没有可见的标量读数','Each output bound to '+name+' is visible and its data-field is one of: '+pointers(a).join(', ')+'. Lists and objects are drawn by presentation into elements that are not bound outputs.',html(outputs))
            await sample(name,'ok',b)
            if (outputs.length ? outputs.some((el,i) => pointed(el,a) !== pointed(el,b) && readings[i] === el.innerText) : text() === first) throw broken('binding',name+' 的测试数据改变后没有可见变化','The visible text follows the observation. '+tested(name),drawn(outputs))
            const second = outputs.map(el => el.innerText)
            await sample(name,'denied')
            const denied = outputs.map(el => el.innerText)
            if (denied.some((value,i) => value === readings[i] || value === second[i])) throw broken('binding',name+' 没有清除读数',NULLS+' '+tested(name),drawn(outputs))
            if (doc.size && wide()) throw broken('binding',name+' 没有读数时内容超出卡片宽度','All content fits a width of '+innerWidth+'px, also while a reading says 暂无数据.',(doc.css ?? '')+'\n'+doc.html,tile)
            const cleared = text()
            await sample(name,'ok',a)
            if (cleared === text()) throw broken('binding',name+' 在拒绝授权后仍显示读数',NULLS+' '+tested(name),drawn(outputs))
            await sample(name,'denied')
            if (text() !== cleared || outputs.some((el,i) => el.innerText !== denied[i])) throw broken('binding',name+' 在拒绝授权后没有清除旧值',NULLS+' The text is the same every time value is null. '+tested(name),drawn(outputs))
            await sample(name,'ok',a)
          }
        }
        try { await checkBindings() }
        catch (error) { return report(FAULTS[stage],stage+'：'+String(error.message).slice(0,180),error.expected ?? FORM[stage]+' '+needs.map(([name]) => tested(name)).join(' '),error.fragment ?? doc.presentation,error.overflow) }
        if (reuse && stringify(targets) !== stringify(doc.reuseTargets)) return discard()
        const probeStart = performance.now()
        let exercise
        if (doc.script) {
          const original = new Map(controls.map(el=>[el,el.textContent]))
          const refs = elements()
          const snapshot = refs.map(el => [el.id,el.name,el.tagName])
          try { exercise = await runIsolated() }
          catch (error) { if (reuse) return discard(); throw error }
          const unheard = local.filter(name => !handlers.has(name))
          if (unheard.length) return report('unheard-action','操作未连接：'+unheard.join('、'),'The script registers every action with capability script: taku.actions.on(NAME, async ({values,at}) => {...}).',doc.script)
          if (controls.some(el=>el.tagName==='BUTTON' && el.textContent !== original.get(el))) return report('relabelled-button','连接前后按钮文字不一致','Attaching never relabels a button.',doc.script)
          const next = elements()
          if (refs.length !== next.length || refs.some((el,i) => el !== next[i] ||
            el.id !== snapshot[i][0] || el.name !== snapshot[i][1])) return report('changed-structure','连接操作时改变了原有结构','Attaching never adds, removes, moves or renames elements. Handlers may change them later.',doc.script)
        }
        for (const el of components()) {
          const problem = el.problem(local)
          if (problem) return report('component','组件：'+problem[0]+'（'+el.getAttribute('type')+'）',problem[1],el.outerHTML)
        }
        if (wide()) return report('width','内容超出卡片宽度','All content fits a width of '+innerWidth+'px without horizontal scrolling.',(doc.css ?? '')+'\n'+doc.html,tile)
        const height = Math.ceil(root.getBoundingClientRect().height)
        if (tile && height > innerHeight+2) return report('height','内容超出 '+doc.size+' 卡片高度','A '+doc.size+' card holds '+innerWidth+' by '+innerHeight+'px. Use "size":"large" for more.',(doc.css ?? '')+'\n'+doc.html,true)
        const nativeOnly = !before && buttons.length>0 && buttons.every(b=>b.hidden) &&
          !root.querySelector('input:not([type=button]),select,textarea,canvas,progress,taku-widget,taku-workspace,taku-component') &&
          !Object.keys(doc.needs).length && !doc.script && !doc.presentation
        if (exercise) {
          if (reuse && !local.length) return discard()
          stage = '连接后的操作检查'
          try {
            await Promise.race([
              (async () => { await exercise(); await checkBindings() })(),
              new Promise((_,reject) => setTimeout(() => reject(Error('检查超时')),1000))
            ])
          } catch (error) {
            if (reuse) return discard()
            return report('press','连接后检查失败：'+String(error.message).slice(0,160),error.expected ?? 'No handler throws when its button is pressed, the first time or again with the state it left, and readings still clear when value is null.',error.fragment ?? doc.script)
          }
        }
        const behaviorMs = exercise ? performance.now()-probeStart : 0
        send({event:'review',ok:true,behaviorMs,text:before.slice(0,800),height,nativeOnly,targets,reused:reuse})
        return
      }
      const displayed = new Set()
      receive(port,async e => {
        try {
          const m = parse(e.data)
          if (m.id && requests.has(m.id)) {
            const callback = requests.get(m.id)
            requests.delete(m.id)
            if (m.ok) callback.resolve(m.result)
            else callback.reject(Error(m.code))
            return
          }
          if (m.event === 'refreshRegions') { dispatchEvent(new Event('resize')); return }
          if (m.event === 'attach') return attach()
          if (m.event === 'action') {
            try {
              await handlers.get(m.name)(m)
              send({event:'complete',eventId:m.eventId,ok:true})
            } catch { send({event:'complete',eventId:m.eventId,ok:false}) }
            return
          }
          if (m.event === 'due') { deadlines.forEach(fn=>fn(m)); return }
          if (m.event === 'state') {
            for (const el of root.querySelectorAll('input,textarea,select,output')) {
              if (el.type === 'button' || !Object.hasOwn(m.values,el.name)) continue
              if (el === document.activeElement && m.input) continue
              say(el,m.values[el.name])
            }
            changes.forEach(fn=>fn(m))
            return
          }

          if (m.event !== 'observation') return
          observe(m.name,m.value)
          if (!displayed.has(m.name) && ['ok','stale'].includes(m.value.status)) {
            displayed.add(m.name)
            requestAnimationFrame(() => send({event:'frame',name:m.name}))
          }
        } catch (error) { fail(error) }
      })
      send({event:'ready'})
      if (doc.script) attach()
    } catch (error) { fail(error) }
  })
})()
