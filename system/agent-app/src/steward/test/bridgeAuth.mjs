// Scripted transport below the JS business client. Native tests exercise the wire credentials.
import {BridgeClient, BridgeError} from '../client.ts';

export function fixtureClient(base, fetchImpl, events = () => ({close() {}})) {
  return new BridgeClient({
    async request(method, path, body) {
      let response;
      try { response = await fetchImpl(base + path, {method, body}); }
      catch { throw new BridgeError('Unavailable', 'UNREACHABLE'); }
      const json = JSON.parse(await response.text());
      if (!response.ok) throw new BridgeError(typeof json.error === 'string' ? json.error : json.error?.message ?? 'Unavailable',
        json.error?.code ?? (response.status === 404 ? 'NOT_FOUND' : 'HTTP_' + response.status), response.status);
      return json;
    },
    events: (handlers, cursor) => events(base + '/api/events', handlers, cursor),
    media: path => 'content://fixture' + path,
  });
}
