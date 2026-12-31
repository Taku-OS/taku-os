/** Taku Home's word that the Panel directory changed; the directory itself is read through client.ts. */
import {requireOptionalNativeModule} from 'expo';

type Subscription = {remove(): void};
type TakuHomePanelModule = {
  addListener(event: 'onPanelsChanged', listener: (event: {listRevision: number}) => void): Subscription;
};

const nativeModule = requireOptionalNativeModule<TakuHomePanelModule>('TakuHome');

/** Fires after any committed directory change, cross-process included. An invalidation, not a delta. */
export const onPanelsChanged = (listener: () => void): Subscription =>
  nativeModule?.addListener('onPanelsChanged', () => listener()) ?? {remove() {}};
