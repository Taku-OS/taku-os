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
      for (const el of content.content.querySelectorAll('*')) {
        if (!/^(MAIN|DIV|SPAN|P|SMALL|B|I|STRONG|EM|SECTION|HEADER|FOOTER|ARTICLE|ASIDE|H[1-6]|LABEL|INPUT|BUTTON|TEXTAREA|SELECT|OPTION|OUTPUT|PROGRESS|METER|UL|OL|LI|DL|DD|DT|BR|HR|TIME|TABLE|THEAD|TBODY|TR|TD|TH|CANVAS|TEMPLATE|TAKU-WIDGET|TAKU-WORKSPACE)$/.test(el.tagName)) throw Error()
        for (const attr of el.attributes) if (/^(on|src|href|form|action|is$)/i.test(attr.name)) throw Error()
      }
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
      port.onmessage = e => {
        try {
          const m = JSON.parse(e.data)
          if (m.event !== 'observation') return
          const o = m.value
          data[m.name] = o
          for (const el of root.querySelectorAll('output[name]')) {
            if (el.name !== m.name) continue
            let v = o.value
            for (const field of (doc.needs[m.name].field || '').split('/').slice(1)) v = v?.[field]
            el.textContent = v == null || typeof v === 'object' ? '暂无数据' : String(v)
          }
          render?.(data,root)
          requestAnimationFrame(() => send({event:'frame',name:m.name}))
        } catch { fail() }
      }
      send({event:'ready'})
    } catch { fail() }
  })
})()
