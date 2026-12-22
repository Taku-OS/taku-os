/**
 * A countdown from `seconds`, or a stopwatch when that is 0. Kept as moments, so it is right after any pause of the page.
 * `more` and `less` are what one press adds and takes away. Before the start that sets the length, later only this run.
 */
async function timer(taku,{seconds,more,less,note:usual}) {
  const el = id => document.getElementById(id), button = name => document.querySelector('[name='+name+']')
  const two = value => String(value).padStart(2,'0')
  let values, ticking
  const whole = v => seconds && v.timer_length*1000+v.timer_more
  const passed = v => v.timer_used+(v.timer_since ? Math.max(0,Date.now()-v.timer_since) : 0)
  const over = v => seconds > 0 && passed(v) >= whole(v)
  const fresh = v => !v.timer_since && !v.timer_used
  const shortens = v => !over(v) && whole(v)-passed(v) > less*1000
  const show = () => {
    const done = over(values), runs = values.timer_since > 0 && !done
    const s = seconds ? Math.ceil(Math.max(0,whole(values)-passed(values))/1000) : Math.floor(passed(values)/1000)
    el('timer-clock').textContent = (s >= 3600 ? Math.floor(s/3600)+':' : '')+two(Math.floor(s%3600/60))+':'+two(s%60)
    const note = el('timer-note')
    if (note) note.textContent = done ? '时间到' : runs ? '进行中' : fresh(values) && values.timer_length === seconds ? usual : ''
    button('timer_pause').hidden = !runs
    button('timer_start').hidden = runs
    button('timer_start').disabled = done
    if (less) button('timer_less').disabled = !shortens(values)
    if (runs) ticking ??= setInterval(show,200)
    else { clearInterval(ticking); ticking = undefined }
  }
  const say = now => { values = now; show() }
  const change = async edit => {
    const {values:now,version} = await taku.state.get(), next = {...now,...edit(now)}
    await taku.state.set(next,version)
    if (seconds) {
      if (next.timer_since) await taku.time.schedule('timer',next.timer_since+Math.max(0,whole(next)-next.timer_used))
      else await taku.time.cancel('timer')
    }
    say(next)
  }
  const stopped = v => ({timer_used:over(v) ? whole(v) : passed(v),timer_since:0})
  const by = (v,s) => fresh(v) ? {timer_length:v.timer_length+s} : {...(over(v) ? stopped(v) : {}),timer_more:v.timer_more+s*1000}
  say((await taku.state.get()).values)
  taku.state.watch(({values}) => say(values))
  taku.time.onDue(({key}) => key === 'timer' && change(v => over(v) ? stopped(v) : {}))
  taku.actions.on('timer_start',() => change(v => v.timer_since || over(v) ? {} : {timer_since:Date.now()}))
  taku.actions.on('timer_pause',() => change(stopped))
  taku.actions.on('timer_reset',() => change(() => ({timer_used:0,timer_since:0,timer_more:0})))
  if (more) taku.actions.on('timer_more',() => change(v => by(v,more)))
  if (less) taku.actions.on('timer_less',() => change(v => shortens(v) ? by(v,-less) : {}))
}
