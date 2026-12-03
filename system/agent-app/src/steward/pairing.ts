import {BridgeError} from './client.ts';
import type {BridgeInfo} from './contract.ts';

export function discoveryCode(
  info: BridgeInfo,
  copiedCode: string,
  dismissed: ReadonlySet<string>,
  computers: readonly {computerId: string}[],
): string | undefined {
  const {computerId, pairingActive} = info;
  if (!computerId || !pairingActive || dismissed.has(computerId) || computers.some(c => c.computerId === computerId)) return;
  return copiedCode;
}

export function isRejectedPairingCode(error: unknown): boolean {
  return error instanceof BridgeError && (
    error.status === 401 || ['INVALID_CODE', 'CODE_MISMATCH', 'PAIRING_EXPIRED', 'UNAUTHORIZED'].includes(error.code)
  );
}

export function watchPairingDiscovery(
  probe: () => Promise<BridgeInfo | null>,
  accept: (info: BridgeInfo | null) => boolean,
  onTimeout?: () => void,
): () => void {
  let active = true;
  let next: ReturnType<typeof setTimeout>;
  const stop = () => { active = false; clearTimeout(next); clearTimeout(deadline); };
  const deadline = onTimeout ? setTimeout(() => { stop(); onTimeout(); }, 15_000) : undefined;
  const poll = async () => {
    const info = await probe().catch(() => null);
    if (!active) return;
    if (accept(info)) stop();
    else next = setTimeout(poll, 2500);
  };
  void poll();
  return stop;
}
