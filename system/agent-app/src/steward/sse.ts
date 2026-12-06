/** Incremental framing of the native event stream. */
export interface SseMessage {event: string; data: string; id: string}

export class SseParser {
  private buffer = '';
  private event = '';
  private data: string[] = [];
  private dataLength = 0;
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
      if (!match) {
        if (this.buffer.length > 512 * 1024) throw new Error('Event line exceeded limit');
        break;
      }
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
      this.event = ''; this.data = []; this.dataLength = 0;
      return message;
    }
    if (line.startsWith(':')) return null;
    const colon = line.indexOf(':');
    const field = colon < 0 ? line : line.slice(0, colon);
    let value = colon < 0 ? '' : line.slice(colon + 1);
    if (value.startsWith(' ')) value = value.slice(1);
    if (field === 'event') this.event = value;
    else if (field === 'data') {
      this.dataLength += value.length + 1;
      if (this.dataLength > 512 * 1024) throw new Error('Event exceeded limit');
      this.data.push(value);
    }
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

/** Receives fragments from OkHttp; the runtime owns reconnecting with the last cursor. */
export function receiveSse(handlers: SseHandlers, lastEventId?: string) {
  const parser = new SseParser(lastEventId);
  return (chunk: string) => {
    for (const message of parser.push(chunk)) handlers.onMessage(message);
    handlers.onActivity?.(parser.lastEventId);
  };
}
