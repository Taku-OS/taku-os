// Can a card use this component truthfully? Properties of the component only, never its name.
//   content   everything it shows comes from the data it was given
//   artwork   it does not need a picture we cannot supply
//   geometry  the data asks for no pixel positions, paths or dot lists
//   state     whatever a press changes, and every action it offers, can reach the host
// The shape of the data comes from the library's fixtures; every word, number and picture in it is replaced.
import http from 'node:http'; import fs from 'node:fs'; import path from 'node:path'; import { createRequire } from 'node:module'
const [lib, blanked, full, exe, typesFile, outFile] = process.argv.slice(2); const { chromium } = createRequire(path.join(lib, 'package.json'))('@playwright/test')
const types = JSON.parse(fs.readFileSync(typesFile)); const csp = "default-src 'none'; style-src 'self' 'unsafe-inline'; script-src 'nonce-n' 'strict-dynamic'; img-src data: blob:; connect-src 'none'"
const srv = http.createServer((q, s) => { const p = q.url.split('?')[0], h = { 'Content-Security-Policy': csp }; const send = (t, b) => { s.writeHead(200, { ...h, 'Content-Type': t }); s.end(b) }
  if (p === '/i') return send('text/html', "<!doctype html><html data-theme=light><meta charset=utf-8><style>p,h1,h2,h3{margin:0}*{box-sizing:border-box}</style><link rel=stylesheet href=/b/tokens.css><link rel=stylesheet href=/b/runtime.css><body style='margin:0'><main style='width:380px'></main><script nonce=n src=/boot.js></script>")
  if (p === '/boot.js') return send('text/javascript', "Promise.all([import('/b/runtime.js'),import('/f/runtime.js')]).then(([b,f])=>{window.B=b;window.F=f},e=>{window.bad=String(e)})")
  const f = p === '/b/tokens.css' ? path.join(blanked, '../../library-tokens.css') : path.join(p[1] === 'b' ? blanked : full, path.basename(p)); if (!fs.existsSync(f)) { s.writeHead(404); return s.end() } send(p.endsWith('css') ? 'text/css' : 'text/javascript', fs.readFileSync(f)) }).listen(0, '127.0.0.1')
