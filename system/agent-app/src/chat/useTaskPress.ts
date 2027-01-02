import {useRef} from 'react';
import type {GestureResponderEvent} from 'react-native';

/** How long a finger rests on a Task until its menu opens. */
const LONG_PRESS_MS = 500;
/** How far that finger may stray (pt) before React Native's Pressability gives up on the long press. */
const LONG_PRESS_SLOP = 10;

/** The finger Pressability follows. */
const fingerOf = ({nativeEvent}: GestureResponderEvent) => nativeEvent.touches?.[0] ?? nativeEvent;

// The sidebar row and both Task cards must agree on taps, cancelled holds and late releases.
export function useTaskPress(onLongPress: () => void, onTap?: () => void) {
  const touch = useRef({at: 0, x: 0, y: 0, movedAt: 0, strayed: false});
  return {
    delayLongPress: LONG_PRESS_MS,
    onLongPress,
    onPressIn: (event: GestureResponderEvent) => {
      const {timestamp} = event.nativeEvent;
      // A finger that left the card and came back presses in again, on the very move that brought it back.
      if (timestamp === touch.current.movedAt) return;
      const {pageX, pageY} = fingerOf(event);
      touch.current = {at: timestamp, x: pageX, y: pageY, movedAt: 0, strayed: false};
    },
    onPressMove: (event: GestureResponderEvent) => {
      const {pageX, pageY} = fingerOf(event), {x, y} = touch.current;
      touch.current.movedAt = event.nativeEvent.timestamp;
      if (Math.hypot(pageX - x, pageY - y) > LONG_PRESS_SLOP) touch.current.strayed = true;
    },
    // React Native counts a long press from when JavaScript hears of the touch: while that is late, the release of one
    // arrives as a tap. A finger that strayed gave up its long press, so its release is a tap however long it was down.
    // TalkBack's click has no timestamp and stays one.
    onPress: ({nativeEvent}: GestureResponderEvent) => {
      const {at, strayed} = touch.current;
      if (!strayed && nativeEvent.timestamp - at >= LONG_PRESS_MS) onLongPress(); else onTap?.();
    },
  };
}
