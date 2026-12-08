/**
 * The one reading of a card's image references, for presets and composed widgets alike. A card
 * holds what the broker admits (UiCardRequest IMAGE_PATTERN, presets.ts IMAGE_PATTERN): an https
 * URL, a bundled `asset:feed/…` file, or a `taku-media://` handle the agent gateway serves. Anything
 * else is no image, so the widget shows its designed placeholder instead of an empty frame.
 */

/** An image already sent in a conversation (its stored file ID): a thumbnail, or the image to view. */
export const sentImageUri = (fileId: string, thumb: boolean): string =>
  `content://org.agentos.assistant.agent-gateway/sent/${encodeURIComponent(fileId)}${thumb ? '?size=thumb' : ''}`;

/** A card image the agent cropped from its screen or fetched for a public entity (broker CardMedia). */
export const cardMediaUri = (kind: 'crop' | 'cache', hash: string): string =>
  `content://org.agentos.assistant.agent-gateway/media/${kind}/${hash}`;

/** The icon of an app installed on the phone, drawn by the system gateway (a card's brand or app logo). */
export const appIconUri = (packageName: string): string =>
  `content://org.agentos.assistant.agent-gateway/app-icon/${encodeURIComponent(packageName)}`;

const SENT = /^taku-media:\/\/attachment\/([A-Za-z0-9-]{1,64})$/;
const STORED = /^taku-media:\/\/(crop|cache)\/([a-f0-9]{64})$/;
const APP_ICON = /^taku-media:\/\/app-icon\/([A-Za-z][A-Za-z0-9_]{0,63}(?:\.[A-Za-z0-9_]{1,64}){1,8})$/;
const DIRECT = /^(https:\/\/\S+|asset:feed\/(?!.*\.\.)[A-Za-z0-9._/-]+)$/;

/** What an image widget loads for [ref]: a gateway content URI, the https URL or asset itself, or '' for none. */
export function cardImageUri(ref: unknown): string {
  if (typeof ref !== 'string' || !ref) return '';
  const sent = SENT.exec(ref);
  if (sent) return sentImageUri(sent[1], false);
  const stored = STORED.exec(ref);
  if (stored) return cardMediaUri(stored[1] as 'crop' | 'cache', stored[2]);
  const app = APP_ICON.exec(ref);
  if (app) return appIconUri(app[1]);
  return DIRECT.test(ref) ? ref : '';
}
