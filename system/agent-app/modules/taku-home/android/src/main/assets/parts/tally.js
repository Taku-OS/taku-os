/** Counts. Every button adds a fixed amount to one of them. None goes below zero. */
async function tally(taku,{counts,buttons}) {
  const say = values => {
    for (const {key,at,look} of counts) {
      const el = document.getElementById(at), value = values[key]
      if (look) el.data = {...look,value,digits:Math.max(look.digits,String(value).length)}
      else el.textContent = value
    }
  }
  say((await taku.state.get()).values)
  taku.state.watch(({values}) => say(values))
  for (const [name,changes] of Object.entries(buttons)) taku.actions.on(name,async () => {
    const {values,version} = await taku.state.get()
    // A change is an amount to add, or null to start again.
    const next = Object.fromEntries(Object.entries(changes).map(([key,add]) => [key,add === null ? 0 : Math.max(0,values[key]+add)]))
    await taku.state.set(next,version)
    say({...values,...next})
  })
}
