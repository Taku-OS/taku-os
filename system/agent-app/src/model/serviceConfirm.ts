import {list, record, string, type Json, type PendingQuestion} from './session';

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

/**
 * A confirmation the broker queued for a taku_service call (a single call or a batch): the test
 * PhoneConfirmation.Origin.of makes, the takuService marker that only the broker puts on a card.
 */
export function brokerServiceConfirm(question: PendingQuestion): boolean {
  return question.method === 'phone/confirmAction' && Object.hasOwn(question.params, 'takuService');
}

/**
 * Whether [response] is Confirm on a broker card, the one answer that runs its external call. That
 * call may spend credits, so its touches are guarded (confirmPressedIn) whatever the card shows;
 * Edit details and Cancel run nothing and take any touch.
 */
export function requiresConfirmGuard(question: PendingQuestion, response: Json): boolean {
  return brokerServiceConfirm(question) && response.decision === 'confirm';
}

/**
 * The two-layer card of a broker confirmation with a glance (a single taku_service call), or null
 * for any other request; a batch has no glance and keeps the plain card.
 */
export function serviceConfirm(question: PendingQuestion): ServiceConfirm | null {
  if (!brokerServiceConfirm(question)) return null;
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

/** [touchAt]: when the touch began; [movedAt]: when the card last moved on screen, on the same clock. */
export function confirmTouchAccepted(touchAt: number, movedAt: number): boolean {
  return touchAt - movedAt >= CONFIRM_STILL_MS;
}

/**
 * The fingers on Confirm, judged once: true or false from the first finger down until the last one
 * lifts, null between touches.
 */
export type ConfirmTouch = boolean | null;

/**
 * Judges a finger landing on Confirm. A finger landing while another is still down keeps the
 * verdict the first one got. [touchAt] is the touch-start event's own nativeEvent.timestamp, never
 * the time the JS thread gets round to the handler. On Android that is MotionEvent.getEventTime(),
 * SystemClock.uptimeMillis(), and [movedAt] is stamped with React Native's performance.now(), the
 * same monotonic clock since boot (NativePerformance::now). Date.now() is wall time, another base.
 */
export const confirmPressedIn = (touch: ConfirmTouch, touchAt: number, movedAt: number): ConfirmTouch =>
  touch ?? confirmTouchAccepted(touchAt, movedAt);

/**
 * A finger lifted off Confirm. [fingersLeft] is the touch-end event's nativeEvent.touches.length:
 * the verdict holds until the last finger is up, so lifting one of two never clears a refusal
 * before the other's release presses. A release runs onPress before onTouchEnd: React Native
 * extracts the responder's events before the bubbling touch events.
 */
export const confirmTouchEnded = (touch: ConfirmTouch, fingersLeft: number): ConfirmTouch =>
  fingersLeft === 0 ? null : touch;

/** A TalkBack activation is no touch: with no finger down it finds null and goes through. */
export const confirmPressGoesThrough = (touch: ConfirmTouch): boolean => touch ?? true;
