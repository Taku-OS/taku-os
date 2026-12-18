/**
 * Broker confirmations as NativeBridge queues them, for the unit tests and the touch probe's shot.
 * Sample data only: no account, file or request behind them exists.
 */
import type {PendingQuestion} from './session';

const SHA = 'fc189be2f38abbd6da37186f21fa6f9a94ca74c12cbb9417fc2a0f14981f6e23';
export const SERVICE_FILES = `"images": "/data/local/agentos/work/3d/input/tempura_input.png" as "tempura_input.png" ("image/png", 488856 B, sha256:${SHA})`;

const row = (label: string, value: string, style = 'fact') => ({label, value, style});

export interface ServiceCallSample {
  estimate?: {label: string; credits: string; usd: string};
  tier?: string;
  effects?: string;
}

/** One taku_service call (TakuServiceTools.card, then the broker's glance) for Hyper3D. */
export function serviceCallQuestion({estimate = {label: 'Estimated cost', credits: '108 Credits', usd: '~$0.30'},
  tier = 'Gen-2.5-High', effects = 'Uploads 1 image · Saves to this phone'}: ServiceCallSample = {}): PendingQuestion {
  return {key: 'c-1', method: 'phone/confirmAction', params: {threadId: 't', turnId: 'u',
    arguments: {title: 'Run hyper3d /rodin', summary: 'Taku will call /service/hyper3d/rodin on your Taku account.',
      confirmLabel: 'Confirm', fields: [
        row('Estimated cost', estimate.usd ? `${estimate.credits} (${estimate.usd})` : estimate.credits, 'notice'),
        row('Endpoint', 'POST /service/hyper3d/rodin'), row('Account', 'user@example.com'),
        row('Field.tier', '"Gen-2.5-High"'), row('Field.geometry_file_format', '"glb"'), row('Field.material', '"PBR"'),
        row('Field.mesh_mode', '"Raw"'), row('Field.prompt', '"A tempura-shaped plush character"'),
        row('Files', SERVICE_FILES), row('Save to', '"/data/local/agentos/work/3d/tempura"')]},
    takuService: {confirmedByBroker: true, glance: {service: 'Hyper3D', tier, effects, estimate}}}};
}

/**
 * A rodin_batch of [count] images (RodinBatch.stage). NativeBridge marks a batch with
 * confirmedByBroker alone: it has no glance, so it keeps the plain card.
 */
export function serviceBatchQuestion(count = 2): PendingQuestion {
  const credits = 108, total = count * credits;
  const images = Array.from({length: count}, (_, i) => row(`images [${i + 1}]`,
    `"/data/local/agentos/work/3d/input/plush_${i + 1}.png" as "plush_${i + 1}.png" (image/png, 488856 B, sha256:${SHA}) requestId: batch-${i + 1}`));
  return {key: 'b-1', method: 'phone/confirmAction', params: {threadId: 't', turnId: 'u',
    arguments: {title: `Generate ${count} Hyper3D model${count === 1 ? '' : 's'}`,
      summary: `Upload one image per model. ${count} × ${credits} credits, up to ${total} credits. Stop on the first error. No automatic retries.`,
      fields: [row('Account', '"user@example.com"'),
        row('POST /service/hyper3d/rodin', '{"tier":"Gen-2.5-High","geometry_file_format":"glb","material":"PBR","mesh_mode":"Raw"}'),
        ...images],
      confirmLabel: `Confirm up to ${total} credits`},
    takuService: {confirmedByBroker: true}}};
}
