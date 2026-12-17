// Original images stay in Sites' metered material library. Keep a verified blob
// only for this page, so using it in several places never needs a second GET.
const maxBytes = 4 * 1024 * 1024
function delay(header, now) {
  if (!header) return 0
  const ms = /^\d+$/.test(header) ? Number(header) * 1000 : Date.parse(header) - now
  return Number.isFinite(ms) && ms > 0 ? ms : 0
}

export function originalLoader(paths, request = fetch, now = Date.now) {
  const entries = new Map()
  let resumeAt = 0, probe
  async function read(path) {
    const digest = /^\/__taku\/assets\/by-path\/media\/([a-f0-9]{64})\.png$/.exec(path)?.[1]
    if (!digest) return {}
    const controller = new AbortController()
    const timeout = setTimeout(() => controller.abort(), 9000)
    try {
      const res = await request(path, {mode:'same-origin', credentials:'omit', redirect:'error', signal:controller.signal})
      if (res.status === 429 || res.status === 503) {
        const pause = delay(res.headers.get('retry-after'), now()) || 3000
        resumeAt = Math.max(resumeAt, now()+pause)
        return {retryAt:resumeAt}
      }
      if (!res.ok) return res.status >= 500 ? {retryAt:now()+3000} : {}
      if (res.headers.get('content-type')?.split(';')[0].trim() !== 'image/png' ||
          Number(res.headers.get('content-length')) > maxBytes) return {}
      const data = await res.arrayBuffer()
      if (!data.byteLength || data.byteLength > maxBytes) return {}
      const hash = new Uint8Array(await crypto.subtle.digest('SHA-256', data))
      if (Array.from(hash, n => n.toString(16).padStart(2,'0')).join('') !== digest) return {}
      return {url:URL.createObjectURL(new Blob([data], {type:'image/png'}))}
    } catch {
      return {retryAt:now()+3000}
    } finally {
      clearTimeout(timeout)
      // Also release an unread body when the server has sent an error.
      controller.abort()
    }
  }
  return async function load(k) {
    if (entries.has(k)) return entries.get(k)
    // After a site-wide outage let one request probe before releasing queued thumbnails.
    if (probe) {
      await probe
      if (entries.has(k)) return entries.get(k)
    }
    if (resumeAt > now()) return {retryAt:resumeAt}
    const result = read(paths[k])
    entries.set(k, result)
    if (resumeAt) {
      resumeAt = 0
      probe = result
    }
    const value = await result
    if (probe === result) probe = null
    if (!value.url) entries.delete(k)
    return value
  }
}
