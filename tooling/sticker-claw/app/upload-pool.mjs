// Mobile adaptation for confirmed Taku Publisher transfers only.
export function progress(stage, completed = 0, total = 0) {
    process.stderr.write(JSON.stringify({status: 'claw_upload_progress', stage, completed, total}) + '\n');
}

// Serialize checkpoint updates even when PUT operations complete out of order.
export function serial() {
    let tail = Promise.resolve();
    return job => (tail = tail.then(job));
}

// Coalesce concurrent 401s into one call to the original CLI renewal function.
export function singleFlight(fn) {
    let inFlight;
    return (...args) => {
        if (!inFlight)
            inFlight = Promise.resolve().then(() => fn(...args)).finally(() => { inFlight = undefined; });
        return inFlight;
    };
}

export async function uploadQueue(stage, rows, total, send) {
    const limit = process.env.CLAW_SERIAL_UPLOAD === '1' ? 1 : 3;
    let next = 0;
    let completed = total - rows.length;
    let failed = false;
    let failure;
    progress(stage, completed, total);
    async function worker() {
        while (!failed && next < rows.length) {
            const item = rows[next++];
            try {
                await send(item);
                progress(stage, ++completed, total);
            } catch (e) {
                if (!failed) failure = e;
                failed = true;
            }
        }
    }
    // Never finalize or retry with checkpoint writes or transfers pending.
    await Promise.all(Array.from({length: Math.min(rows.length, limit)}, worker));
    if (failed) throw failure;
}
