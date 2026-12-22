const {floor,ceil,min,max,abs,sqrt} = Math, round = (x,digits = 0) => Math.round(x*10**digits)/10**digits
const fahrenheit = c => c*1.8+32, celsius = f => (f-32)/1.8

/**
 * Results of numbers that are typed in or counted (`key` of the state) and of readings (`source`). One missing number
 * leaves them open. An input nobody gave a number for, or only one in another unit, says so (`assumed`) while it still has what it began with (`as`). `value` of a result is its formula as a function, written into this module by Calculation.formula.
 */
async function calculation(taku,{inputs,results}) {
  let values = (await taku.state.get()).values
  const read = {}
  const number = ({key,source,path,per}) => {
    const value = key ? values[key] : path.split('/').slice(1).reduce((v,k) => v?.[k],read[source])
    return value == null || String(value).trim() === '' ? NaN : Number(value)/(per ?? 1)
  }
  const say = () => {
    for (const {key,assumed,as} of inputs) if (assumed) document.getElementById(assumed).hidden = String(values[key]) !== as
    const names = Object.fromEntries(inputs.map(input => [input.id,number(input)])), ready = Object.values(names).every(Number.isFinite)
    for (const {at,value} of results) {
      const result = ready ? Number(value(names)) : NaN
      document.getElementById(at).textContent = Number.isFinite(result) ? new Intl.NumberFormat(undefined,{maximumFractionDigits:2,useGrouping:false}).format(result) : '–'
    }
  }
  say()
  taku.state.watch(now => { values = now.values; say() })
  for (const source of new Set(inputs.map(input => input.source).filter(Boolean)))
    await taku.data.watch(source,({value}) => { read[source] = value; say() })
}
