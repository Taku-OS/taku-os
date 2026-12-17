import {list, record, string, type PendingQuestion} from './session';

/** One row of the card: a parameter's raw name and its escaped value, exactly as the broker shows it. */
export interface ServiceConfirmRow {
  label: string;
  value: string;
}

/**
 * A taku_service confirmation in two layers. The collapsed layer is the broker's glance of the
 * prepared call (service, tier, uploads and local save) and its estimate; the details are every
 * row of the card the broker hashed, after its summary. The estimate row is the card's one notice
 * and shows as the settlement line above Confirm rather than as a detail.
 */
export interface ServiceConfirm {
  service: string;
  /** Empty when the request names no tier. */
  tier: string;
  /** "Uploads 1 image · Saves to this phone"; empty when the call does neither. */
  effects: string;
  estimate: {label: string; credits: string; usd: string};
  summary: string;
  details: ServiceConfirmRow[];
  confirmLabel: string;
}

/** The two-layer card of a pending taku_service confirmation, or null for any other request. */
export function serviceConfirm(question: PendingQuestion): ServiceConfirm | null {
  if (question.method !== 'phone/confirmAction') return null;
  const glance = record(record(question.params.takuService).glance);
  const service = string(glance.service);
  if (!service) return null;
  const args = record(question.params.arguments), estimate = record(glance.estimate);
  return {
    service,
    tier: string(glance.tier),
    effects: string(glance.effects),
    estimate: {label: string(estimate.label), credits: string(estimate.credits), usd: string(estimate.usd)},
    summary: string(args.summary),
    details: list(args.fields).map(record).filter(field => field.style !== 'notice')
      .map(field => ({label: string(field.label), value: string(field.value)})),
    confirmLabel: string(args.confirmLabel),
  };
}

/**
 * Confirm spends credits, so it takes a touch only if the touch began once the card had held its
 * place and size on screen this long. A touch that begins while the card moves (its Details, the
 * keyboard, a scroll, a streaming reply) was aimed at whatever was there before, so it does nothing.
 */
export const CONFIRM_STILL_MS = 500;

/** [touchAt]: when the touch began; [movedAt]: when the card last moved on screen. */
export function confirmTouchAccepted(touchAt: number, movedAt: number): boolean {
  return touchAt - movedAt >= CONFIRM_STILL_MS;
}
