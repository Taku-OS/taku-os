/**
 * The one reading of a card's image references, for presets and composed widgets alike. A card
 * holds what the broker admits (presets.ts IMAGE_PATTERN, the same grammar as UiCardRequest
 * IMAGE_PATTERN): an https URL, a bundled `asset:feed/…` file, or a `taku-media://` handle the agent
 * gateway serves. Anything else is no image, so the widget shows its designed placeholder instead of
 * an empty frame.
 */
import {IMAGE_PATTERN} from './presets.ts';

const GATEWAY = 'content://org.agentos.assistant.agent-gateway';

/** An image already sent in a conversation (its stored file ID): a thumbnail, or the image to view. */
export const sentImageUri = (fileId: string, thumb: boolean): string =>
  `${GATEWAY}/sent/${encodeURIComponent(fileId)}${thumb ? '?size=thumb' : ''}`;

/** A card image the agent cropped from its screen or fetched for a public entity (broker CardMedia). */
export const cardMediaUri = (kind: 'crop' | 'cache', hash: string): string =>
  `${GATEWAY}/media/${kind}/${hash}`;

/** The icon of an app installed on the phone, drawn by the system gateway (a card's brand or app logo). */
export const appIconUri = (packageName: string): string =>
  `${GATEWAY}/app-icon/${encodeURIComponent(packageName)}`;

const SENT = /^taku-media:\/\/attachment\/([A-Za-z0-9-]{1,64})$/;
const STORED = /^taku-media:\/\/(crop|cache)\/([a-f0-9]{64})$/;
const APP_ICON = /^taku-media:\/\/app-icon\/(.+)$/;
/** What cardImageUri itself returns for a handle, so resolving an already resolved image keeps it. */
const RESOLVED = /^content:\/\/org\.agentos\.assistant\.agent-gateway\/(?:sent\/[A-Za-z0-9-]{1,64}(?:\?size=thumb)?|media\/(?:crop|cache)\/[a-f0-9]{64}|app-icon\/[A-Za-z][A-Za-z0-9_]{0,63}(?:\.[A-Za-z0-9_]{1,64}){1,8})$/;

let galleryBase: string | null = null;
/**
 * Web gallery only: also show images under [base] (its own sample files, served over the dev
 * server's http). Never set on the phone, where a card holds only what the broker admits.
 */
export function setGalleryImageBase(base: string | null): void { galleryBase = base; }

/** What an image widget loads for [ref]: a gateway content URI, the https URL or asset itself, or '' for none. */
export function cardImageUri(ref: unknown): string {
  if (typeof ref !== 'string' || !ref) return '';
  if (RESOLVED.test(ref)) return ref;
  if (galleryBase && ref.startsWith(galleryBase) && !ref.includes('..')) return ref;
  if (ref.length > 500 || !IMAGE_PATTERN.test(ref)) return '';
  const sent = SENT.exec(ref);
  if (sent) return sentImageUri(sent[1], false);
  const stored = STORED.exec(ref);
  if (stored) return cardMediaUri(stored[1] as 'crop' | 'cache', stored[2]);
  const app = APP_ICON.exec(ref);
  return app ? appIconUri(app[1]) : ref;
}
