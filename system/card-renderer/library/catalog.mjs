// Writes components.json: what a card author, an Agent and the page know about each component that passed check.mjs.
//   node catalog.mjs LIB types.json check.json OUT
// Name, size and the large form a lone tile takes come from the library's own catalog (its catalog.mjs keeps it), the
// fields from its types and what the component reads. A field appears only if the component reads it.
// `form` shows how a text with digits is written: digits become 9 and words become "text".
import fs from 'node:fs'; import path from 'node:path'; import { createRequire } from 'node:module'
const [lib, typesFile, checkFile, out] = process.argv.slice(2)
const types = JSON.parse(fs.readFileSync(typesFile)), checked = JSON.parse(fs.readFileSync(checkFile))
const catalog = JSON.parse(fs.readFileSync(path.join(lib, '.agents/skills/taku-genui/references/catalog.json'))).components
// The sizes a web card can have. A pill lives in the pinned rail, which web cards do not enter.
const SIZES = ['large', 'medium', 'small']
const { createServer } = await import(path.join(lib, 'node_modules/vite/dist/node/index.js'))
const ssr = await createServer({ root: lib, configFile: false, logLevel: 'error', server: { middlewareMode: true, hmr: false, watch: null }, appType: 'custom', build: { assetsInlineLimit: 0 }, optimizeDeps: { noDiscovery: true }, resolve: { alias: { 'distortion-waves': path.join(lib, 'vendor/distortion-waves/src/index.ts') } } })
const { categoryComponents } = await ssr.ssrLoadModule('/src/cards/index.ts')
const ART = /\/([^/?]+?)(-\d+)?(-light|-dark|-brand)*\.svg(\?.*)?$/
const drawn = v => typeof v === 'string' ? v.match(ART)?.[1] : v && typeof v === 'object' && 'light' in v ? drawn(v.light) : undefined
const form = s => s.replace(/\p{L}+/gu, (w, i) => /^\s?\d/.test(s.slice(i + w.length)) || !/\d\s*$/.test(s.slice(0, i)) ? 'text' : w).replace(/\d/g, '9')
const entries = []
for (const { id, name, presentation: size, width, height, largeFallback } of catalog) {
  const result = checked.find(r => r.id === id), [family, slug] = id.split('/')
  if (!result || !SIZES.includes(size) || ['content', 'artwork', 'geometry', 'state'].some(k => result[k].length)) continue
  const reads = new Set(result.reads), sample = categoryComponents[family][slug].defaults.data
  const field = (type, value, at) => {
    const art = drawn(value)
    if (art) return { image: art }
    if (Array.isArray(type)) return { enum: type.map(t => t.slice(1)) }
    if (type.array) return { list: field(type.array[0], value[0], at + '[]') }
    if (typeof type === 'object') return { fields: Object.fromEntries(Object.entries(type).flatMap(([key, t]) => {
      const name = key.replace(/\?$/, ''), next = at + '/' + name
      if (!reads.has(next)) return []
      const spec = field(t, value?.[name], next)
      return [[name, name === key ? spec : { ...spec, optional: true }]]
    })) }
    return type === 'string' && /\d/.test(value ?? '') ? { type, form: form(value) } : { type }
  }
  entries.push({ id, name, size, width, height, ...(largeFallback && { largeFallback }), ...field(types[id], sample, '') })
}
await ssr.close()
fs.writeFileSync(out, JSON.stringify(entries, null, 1) + '\n')
console.log(entries.map(e => e.id + ' ' + JSON.stringify(e.fields)).join('\n'))
