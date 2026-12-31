/** Resolves `asset:feed/<path>` references for React Native (APK assets) or the web gallery. */
import {IMAGE_REFERENCE} from './imageReference';

let webBase: string | null = null;
/** Web/gallery only: serve `asset:feed/<path>` from `<base>/<path>`. */
export function setFeedAssetBase(base: string | null): void { webBase = base ? base.replace(/\/$/, '') : null; }

const PREFIX = 'asset:feed/';
const assetPath = (ref: string): string | null => ref.startsWith(PREFIX) && !ref.includes('..') ? ref.slice(PREFIX.length) : null;

export function imageUri(ref: string): string | null {
  if (!IMAGE_REFERENCE.test(ref)) return null;
  const path = assetPath(ref);
  if (path) return webBase ? `${webBase}/${path}` : `asset:/feed/${path}`;
  return ref;
}
