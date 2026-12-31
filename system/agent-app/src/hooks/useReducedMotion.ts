import {useSyncExternalStore} from 'react';
import {AccessibilityInfo} from 'react-native';

let reduceMotion = false;
let watchingMotion = false;
const motionListeners = new Set<() => void>();
function setReduceMotion(value: boolean) {
  if (value === reduceMotion) return;
  reduceMotion = value;
  motionListeners.forEach(listener => listener());
}
function subscribeReduceMotion(listener: () => void) {
  if (!watchingMotion) {
    watchingMotion = true;
    void AccessibilityInfo.isReduceMotionEnabled().then(setReduceMotion).catch(() => {});
    AccessibilityInfo.addEventListener('reduceMotionChanged', setReduceMotion);
  }
  motionListeners.add(listener);
  return () => { motionListeners.delete(listener); };
}

/** The system's Remove animations setting, shared by every surface that moves. */
export function useReducedMotion(): boolean {
  return useSyncExternalStore(subscribeReduceMotion, () => reduceMotion);
}
