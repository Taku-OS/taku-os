/**
 * Photos in cards (Settings › Models › AI access, under Interactive cards): `Settings.Secure` `taku_card_image_fetch`,
 * owned by the native CardImageFetch store so the GUI and Agents (`settings get|put secure
 * taku_card_image_fetch`) share one value. On by default; `0` is off.
 */
import {requireOptionalNativeModule} from 'expo';

type FetchModule = {cardImageFetch(): boolean; setCardImageFetch(enabled: boolean): string};
const nativeModule = requireOptionalNativeModule<FetchModule>('TakuAgent');

export function readCardImageFetch(): boolean {
  try { return nativeModule ? nativeModule.cardImageFetch() !== false : true; } catch { return true; }
}

/** Saves [enabled]; answers the stored value, or null when it could not be saved. */
export function saveCardImageFetch(enabled: boolean): boolean | null {
  if (!nativeModule) return null;
  try {
    const result: unknown = JSON.parse(nativeModule.setCardImageFetch(enabled));
    if (typeof result !== 'object' || result === null || (result as {ok?: unknown}).ok !== true) return null;
    return (result as {enabled?: unknown}).enabled !== false;
  } catch { return null; }
}
