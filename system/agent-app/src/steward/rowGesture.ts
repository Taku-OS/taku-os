import type {GestureResponderEvent, PanResponderCallbacks} from 'react-native';
import {swipeClaims, swipeRelease} from './presentation.ts';

interface RowDrag {
  enabled: () => boolean;
  offset: () => number;
  grab: () => number;
  move: (offset: number) => void;
  finish: (destination: ReturnType<typeof swipeRelease>) => void;
}

export function rowPanHandlers(row: RowDrag): PanResponderCallbacks {
  let downX = 0;
  let downY = 0;
  let base = 0;
  // PanResponder resets dx at grant. Window coordinates keep the distance that won the gesture.
  const offsetAt = (event: GestureResponderEvent) => base + event.nativeEvent.pageX - downX;
  return {
    onStartShouldSetPanResponderCapture: event => {
      downX = event.nativeEvent.pageX;
      downY = event.nativeEvent.pageY;
      return false;
    },
    onMoveShouldSetPanResponderCapture: event => row.enabled() &&
      swipeClaims(event.nativeEvent.pageX - downX, event.nativeEvent.pageY - downY, row.offset()),
    onPanResponderGrant: event => {
      base = row.grab();
      row.move(offsetAt(event));
    },
    onPanResponderMove: event => row.move(offsetAt(event)),
    onPanResponderRelease: event => row.finish(swipeRelease(offsetAt(event))),
    onPanResponderTerminationRequest: () => false,
    onPanResponderTerminate: () => row.finish('close'),
  };
}
