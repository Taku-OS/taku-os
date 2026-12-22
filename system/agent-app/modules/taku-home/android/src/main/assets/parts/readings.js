/** Values of the phone, written the way their source says they are (`display` in sources/list). */
function readings(observations,items) {
  const at = (value,path) => path.split('/').slice(1).reduce((v,key) => v?.[key],value)
  const number = value => new Intl.NumberFormat(undefined,{maximumFractionDigits:Math.abs(value) < 100 ? 1 : 0,useGrouping:false}).format(value)
  const two = value => String(value).padStart(2,'0')
  const clock = value => { const d = new Date(value); return two(d.getHours())+':'+two(d.getMinutes()) }
  /** [text, unit] of one value. */
  const written = (value,all,{unit = '',per = 1,codes,as,of,unitAt}) => {
    if (codes) return [codes.find(code => code.const === value)?.title ?? String(value),'']
    if (as === 'clock') return [clock(value),'']
    if (as === 'moment') { const d = new Date(value); return [(d.getMonth()+1)+'月'+d.getDate()+'日 '+clock(value),''] }
    if (as === 'duration') { const m = Math.floor(value/60000), h = Math.floor(m/60); return [h ? h+' 小时 '+m%60+' 分' : m ? m+' 分钟' : Math.round(value/1000)+' 秒',''] }
    if (as === 'direction') return [number(value),unit+' '+['北','东北','东','东南','南','西南','西','西北'][Math.round(value/45)%8]]
    if (typeof value !== 'number') return [String(value),unit]
    return [number(value/per),of ? '/ '+at(all,of) : unitAt ? at(all,unitAt) : unit]
  }
  const line = (value,{name,detail,join}) => [written(at(value,name.path),value,name).join(' ').trim(),detail.map(part => {
    const own = at(value,part.path)
    return own == null ? '' : written(own,value,part).join(' ').trim()
  }).filter(Boolean).join(join)]
  for (const {source,id,look,display,rows,order,most,about,said} of items) {
    const el = document.getElementById(id), {status,value:all} = observations[source], waiting = status === 'pending'
    // What the values are really about, such as the place a source found for the name that was said.
    if (about) { el.textContent = at(all,about) ?? said; continue }
    if (rows) {
      const list = at(all,rows.path), by = {newest:rows.order,oldest:rows.order,largest:rows.size,smallest:rows.size}[order]
      const sorted = [...(list ?? [])], sign = order === 'newest' || order === 'largest' ? -1 : 1
      if (by) sorted.sort((a,b) => sign*(at(a,by)-at(b,by)))
      const shown = sorted.slice(0,most), top = rows.size ? Math.max(...shown.map(row => at(row,rows.size))) : 0
      el.replaceChildren(...(shown.length ? shown : [null]).map(row => {
        const item = document.createElement('li')
        if (!row) { item.textContent = waiting ? '–' : list ? '没有内容' : '暂无数据'; return item }
        const [name,detail] = line(row,rows).map((text,i) => Object.assign(document.createElement(i ? 'small' : 'span'),{textContent:text}))
        item.append(name.textContent ? name : Object.assign(name,{textContent:'未命名'}),detail)
        if (top > 0) {
          const bar = Object.assign(document.createElement('i'),{className:'part-bar'}), part = document.createElement('i')
          part.style.inlineSize = 100*at(row,rows.size)/top+'%'
          bar.append(part)
          item.append(bar)
        }
        return item
      }))
      continue
    }
    const value = at(all,display.path)
    const [text,unit] = value == null ? [waiting ? '–' : '暂无数据',''] : written(value,all,display)
    el.querySelector('b').textContent = text
    el.querySelector('small').textContent = unit
    const share = value == null ? 0 : Math.max(0,Math.min(100,value/(display.per ?? 1)))
    if (look === 'ring') Object.assign(el.querySelector('circle:last-child').style,{strokeDasharray:share+' 100',visibility:share ? '' : 'hidden'})
    if (look !== 'value') el.querySelector('.part-bar > i').style.inlineSize = share+'%'
  }
}
