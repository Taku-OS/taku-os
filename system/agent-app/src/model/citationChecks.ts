/** Only visible chat rows request counts. null means no citation, zero means
 * all its sources expired. A failed lookup must leave a way to retry. */
export type ReplyKey = {turnId: string; replyId: string; replyRevision: number};
type Count = number | null;
export type CitationStatus = Count | 'failed';
type Query = (threadId: string, replies: ReplyKey[]) => Promise<Count[]>;
type Row = {threadId: string; reply: ReplyKey; receive: (value: CitationStatus) => void; active: boolean; attempt: number};

export function createCitationChecks(query: Query, quiet: () => Promise<void>, backoff = [150, 450, 1200]) {
  const pending = new Set<Row>();
  let running = false;
  function enqueue(row: Row) {
    if (!row.active) return;
    pending.add(row);
    // Collect mounts, retries and foreground notifications for this frame.
    if (!running && pending.size === 1) setTimeout(() => void drain(), 16);
  }
  async function drain() {
    if (running) return;
    running = true;
    try {
      while (pending.size) {
        await quiet();
        const first = pending.values().next().value;
        if (!first) break;
        const {threadId, attempt} = first;
        const batch = new Map<string, Row[]>();
        for (const row of pending) {
          if (row.threadId !== threadId || row.attempt !== attempt) continue;
          const key = JSON.stringify(row.reply);
          if (!batch.has(key) && batch.size === 32) continue;
          const group = batch.get(key) ?? [];
          group.push(row);
          batch.set(key, group);
          pending.delete(row);
        }
        const rows = [...batch.values()];
        let counts: Count[];
        try {
          counts = await query(threadId, rows.map(group => group[0].reply));
        } catch {
          const live = rows.flat().filter(row => row.active);
          if (attempt >= backoff.length) {
            for (const row of live) row.receive('failed');
          } else if (live.length) {
            // Other visible batches can run during the delay. enqueue checks
            // cancellation again, including rows recycled during backoff.
            setTimeout(() => {
              for (const row of live) { row.attempt++; enqueue(row); }
            }, backoff[attempt]);
          }
          continue;
        }
        rows.forEach((group, i) => {
          for (const row of group) if (row.active) row.receive(counts[i]);
        });
      }
    } finally { running = false; }
  }
  return (threadId: string, reply: ReplyKey, receive: Row['receive']) => {
    const row: Row = {threadId, reply, receive, active: true, attempt: 0};
    enqueue(row);
    return () => { row.active = false; pending.delete(row); };
  };
}

/** Poll only while a quote is open. check returns the original source indices,
 * never new text. Schedule from completion so a slow gateway cannot pile up reads. */
export function watchCitationSources(
  check: () => Promise<{items: {index: number}[]}>,
  receive: (indices: Set<number>) => void,
  failed: () => void,
  interval = 2500,
) {
  let active = true;
  let timer = setTimeout(poll, interval);
  async function poll() {
    let result;
    try {
      result = await check();
    } catch {
      if (active) failed();
      return;
    }
    if (!active) return;
    receive(new Set(result.items.map(item => item.index)));
    if (active) timer = setTimeout(poll, interval);
  }
  return () => { active = false; clearTimeout(timer); };
}