await new Promise(r => srv.on('listening', r)); const b = await chromium.launch({ executablePath: exe }), url = `http://127.0.0.1:${srv.address().port}/i`
const page = async () => { const pg = await b.newPage({ viewport: { width: 380, height: 760 } }); await pg.goto(url); while (!(await pg.evaluate(() => !!(window.B || window.bad)))) await new Promise(r => setTimeout(r, 20)); const e = await pg.evaluate(() => window.bad); if (e) throw Error(e); return pg }
const one = async ([id, type]) => { // runs in the page
  const wait = ms => new Promise(r => setTimeout(r, ms)), main = document.querySelector('main')
  const PIC = /^(data:|blob:)/i, sample = F.catalog.find(c => c.id === id).definition.defaults.data, chrome = B.catalog.find(c => c.id === id).definition.defaults.data
  const enums = t => { const o = new Set(); (function w(x) { if (typeof x === 'string') { if (x[0] === '=') o.add(x.slice(1)) } else if (Array.isArray(x)) x.forEach(w); else if (x) Object.values(x).forEach(w) })(t); return o }, allowed = enums(type)
  // A field the type lets a caller leave out is not a demand. Required in any branch of a union counts as required.
  const required = new Set(); (function w(t, p) { required.add(p); if (Array.isArray(t)) t.forEach(x => w(x, p)); else if (t && typeof t === 'object') Object.entries(t).forEach(([k, x]) => { if (k === 'array' && Array.isArray(x)) x.forEach(y => w(y, p + '[]')); else if (!k.endsWith('?')) w(x, p + '/' + k) }) })(type, '')
  const coords = s => (s.match(/-?\d+(\.\d+)?/g) || []).length >= 6 && /^[MmLlCcHhVvZzQqSsAa\d\s,.\-;:x|]+$/.test(s)
  const pics = [], picked = []; let given = new Set()
  const fake = (v, c, p) => { if (typeof v === 'string') { if (PIC.test(v)) { if (typeof c === 'string' && c) return c; if (required.has(p)) { pics.push(p); return '' } return undefined } if (!v || allowed.has(v) || /^(#|var\(|rgb)/.test(v) || coords(v)) return v; const w = v.replace(/[A-Za-z\u00c0-\u024f]+/g, m => 'q' + 'z'.repeat(Math.max(1, m.length - 1))); return w }
    if (Array.isArray(v)) return v.map((x, i) => fake(x, c?.[i], p + '[]')).filter(x => x !== undefined); if (v && typeof v === 'object') return Object.fromEntries(Object.entries(v).map(([k, x]) => [k, fake(x, c?.[k], p + '/' + k)]).filter(([, x]) => x !== undefined)); return v }
  const data = fake(sample, chrome, '')
  const el = document.createElement('div'); main.replaceChildren(el); const out = { id, content: [], artwork: [], geometry: [], state: [], note: [], reads: [] }, reads = new Set()
  const watch = (v, p) => v && typeof v === 'object' ? new Proxy(v, { get: (t, k, me) => { const x = Reflect.get(t, k); if (typeof k !== 'string' || typeof x === 'function' || Array.isArray(t) && !/^\d+$/.test(k)) return x; const q = p + (Array.isArray(t) ? '[]' : '/' + k); if (x !== undefined) reads.add(q); return watch(x, q) } }) : v
  let h; const text = () => el.innerText.replace(/\s+/g, ' ').trim(), show = d => { h?.unmount(); el.replaceChildren(); h = B.mount(el, id, d, 'light') }
  try { show(watch(structuredClone(data), '')); await wait(700); out.reads = [...reads]; show(structuredClone(data)) } catch (e) { out.content.push('throws: ' + String(e).slice(0, 90)); return out }
  await wait(120)
  const own = w => /^q?z*$/i.test(w), words = s => [...new Set(s.match(/[A-Za-z\u00c0-\u024f]{2,}/g) || [])].filter(w => !own(w) && !allowed.has(w))
  const icu = JSON.stringify(data); out.content = words(text()).filter(w => !icu.includes(w))
  const aria = words([...el.querySelectorAll('[aria-label],[title],[alt]')].map(e => [e.ariaLabel, e.title, e.alt].join(' ')).join(' ')); if (aria.length) out.note.push('fixed English accessibility text: ' + aria.join(' '))
  const visible = e => { const r = e.getBoundingClientRect(); return r.width > 1 && r.height > 1 }
  const holes = [...el.querySelectorAll('img')].filter(i => visible(i) && (!i.getAttribute('src') || !i.naturalWidth)).length + [...el.querySelectorAll('image')].filter(i => !i.getAttribute('href')).length
  const read = p => reads.has(p); if (holes || pics.some(read)) out.artwork = [...new Set(pics.filter(read))].slice(0, 8).concat(holes && !pics.length ? [holes + ' empty pictures'] : [])
  // geometry
  const facts = () => text() + [...el.querySelectorAll('*')].map(e => ['aria-checked', 'aria-pressed', 'aria-selected', 'aria-valuenow', 'aria-expanded', 'checked', 'value'].map(a => e.getAttribute(a) ?? '').join('')).join('') + [...el.querySelectorAll('input')].map(i => i.value + i.checked).join()
  const leaves = []; (function w(v, p) { if (typeof v === 'number' || typeof v === 'string') leaves.push([p, v]); else if (v && typeof v === 'object') Object.entries(v).forEach(([k, x]) => w(x, [...p, k])) })(data, [])
  const at = (o, p, v) => { const c = structuredClone(o); let t = c; p.slice(0, -1).forEach(k => { t = t[k] }); t[p.at(-1)] = v; return c }, seen = new Set()
  const settled = () => el.innerHTML.replace(/(transform|opacity|filter|clip-path|will-change): [^;"]*;?/g, '')
  show(structuredClone(data)); await wait(30); const t0 = text(), s0 = settled()
  for (const [p, v] of leaves) { const key = p.map(k => /^\d+$/.test(k) ? '[]' : '/' + k).join(''); if (seen.has(key)) continue; seen.add(key)
    if (!required.has(key) || !reads.has(key)) continue; if (typeof v === 'string') { if (coords(v)) out.geometry.push(key); continue }
    if (!Number.isFinite(v)) continue; try { const n = v + 7.25; show(at(data, p, n)); await wait(12); const html = settled(); /* a reel of digits moves to show a number: that is text */ const boxes = () => [...el.querySelectorAll('*')].filter(e => !/^[\d\s]+$/.test(e.textContent)).map(e => { const r = e.getBoundingClientRect(); return [r.x, r.y, r.width, r.height].map(Math.round).join() }); if (html !== s0) { show(at(data, p, v)); await wait(700); const f0 = facts(), b0 = boxes(); show(at(data, p, v * 1.5 + 1)); await wait(700); const b1 = boxes(); if (facts() === f0 && b0.length === b1.length && b0.some((x, i) => x !== b1[i])) { out.geometry.push(key); continue } } if (html !== s0 && text() === t0 && (m => new RegExp('(?<![\\d.])' + m + 'px').test(html) || new RegExp(' (x|y|cx|cy|r|d|points|width|height|viewBox|transform)="[^"]*(?<![\\d.])' + m + '(?![\\d.])').test(html))(String(n).replace('.', '\\.'))) out.geometry.push(key) } catch { out.note.push('breaks when ' + key + ' changes') } }
  // Other numbers must not bring in words of the component's own, nor leave a picture larger than an icon standing still beside them.
  const big = () => [...el.querySelectorAll('img')].filter(i => { const r = i.getBoundingClientRect(); return r.width > 32 || r.height > 32 }).map(i => i.src), still = new Set(big()); let numbers = false
  const scaled = (v, k) => typeof v === 'string' ? (/^(data|blob):|^(#|var|rgb)/.test(v) || coords(v) ? v : v.replace(/\d+/g, n => { numbers = true; return String(Math.round(+n * k())) })) : Array.isArray(v) ? v.map(x => scaled(x, k)) : v && typeof v === 'object' ? Object.fromEntries(Object.entries(v).map(([n, x]) => [n, scaled(x, k)])) : v
  let turn = 0; for (const k of [() => .1, () => .5, () => 1.2, () => [.2, 1, .6][turn++ % 3]]) { const d = scaled(structuredClone(data), k); try { show(d) } catch (e) { out.content.push('throws on other numbers'); break } await wait(700); const known = JSON.stringify(d); for (const w of words(text())) if (!known.includes(w) && !out.content.includes(w)) out.content.push(w); const now = big(); for (const x of still) if (!now.includes(x)) still.delete(x) }
  if (numbers && still.size) out.artwork.push(still.size + ' large picture that stays the same whatever the numbers are')
  // state
  show(structuredClone(data)); await wait(60); const callbacks = JSON.stringify(type).includes('FUNCTION')
  const handled = [...el.querySelectorAll('*')].filter(e => { const k = Object.keys(e).find(k => k.startsWith('__reactProps$')); const p = k && e[k]; return p && (p.onClick || p.onChange || p.onInput || p.role === 'slider' || e.matches('button,input,select,textarea,[role=button],[role=slider],[role=switch],[role=checkbox]')) }).slice(0, 14)
  // A press that changes nothing itself is still an ordinary DOM click: the host can hear it, and knows which one it was if its label is a string from the data.
  const strings = new Set(leaves.map(l => l[1]).filter(v => typeof v === 'string')); let changed = 0, mute = 0; for (const e of handled) { if (!e.isConnected) continue; const f = facts(); if (e.matches('input[type=range],[role=slider]')) { e.focus?.(); e.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowRight', bubbles: true })) } else e.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true })); await wait(160); const label = (e.innerText ?? '').trim(); if (facts() !== f) changed++; else if (!label || !strings.has(label)) mute++; for (const n of text().match(/\d+[.:]\d+/g) || []) if (!icu.includes(n)) out.note.push('a press shows a figure not in the data: ' + n); for (const w of words(text())) if (!icu.includes(w) && !out.content.includes(w)) out.content.push(w) }
  if (changed && !callbacks) out.state.push(`${changed} of ${handled.length} controls keep their new value to themselves`)
  if (mute && !callbacks) out.state.push(`${mute} controls the host cannot tell apart`)
  if (handled.length && !changed && !mute) out.note.push('buttons heard as clicks, matched by label')
  h?.unmount(); return out }
const probe = await page(), ids = await probe.evaluate(() => F.catalog.map(c => c.id)); await probe.close()
const res = [], queue = [...ids]; await Promise.all(Array.from({ length: 8 }, async () => { let pg = await page(); while (queue.length) { const id = queue.shift(); try { res.push(await pg.evaluate(one, [id, types[id] ?? {}])) } catch (e) { res.push({ id, content: ['fails: ' + String(e).slice(0, 120)], artwork: [], geometry: [], state: [], note: [] }); await pg.close(); pg = await page() } } }))
await b.close(); srv.close(); res.sort((a, c) => ids.indexOf(a.id) - ids.indexOf(c.id)); const K = ['content', 'artwork', 'geometry', 'state'], why = r => K.filter(k => r[k].length)
fs.writeFileSync(outFile, JSON.stringify(res, null, 1)); const pass = res.filter(r => !why(r).length); console.log('pass', pass.length, 'of', res.length, pass.map(r => r.id))
for (const k of K) console.log(k, 'fails', res.filter(r => r[k].length).length, '| only reason', res.filter(r => why(r).join() === k).length)
for (const r of res) if (why(r).length) console.log(r.id, '·', K.filter(k => r[k].length).map(k => k + ': ' + r[k].join(', ').slice(0, 130)).join(' · '))
