(() => {
  'use strict'
  const nonce = document.currentScript.nonce
  const root = document.querySelector('main')
  document.currentScript.remove()
  addEventListener('message', async function init(event) {
    if (!event.ports[0]) return
    removeEventListener('message', init)
    const port = event.ports[0]
    const send = value => port.postMessage(JSON.stringify(value))
    const doc = JSON.parse(event.data)
    const data = Object.create(null)
    const fail = () => send({event:'error'})
    try {
      const content = document.createElement('template')
      content.innerHTML = doc.html
      const inspect = fragment => { for (const el of fragment.querySelectorAll('*')) {
        if (el.tagName === 'TEMPLATE') inspect(el.content)
        if (!/^(MAIN|FORM|FIELDSET|LEGEND|DIV|SPAN|P|SMALL|B|I|STRONG|EM|SECTION|HEADER|FOOTER|ARTICLE|ASIDE|H[1-6]|LABEL|INPUT|BUTTON|TEXTAREA|SELECT|OPTION|OUTPUT|PROGRESS|METER|UL|OL|LI|DL|DD|DT|BR|HR|TIME|TABLE|CAPTION|COLGROUP|COL|THEAD|TBODY|TR|TD|TH|CANVAS|TEMPLATE|TAKU-WIDGET|TAKU-WORKSPACE)$/.test(el.tagName)) throw Error()
        for (const attr of el.attributes) if (/^(on|src|href|form|action|is$)/i.test(attr.name)) throw Error()
      }
      }
      inspect(content.content)
      root.addEventListener('submit',event=>event.preventDefault(),true)
      root.append(content.content)
      for (const el of root.querySelectorAll('input,select,textarea')) {
        if (Object.hasOwn(doc.initial,el.name)) {
          if (el.type === 'checkbox') el.checked = doc.initial[el.name]
          else el.value = doc.initial[el.name]
        }
      }
      root.addEventListener('input', e => {
        const el = e.target
        if (e.isTrusted && el.name) send({event:'input',name:el.name,value:el.type === 'checkbox' ? el.checked : el.value})
      })
      let render
      const load = path => new Promise((resolve,reject) => {
        const script = document.createElement('script')
        script.nonce = nonce
        script.type = 'module'
        script.src = path
        script.onload = resolve
        script.onerror = reject
        document.head.append(script)
      })
      if (doc.presentation) {
        Object.defineProperty(window,'present',{value: fn => {render = fn}})
        await load('/presentation.js')
        if (typeof render !== 'function') throw Error()
      }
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
        },watch: listen,stream: (name,hz,fn) => listen(name,fn)},
        time: {onDue: fn => subscribe(deadlines,fn),now: () => call('time.now'),schedule: (key,at) => call('time.schedule',{key,at}),cancel: key => call('time.cancel',{key})}
      })
      if (!doc.preview) {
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
        if (!Object.hasOwn(doc.actions,button.name)) throw Error('undeclared')
        if (doc.actions[button.name].capability === 'set-state') continue
        if (local.includes(button.name)) {
          button.ariaBusy = 'true'
          button.style.opacity = '.65'
        } else button.hidden = true
      }
      const pending = new Set(local)
      root.addEventListener('click',e => {
        const button = e.target.closest('button,input[type=button]')
        if (!e.isTrusted || !button || (!local.includes(button.name) && doc.actions[button.name]?.capability !== 'set-state')) return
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
          for (const b of buttons) if (pending.has(b.name)) { b.ariaBusy = 'false'; b.style.opacity = '' }
          send({event:'attached',names:local})
        } catch { fail() }
      }
      const numbers = new Intl.NumberFormat(undefined,{maximumFractionDigits:2})
      for (const [alias,need] of Object.entries(doc.needs)) {
        data[alias] = {status:'pending',value:null,observedAt:null,source:{id:need.source}}
      }
      function observe(name,o) {
        data[name] = o
        for (const el of root.querySelectorAll('output[name]')) {
          if (el.name !== name) continue
          let v = o.value
          for (const field of (doc.needs[name].field || '').split('/').slice(1)) v = v?.[field]
          const value = v == null || typeof v === 'object' ? '暂无数据' : typeof v === 'number' ? numbers.format(v) : String(v)
          if (el.textContent !== value) el.textContent = value
        }
        render?.(data,root)
        watchers.get(name)?.forEach(fn => fn(o))
      }
      const digits = value => (value.match(/\p{Nd}+/gu) || []).join(' ')
      const initialDigits = doc.preview ? digits(root.innerText) : ''
      render?.(data,root)
      if (doc.preview) {
        const report = reason => send({event:'review',ok:false,reason})
        const text = () => root.innerText.trim()
        if (render && digits(text()) !== initialDigits) return report('数据到达前不应显示读数')
        if (!text() && !buttons.length && !root.querySelector('input,button,textarea,select,canvas,progress,taku-widget,taku-workspace') && !doc.script) return report('卡片内容为空')
        for (const [slot,spec] of Object.entries(doc.regions || {})) {
          if (document.getElementById(slot)?.localName !== 'taku-'+spec.kind) return report('缺少原生区域')
        }
        const before = text()
        const fixture = (need,turn) => {
          if (need.source === 'usage.apps') {
            const apps = [{label:'Sample A',foregroundMs:2000},{label:'Sample B',foregroundMs:turn?500000:300000}]
            return need.args?.package ? {apps:apps.slice(1),foregroundMinutes:apps[1].foregroundMs/60000,foregroundMs:apps[1].foregroundMs} : {apps}
          }
          if (need.source === 'sensor.heading') return {degrees:turn?100:270,accuracy:3,reference:'magnetic'}
          if (need.source === 'device.battery') return {percent:turn?70:20,charging:false,celsius:22}
          return null
        }
        const elements = () => [...root.querySelectorAll('*')]
        const controls = elements().filter(el => el.matches('button,input,textarea,select'))
        if (controls.some(el => !el.name)) return report('控件缺少名稱')
        const names = Object.keys(doc.actions)
        if (names.some(name => !buttons.some(b => b.name === name))) return report('操作与按钮不匹配')
        const needs = Object.entries(doc.needs)
        const usageList = needs.some(([,n])=>n.source==='usage.apps' && !n.args?.package)
        if (usageList && !render) return report('使用记录缺少列表')
        function simulate(turn) {
          for (const [name,need] of needs) {
            const value = fixture(need,turn)
            if (value) observe(name,{value,status:'ok',observedAt:1700000000000,source:{id:need.source}})
          }
        }
        for (const [name,need] of needs) {
          if (!render && (!need.field?.startsWith('/') || ![...root.querySelectorAll('output')].some(el=>el.name===name))) return report('需要 output name 对应数据别名并在 need 中指定 field 字段路径，或提供 presentation 展示数据')
        }
        // Run the real binder with no authorized data, both before and after a read.
        const denied = () => {
          for (const [name,need] of needs) {
            observe(name,{value:null,status:'denied',observedAt:null,source:{id:need.source}})
          }
          return digits(text()) === digits(before) && (!usageList || !text().includes('Sample B'))
        }
        if (needs.length && !denied()) return report('未授权时出现了读数，请在缺少数据时显示等待读取')
        simulate(false)
        if (usageList) {
          const output = text()
          if (output.includes('Sample A') && output.indexOf('Sample B') > output.indexOf('Sample A')) return report('请将使用时长从大到小排列')
          if (!output.includes('Sample A') || !output.includes('Sample B')) return report('使用记录没有显示应用')
          if (/Sample A\s*0\s*(分钟|分|m)/u.test(output)) return report('短时间需要显示秒数')
          if (/\d+\s*(小时|分钟|秒)/.test(before)) return report('读取前不可写入虚构时间')
        }
        if (needs.length) {
          const first = text()
          simulate(true)
          if (needs.some(([,n])=> {
            const field = n.field?.slice(1)
            const a = fixture(n,false), b = fixture(n,true)
            return a && a[field] !== b[field]
          }) && text()===first && !render) return report('切换测试数据后没有可见变化，请核对字段')
          if (usageList && text()===first) return report('使用记录没有随数据变化')
          if (!denied()) return report('数据不可用后仍有读数，请清除失效的内容')
          simulate(false)
        }
        if (doc.script) {
          const original = new Map(controls.map(el=>[el,el.textContent]))
          const refs = elements()
          const snapshot = refs.map(el => [el.id,el.name,el.tagName])
          const fixtureState = structuredClone(doc.initial)
          const logic = await import('/behavior.js')
          await logic.default({...api,time:{...api.time,now:async()=>({unixMs:Date.now(),elapsedMs:performance.now(),zone:Intl.DateTimeFormat().resolvedOptions().timeZone})},state:{...api.state,
            get:async()=>({values:fixtureState,version:0}),
            set:async()=>{throw Error('state write on attach')}
          }})
          if (local.some(name => !handlers.has(name))) return report('操作未连接')
          if (controls.some(el=>el.tagName==='BUTTON' && el.textContent !== original.get(el))) return report('连接前后按钮文字不一致')
          const next = elements()
          if (refs.length !== next.length || refs.some((el,i) => el !== next[i] ||
            el.id !== snapshot[i][0] || el.name !== snapshot[i][1])) return report('连接操作时改变了原有结构')
        }
        const layout = elements().slice(0,100).map(el => {
          const r = el.getBoundingClientRect(), style = getComputedStyle(el)
          return [el.tagName,Math.round(r.x),Math.round(r.y),Math.round(r.width),Math.round(r.height),style.fontSize,style.color,style.backgroundColor]
        })
        if (document.documentElement.scrollWidth > innerWidth+2) return report('内容超出卡片宽度')
        const nativeOnly = !before && buttons.length>0 && buttons.every(b=>b.hidden) &&
          !root.querySelector('input:not([type=button]),select,textarea,canvas,progress,taku-widget,taku-workspace') &&
          !Object.keys(doc.needs).length && !doc.behavior && !doc.script && !doc.presentation
        send({event:'review',ok:true,text:before.slice(0,800),layout,nativeOnly})
        return
      }
      const displayed = new Set()
      port.onmessage = async e => {
        try {
          const m = JSON.parse(e.data)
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
              if (el.type === 'checkbox') el.checked = m.values[el.name]
              else el.value = m.values[el.name]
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
        } catch { fail() }
      }
      send({event:'ready'})
      if (doc.script) attach()
    } catch { fail() }
  })
})()
