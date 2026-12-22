/** Things to tick off: `given` by the request, and up to `room` that a person adds. The boxes save themselves by name. */
async function checklist(taku,{given,room}) {
  const box = name => document.querySelector('[name='+name+']'), own = [...Array(room).keys()].map(i => 'own'+i)
  const shown = v => [...given.filter(key => !v[key+'_gone']).map(key => v[key]),...own.filter(key => v[key]).map(key => v[key+'_done'])]
  const say = v => {
    for (const key of given) box(key).closest('li').hidden = !!v[key+'_gone']
    for (const key of own) box(key).closest('li').hidden = !v[key]
    const all = shown(v), done = all.filter(Boolean).length
    document.getElementById('check-count').textContent = done+' / '+all.length
    if (!room) return
    box('check_clear').disabled = !done
    box('check_add').disabled = own.every(key => v[key])
  }
  say((await taku.state.get()).values)
  taku.state.watch(({values}) => say(values))
  if (!room) return
  const change = async edit => {
    const {values,version} = await taku.state.get(), next = edit(values)
    await taku.state.set(next,version)
    for (const [key,value] of Object.entries(next)) {
      const el = box(key)
      if (el) el[el.type === 'checkbox' ? 'checked' : 'value'] = value
    }
    say({...values,...next})
  }
  taku.actions.on('check_add',() => change(v => {
    const text = String(v.check_new).trim(), key = own.find(key => !v[key])
    return text && key ? {[key]:text,[key+'_done']:false,check_new:''} : {}
  }))
  taku.actions.on('check_clear',() => change(v => Object.fromEntries([
    ...given.filter(key => v[key]).flatMap(key => [[key,false],[key+'_gone',true]]),
    ...own.filter(key => v[key] && v[key+'_done']).flatMap(key => [[key,''],[key+'_done',false]])])))
  box('check_new').addEventListener('keydown',event => { if (event.key === 'Enter') { event.preventDefault(); taku.actions.invoke('check_add') } })
}
