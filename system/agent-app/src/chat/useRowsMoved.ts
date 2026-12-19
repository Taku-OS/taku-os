import {useCallback, useLayoutEffect, useRef} from 'react';
import type {Animated} from 'react-native';

/**
 * When the conversation's rows last moved on screen, for Confirm's hold (confirmPressedIn). Every
 * move calls [markMoved]: any scroll, a resize of the list or of its content, a card's own layout
 * or its Details, the conversation coming back from an overlay. It reads performance.now(), the
 * clock a touch's nativeEvent.timestamp is on.
 *
 * [covered]: an overlay (the sidebar) is over the conversation; [drawer] is its slide. However the
 * overlay went (its slide out on the native driver, an outside open, a route away), the rows have
 * just moved with no scroll or layout of the list's own, and they take touches again from the
 * commit that uncovers them: Confirm's hold starts there. A layout effect stamps it before any
 * touch handler runs.
 */
export function useRowsMoved(covered: boolean, drawer: Animated.Value) {
  const movedAt = useRef(0);
  const markMoved = useCallback(() => { movedAt.current = performance.now(); }, []);
  useLayoutEffect(() => {
    if (covered) return;
    drawer.setValue(0);
    markMoved();
  }, [covered, drawer, markMoved]);
  return {movedAt, markMoved};
}
