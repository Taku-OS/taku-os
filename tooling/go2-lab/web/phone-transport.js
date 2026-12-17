// Native WebView intercepts the staged GET. No request body is placed in its URL.
(() => {
  const original = window.fetch.bind(window);
  window.fetch = async (input, options = {}) => {
    const request = new Request(input, options);
    const url = new URL(request.url);
    if (request.method !== 'POST') return original(request);
    if (!['http://127.0.0.1:18845', 'http://127.0.0.1:18846'].includes(url.origin)) {
      throw new TypeError('INVALID_ROUTE');
    }
    const bytes = new Uint8Array(await request.arrayBuffer());
    if (bytes.length > 10485760) throw new RangeError('REQUEST_TOO_LARGE');
    let binary = '';
    for (let i = 0; i < bytes.length; i += 16384) {
      binary += String.fromCharCode(...bytes.subarray(i, i + 16384));
    }
    const id = Go2Transport.stage(btoa(binary));
    if (!id) throw new Error('BRIDGE_BUSY');
    try {
      const query = new URLSearchParams({ path: url.pathname + url.search, port: url.port });
      return await original('/_go2_post/' + id + '?' + query, {cache: 'no-store', signal: request.signal});
    } finally {
      Go2Transport.discard(id);
    }
  };
})();
