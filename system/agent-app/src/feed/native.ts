/** Typed access to the `TakuHome` native module (modules/taku-home); absent on web and in tests. */
import {requireOptionalNativeModule} from 'expo';

type TakuHomeModule = {
  beginFeedGeneration(attemptId: string): boolean;
  completeFeedGeneration(attemptId: string, receiptJson: string): boolean;
};

const nativeModule = requireOptionalNativeModule<TakuHomeModule>('TakuHome');

export const hasTakuHome = (): boolean => nativeModule != null;

export function beginFeedGeneration(attemptId: string): boolean {
  return nativeModule?.beginFeedGeneration(attemptId) ?? false;
}

export function completeFeedGeneration(attemptId: string, receiptJson: string): boolean {
  return nativeModule?.completeFeedGeneration(attemptId, receiptJson) ?? false;
}
