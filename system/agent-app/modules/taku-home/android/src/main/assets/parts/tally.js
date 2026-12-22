/** Counts. Every button adds a fixed amount to one of them. None goes below zero. */
async function tally(taku,{counts,buttons}) {
  const say = values => {
    for (const {key,at} of counts) {
      const el = document.getElementById(at), text = String(values[key])
      el.textContent = text
      // A long count is written smaller, never cut off.
      el.style.zoom = Math.min(1,6/text.length)
    }
  }
  say((await taku.state.get()).values)
  taku.state.watch(({values}) => say(values))
  for (const [name,changes] of Object.entries(buttons)) taku.actions.on(name,async () => {
    const {values,version} = await taku.state.get()
    // A change is an amount to add, or null to start again. Ten places are more than anyone counts, and 0.1+0.2 stays 0.3.
    const next = Object.fromEntries(Object.entries(changes).map(([key,add]) => [key,add === null ? 0 : Math.max(0,+(values[key]+add).toFixed(10))]))
    await taku.state.set(next,version)
    say({...values,...next})
  })
}
