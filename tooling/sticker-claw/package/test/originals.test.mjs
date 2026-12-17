import {test} from 'node:test'
import assert from 'node:assert/strict'
import {originalLoader} from '../web/originals.js'
import {sha} from '../src/archive.mjs'

const bytes = Buffer.from('sample of verified bytes')
const path = '/__taku/assets/by-path/media/'+sha(bytes)+'.png'
const png = (content=bytes) => new Response(content, {headers:{'Content-Type':'image/png'}})
const outage = (status=503) => new Response(null, {status, headers:{'Retry-After':'60'}})

test('concurrent uses of a verified original share just one request', async t=>{
  let calls = 0
  const get = originalLoader([path], async (input,options) => {
    calls++
    assert.equal(input,path)
    assert.equal(options.mode,'same-origin')
    assert.equal(options.redirect,'error')
    return png()
  })
  const [one,two] = await Promise.all([get(0),get(0)])
  assert.ok(one.url?.startsWith('blob:'))
  t.after(()=>URL.revokeObjectURL(one.url))
  assert.equal(two.url,one.url)
  assert.deepEqual(await get(0),one)
  assert.equal(calls,1)
})

test('site-wide 503 and 429 back off across all toys, with one probe before recovery', async t=>{
  let clock = 1000, calls = 0
  const get = originalLoader([path,path], async () => {
    calls++
    if (calls===1) return outage()
    if (calls===2) return outage(429)
    return png()
  }, ()=>clock)
  assert.deepEqual(await get(0),{retryAt:61000})
  clock += 59999
  assert.deepEqual(await get(1),{retryAt:61000})
  assert.equal(calls,1)
  clock++
  const both = await Promise.all([get(1),get(0)])
  assert.deepEqual(both,[{retryAt:121000},{retryAt:121000}])
  assert.equal(calls,2)
  clock += 60000
  const ok = await get(0)
  t.after(()=>URL.revokeObjectURL(ok.url))
  assert.ok(ok.url?.startsWith('blob:'))
  assert.equal(calls,3)
})

test('refuse external URLs, unexpected content, wrong bytes and declared oversize', async ()=>{
  for (const input of ['//other.invalid/image.png', path+'?q=1','/media/not-a-sticker.png']) {
    let requests=0
    assert.deepEqual(await originalLoader([input],async()=>{requests++;return png()})(0),{})
    assert.equal(requests,0)
  }
  for (const response of [png('wrong sticker'), new Response(bytes),new Response(bytes,{
    headers:{'content-type':'image/png','content-length':4*1024*1024+1}
  }),new Response(null,{status:404})]) {
    assert.deepEqual(await originalLoader([path],async()=>response)(0),{})
  }
})
