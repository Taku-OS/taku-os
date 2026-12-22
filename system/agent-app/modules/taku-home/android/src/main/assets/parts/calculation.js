/** Plain arithmetic over named numbers. It is parsed, so nothing in it can run as code. */
function arithmetic(text,names) {
  const functions = {floor:Math.floor,ceil:Math.ceil,round:(x,d = 0) => Math.round(x*10**d)/10**d,min:Math.min,max:Math.max,abs:Math.abs,sqrt:Math.sqrt}
  const tokens = text.replace(/×/g,'*').replace(/÷/g,'/').replace(/−/g,'-').match(/\d+\.?\d*|[A-Za-z_]\w*|<=|>=|==|!=|\S/g) ?? []
  let i = 0
  const eat = token => tokens[i] === token && !!++i
  const need = token => { if (!eat(token)) throw Error('算式缺少 '+token) }
  const choice = () => {
    const test = compared()
    if (!eat('?')) return test
    const yes = choice(); need(':'); const no = choice()
    return test ? yes : no
  }
  const compared = () => {
    const a = sum(), sign = tokens[i], tests = {'<':(a,b) => a < b,'>':(a,b) => a > b,'<=':(a,b) => a <= b,'>=':(a,b) => a >= b,'==':(a,b) => a === b,'!=':(a,b) => a !== b}
    if (!Object.hasOwn(tests,sign ?? '')) return a
    i++
    return +tests[sign](a,sum())
  }
  const sum = () => { let a = product(); for (;;) if (eat('+')) a += product(); else if (eat('-')) a -= product(); else return a }
  const product = () => { let a = signed(); for (;;) if (eat('*')) a *= signed(); else if (eat('/')) a /= signed(); else if (eat('%')) { const b = signed(); a -= b*Math.floor(a/b) } else return a }
  const signed = () => eat('-') ? -signed() : value()
  const value = () => {
    const token = tokens[i++] ?? ''
    if (token === '(') { const a = choice(); need(')'); return a }
    if (/^\d/.test(token)) return +token
    if (Object.hasOwn(functions,token)) { need('('); const all = [choice()]; while (eat(',')) all.push(choice()); need(')'); return functions[token](...all) }
    if (!Object.hasOwn(names,token)) throw Error('算式无法读取 '+token)
    return names[token]
  }
  const result = choice()
  if (i < tokens.length) throw Error('算式无法读取 '+tokens[i])
  return result
}

/** Results of numbers that are typed in or counted (`key` of the state) and of readings (`source`). One missing number leaves them open. */
async function calculation(taku,{inputs,results}) {
  for (const {expr} of results) arithmetic(expr,Object.fromEntries(inputs.map(({id}) => [id,1])))
  let values = (await taku.state.get()).values
  const read = {}
  const number = ({key,source,path,per}) => {
    const value = key ? values[key] : path.split('/').slice(1).reduce((v,k) => v?.[k],read[source])
    return value == null || String(value).trim() === '' ? NaN : Number(value)/(per ?? 1)
  }
  const say = () => {
    const names = Object.fromEntries(inputs.map(input => [input.id,number(input)])), ready = Object.values(names).every(Number.isFinite)
    for (const {at,expr} of results) {
      const value = ready ? arithmetic(expr,names) : NaN
      document.getElementById(at).textContent = Number.isFinite(value) ? new Intl.NumberFormat(undefined,{maximumFractionDigits:2,useGrouping:false}).format(value) : '–'
    }
  }
  say()
  taku.state.watch(now => { values = now.values; say() })
  for (const source of new Set(inputs.map(input => input.source).filter(Boolean)))
    await taku.data.watch(source,({value}) => { read[source] = value; say() })
}
