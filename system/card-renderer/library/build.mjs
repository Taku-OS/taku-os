// node build.mjs LIB OUT   builds runtime.js and runtime.css. SAMPLE=1 keeps the fixtures, for check.mjs only.
import { createRequire } from 'node:module'
import path from 'node:path'
import fs from 'node:fs'
process.env.NODE_ENV = 'production'
const [lib, out] = process.argv.slice(2)
const req = createRequire(path.join(lib, 'package.json'))
const { build, createServer } = await import(path.join(lib,'node_modules/vite/dist/node/index.js'))
const react = (await import(path.join(lib,'node_modules/@vitejs/plugin-react/dist/index.js'))).default
const here = path.dirname(new URL(import.meta.url).pathname)
const RASTER = /\.(png|jpe?g|webp|avif|gif|mp3|m4a|wav|ogg|mp4|webm)(\?.*)?$/i
const marks = fs.readFileSync(path.join(here, 'excluded-marks.txt'), 'utf8').split('\n').filter(l => l && l[0] !== '#').map(l => new RegExp('^' + l.replace(/[.]/g, '\\.').replace(/\*/g, '.*') + '$'))
const src = path.join(lib, 'src'), dropped = { raster: new Set(), mark: new Set(), fixtures: new Set() }, kept = new Set()
// OFFER names the catalog: only what it lists goes in, so no code or sample text of the rest is shipped.
const entries = process.env.OFFER ? JSON.parse(fs.readFileSync(process.env.OFFER)) : []
const offered = process.env.OFFER && entries.map(e => e.id)
const families = offered && [...new Set(offered.map(i => i.split('/')[0]))].filter(f => f !== 'standalone')
const barred = rel => RASTER.test(rel) ? 'raster' : marks.some(m => m.test(rel)) ? 'mark' : null
const ssr = await createServer({ root: lib, configFile: false, logLevel: 'error', server: { middlewareMode: true, hmr: false, watch: null }, appType: 'custom', build: { assetsInlineLimit: 0 }, optimizeDeps: { noDiscovery: true }, resolve: { alias: { 'distortion-waves': path.join(lib, 'vendor/distortion-waves/src/index.ts') } } })
/** A fixture module with its content blanked. Only permitted artwork survives, as imports. */
async function blank(id) {
  const mod = await ssr.ssrLoadModule(id), imports = [], seen = new Map()
  const lit = v => {
    if (typeof v === 'string') { const m = v.match(/^\/?src\/(assets\/.+?)(\?.*)?$/) || v.match(/\/src\/(assets\/.+?)(\?.*)?$/)
      if (!m) { if (v.startsWith('data:')) throw Error('inlined artwork in ' + id); return '""' }
      const why = barred(m[1]); if (why) { dropped[why].add(m[1]); return '""' }
      kept.add(m[1]); if (!seen.has(m[1])) { seen.set(m[1], 'a' + seen.size); imports.push(`import ${seen.get(m[1])} from ${JSON.stringify(path.join(src, m[1]))}`) } return seen.get(m[1]) }
    if (typeof v === 'number') return '0'; if (typeof v === 'boolean') return 'false'; if (v == null) return String(v); if (typeof v === 'function') return '(()=>undefined)'
    if (Array.isArray(v)) { const k = v.map(lit); return k.some(x => /(^|[:\[,])a\d+/.test(x)) ? '[' + k.join(',') + ']' : '[]' }
    return '{' + Object.entries(v).map(([k, x]) => JSON.stringify(k) + ':' + lit(x)).join(',') + '}' }
  const body = Object.entries(mod).map(([k, v]) => `export const ${k} = ${lit(v)}`).join('\n'); dropped.fixtures.add(path.relative(src, id)); return imports.join('\n') + '\n' + body }
const trim = { name: 'runtime-only', enforce: 'pre',
  async resolveId(s, from) {
    if (s === 'virtual:catalog') return '\0catalog'
    if (s === './extras' && from?.endsWith('catalog/index.ts')) return '\0extras'
    if (/\.(png|jpe?g|webp|avif|gif|svg|ico|mp3|m4a|wav|ogg|mp4|webm)(\?.*)?$/i.test(s)) { const rel = path.relative(src, path.resolve(path.dirname(from), s.replace(/\?.*/, ''))), why = barred(rel); if (why) { dropped[why].add(rel); return '\0none' } kept.add(rel) } },
  async load(id) {
    if (id === '\0catalog') return `export default ${JSON.stringify(entries)}`
    if (id === '\0none') return `export default ${JSON.stringify(process.env.SAMPLE ? 'data:image/dropped,' : '')}`
    if (offered && id === path.join(src, 'cards/index.ts')) return families.map((f, i) => `import {components as c${i}} from './${f}'`).join('\n') + '\nexport const categoryExamples = {}\nexport const categoryComponents = {' + families.map((f, i) => `${JSON.stringify(f)}: c${i}`).join(',') + '}'
    if (offered && id === path.join(src, 'inventory.json')) return JSON.stringify(JSON.parse(fs.readFileSync(id)).map(c => ({ slug: c.slug, name: c.name, examples: c.examples.filter(e => offered.includes(`${c.slug}/${e.slug}`)).map(({ slug, name, size, light, dark }) => ({ slug, name, size, light, dark })) })).filter(c => c.examples.length))
    if (offered && id === '\0extras' && !offered.includes('standalone/slide-control')) return 'export const extraComponents = []'
    if (id === '\0extras') return `import {createElement} from 'react'; import {defineComponent} from '@lib/catalog/define'; import {SlideControl,slideToLock} from '@lib/standalone/slide-control'
      export const extraComponents=[{id:'standalone/slide-control',name:'Slide Control',category:{slug:'standalone',name:'Standalone'},presentation:'control',width:380,height:64,listed:true,definition:defineComponent(slideToLock,(data,theme)=>createElement(SlideControl,{data,theme}))}]`
    if (!process.env.SAMPLE && /\/src\/(cards|standalone)\/[^?]*\/fixtures\.tsx?$/.test(id)) return blank(id) } }
const r = await build({ root: here, configFile: false, logLevel: 'warn', plugins: [trim, react()], define: { 'process.env.NODE_ENV': '"production"' },
  resolve: { alias: { '@lib': path.join(lib, 'src'), 'distortion-waves': path.join(lib, 'vendor/distortion-waves/src/index.ts'), react: path.join(lib,'node_modules/react'), 'react-dom': path.join(lib,'node_modules/react-dom') } },
  build: { outDir: out, emptyOutDir: true, assetsInlineLimit: 1e9, cssCodeSplit: false, modulePreload: false, rollupOptions: { input: path.join(here, 'runtime.tsx'), preserveEntrySignatures: 'strict', output: { inlineDynamicImports: true, entryFileNames: 'runtime.js', assetFileNames: 'runtime[extname]' } } } })
const chunks = [r].flat().flatMap(x => x.output)
const mods = {}
for (const c of chunks) if (c.modules) for (const [m, i] of Object.entries(c.modules)) { const k = m.replace(lib, '').split('/').slice(0, 4).join('/').replace(/\0/g,''); mods[k] = (mods[k] || 0) + i.renderedLength }
console.log(Object.entries(mods).sort((a, b) => b[1] - a[1]).slice(0, 22).map(([k, v]) => `${(v / 1024).toFixed(0)}k ${k}`).join('\n'))
await ssr.close()
const code = fs.readFileSync(path.join(out, 'runtime.js'), 'utf8'), { createHash } = await import('node:crypto'), sha = f => createHash('sha256').update(fs.readFileSync(path.join(out, f))).digest('hex')
fs.writeFileSync(path.join(out, '../runtime.lock.json'), JSON.stringify({ files: { 'runtime.js': sha('runtime.js'), 'runtime.css': sha('runtime.css') }, excluded: { images: [...dropped.raster].sort(), marks: [...dropped.mark].sort(), blankedFixtures: [...dropped.fixtures].sort() }, artworkKept: [...kept].sort(), ...(offered && { offered }) }, null, 1))
console.log('js', code.length, 'css', fs.statSync(path.join(out, 'runtime.css')).size, 'images dropped', dropped.raster.size, 'marks dropped', dropped.mark.size, 'fixture modules blanked', dropped.fixtures.size, 'artwork kept', kept.size)
const probe = ['Kytoto', 'Pink Matter', 'Warrirors', 'Air Canada', 'Starbucks', 'Interstellar', 'Uber', 'Tesla', 'Malicool', 'Halifax', 'Slack', 'Frank O', 'Instagram', 'Figma', 'Jack', 'Google']; console.log('sample strings still in code:', probe.filter(p => code.includes(p)).map(p => { const i = code.indexOf(p); return p + ' <' + code.slice(Math.max(0, i - 30), i + 40).replace(/\s+/g, ' ') + '>' }))
if (offered && probe.some(p => code.includes(p))) { console.error('sample text in the shipped bundle'); process.exit(1) }
process.exit(0)
