/**
 * Server-sent events for `GET /api/events`. React Native's fetch has no streaming body, so the
 * transport is an XMLHttpRequest whose growing `responseText` is fed to [SseParser]. The parser is
 * pure (spec framing: `event:`/`data:`/`id:` fields, blank-line dispatch, comments ignored).
 */

export interface SseMessage {event: string; data: string; id: string}

export class SseParser {
  private buffer = '';
  private event = '';
  private data: string[] = [];
  private id = '';
  private pendingId: string;

  constructor(lastEventId = '') {
    this.id = lastEventId.includes('\0') ? '' : lastEventId;
    this.pendingId = this.id;
  }

  /**
   * The last event id the stream set (spec "last event ID buffer"), kept across events and set
   * by an id-only frame too: the bridge ends each subscription with such a cursor frame.
   */
  get lastEventId(): string { return this.id; }

  /** Feeds a chunk and returns every message it completed. */
  push(chunk: string): SseMessage[] {
    this.buffer += chunk;
    const out: SseMessage[] = [];
    for (;;) {
      const match = /\r\n|\r|\n/.exec(this.buffer);
      if (!match) break;
      // A lone CR at the very end may be the first half of CRLF; wait for the next chunk.
      if (match[0] === '\r' && match.index === this.buffer.length - 1) break;
      const line = this.buffer.slice(0, match.index);
      this.buffer = this.buffer.slice(match.index + match[0].length);
      const message = this.line(line);
      if (message) out.push(message);
    }
    return out;
  }

  private line(line: string): SseMessage | null {
    if (line === '') {
      this.id = this.pendingId;
      if (!this.data.length) { this.event = ''; return null; }
      const message = {event: this.event || 'message', data: this.data.join('\n'), id: this.id};
      this.event = ''; this.data = [];
      return message;
    }
    if (line.startsWith(':')) return null;
    const colon = line.indexOf(':');
    const field = colon < 0 ? line : line.slice(0, colon);
    let value = colon < 0 ? '' : line.slice(colon + 1);
    if (value.startsWith(' ')) value = value.slice(1);
    if (field === 'event') this.event = value;
    else if (field === 'data') this.data.push(value);
    else if (field === 'id' && !value.includes('\0')) this.pendingId = value;
    return null;
  }
}

export interface SseConnection {close(): void}
export interface SseHandlers {
  onOpen(): void;
  onMessage(message: SseMessage): void;
  /** The stream ended or failed; [status] is the HTTP status when one arrived. */
  onClose(status: number, rotated?: boolean): void;
  /**
   * Any bytes arrived (events, cursor frames or the bridge's 15 s heartbeat comments), with the
   * stream's current last event id: proof the socket is alive and where to resume from.
   */
  onActivity?(lastEventId: string): void;
}

/**
 * Opens one stream; the caller owns reconnecting. [lastEventId] resumes after the last event this
 * phone saw (`Last-Event-ID`), so the bridge replays what was missed while the socket was down.
 */
export function openSse(url: string, headers: Record<string, string>, handlers: SseHandlers, lastEventId?: string): SseConnection {
  const xhr = new XMLHttpRequest();
  const parser = new SseParser(lastEventId);
  let seen = 0, opened = false, closed = false;
  const finish = () => {
    if (closed) return;
    closed = true;
    handlers.onClose(xhr.status);
  };
  const drain = () => {
    const body = xhr.responseText ?? '';
    if (body.length > seen) {
      const chunk = body.slice(seen);
      seen = body.length;
      for (const message of parser.push(chunk)) handlers.onMessage(message);
      handlers.onActivity?.(parser.lastEventId);
      if (seen >= 512 * 1024 && !closed) {
        closed = true;
        xhr.abort();
        handlers.onClose(200, true);
      }
    }
  };
  xhr.open('GET', url);
  for (const [name, value] of Object.entries(headers)) xhr.setRequestHeader(name, value);
  xhr.setRequestHeader('Accept', 'text/event-stream');
  xhr.setRequestHeader('Cache-Control', 'no-cache');
  if (lastEventId) xhr.setRequestHeader('Last-Event-ID', lastEventId);
  xhr.onreadystatechange = () => {
    if (closed) return;
    if (xhr.readyState >= 2 && !opened && xhr.status >= 200 && xhr.status < 300) { opened = true; handlers.onOpen(); }
    if (xhr.readyState >= 3 && xhr.status >= 200 && xhr.status < 300) drain();
    if (xhr.readyState === 4) finish();
  };
  xhr.onprogress = () => { if (!closed && xhr.status >= 200 && xhr.status < 300) drain(); };
  xhr.onerror = finish;
  xhr.ontimeout = finish;
  xhr.send();
  return {close() {
    if (closed) return;
    closed = true;
    try { xhr.abort(); } catch { /* already gone */ }
  }};
}
