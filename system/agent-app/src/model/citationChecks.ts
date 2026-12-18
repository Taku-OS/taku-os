/** The v1 session stream never carries citation data. Only visible chat rows
 * request counts. null means no citation, zero means all its sources expired. */
export type ReplyKey = {turnId: string; replyId: string; replyRevision: number};
type Count = number | null;
type Query = (threadId: string, replies: ReplyKey[]) => Promise<Count[]>;
type Row = {threadId: string; reply: ReplyKey; receive: (count: Count) => void};

export function createCitationChecks(query: Query, quiet: () => Promise<void>) {
  const pending = new Set<Row>();
  let running = false;
  async function drain() {
    if (running) return;
    running = true;
    try {
      while (pending.size) {
        await quiet();
        const batch = new Map<string, Row[]>();
        let thread = '';
        for (const row of pending) {
          if (!thread) thread = row.threadId;
          if (thread !== row.threadId) continue;
          const key = JSON.stringify(row.reply);
          if (!batch.has(key) && batch.size === 32) continue;
          const group = batch.get(key) ?? [];
          group.push(row);
          batch.set(key, group);
          pending.delete(row);
        }
        if (!batch.size) continue;
        const rows = [...batch.values()];
        try {
          const counts = await query(thread, rows.map(group => group[0].reply));
          rows.forEach((group, i) => group.forEach(row => row.receive(counts[i])));
        } catch {
          // Never imply a citation or a withdrawal on a failed status read.
          for (const group of rows) for (const row of group) row.receive(null);
        }
      }
    } finally { running = false; }
  }
  return (threadId: string, reply: ReplyKey, receive: Row['receive']) => {
    let alive = true;
    const row = {threadId, reply, receive: (value: Count) => { if (alive) receive(value); }};
    pending.add(row);
    // Collect mounts and foreground notifications for this frame.
    if (!running && pending.size === 1) setTimeout(() => void drain(), 16);
    return () => { alive = false; pending.delete(row); };
  };
}
