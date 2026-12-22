/** Values of the phone, written the way their source says they are (`display` in sources/list). */
function readings(observations,items) {
  const at = (value,path) => path.split('/').slice(1).reduce((v,key) => v?.[key],value)
  const number = value => new Intl.NumberFormat(undefined,{maximumFractionDigits:Math.abs(value) < 100 ? 1 : 0,useGrouping:false}).format(value)
  const two = value => String(value).padStart(2,'0')
  const clock = value => { const d = new Date(value); return two(d.getHours())+':'+two(d.getMinutes()) }
  /** [text, unit] of one value. */
  const written = (value,all,{unit = '',per = 1,words,as,of,unitAt}) => {
    if (words) return [words[value] ?? String(value),'']
    if (as === 'clock') return [clock(value),'']
    if (as === 'moment') { const d = new Date(value); return [(d.getMonth()+1)+'月'+d.getDate()+'日 '+clock(value),''] }
    if (as === 'duration') { const m = Math.floor(value/60000), h = Math.floor(m/60); return [h ? h+' 小时 '+m%60+' 分' : m ? m+' 分钟' : Math.round(value/1000)+' 秒',''] }
    if (as === 'direction') return [number(value),unit+' '+['北','东北','东','东南','南','西南','西','西北'][Math.round(value/45)%8]]
    if (typeof value !== 'number') return [String(value),unit]
    return [number(value/per),of ? '/ '+at(all,of) : unitAt ? at(all,unitAt) : unit]
  }
  for (const {source,id,look,display} of items) {
    const el = document.getElementById(id), {status,value:all} = observations[source], value = at(all,display.path)
    const waiting = status === 'pending', none = value == null
    const [text,unit] = none ? [waiting ? '–' : '暂无数据',''] : written(value,all,display)
    if (look) el.data = none && !waiting ? null : {...look,value:text,unit:unit || look.unit}
    else {
      el.querySelector('b').textContent = text
      el.querySelector('small').textContent = unit
    }
  }
}
