/**
 * The taku_service card's Details on screen: an RN Animated opacity on the native driver, which the
 * chevron turns with. [onResize] runs in the commit where the details take or give up their room in
 * the card: the layout is already final there and the chat list's own resize events have not
 * arrived yet, so the list takes its mode from that layout and never moves for the card. Nothing
 * here holds the list or Confirm, so a card that leaves mid-fade leaves nothing behind.
 */
import {useEffect, useLayoutEffect, useReducer, useRef, useState} from 'react';
import {Animated} from 'react-native';
import {useReducedMotion} from '../steward/Motion';
import {detailsFade, FOLDED, reduceDetailsFold} from './detailsFold';

export function useDetailsFold(onResize: () => void) {
  const still = useReducedMotion();
  const [{open, laidOut}, dispatch] = useReducer(reduceDetailsFold, FOLDED);
  const [{opacity, chevron}] = useState(() => {
    const value = new Animated.Value(0);
    return {opacity: value, chevron: {transform: [{rotate: value.interpolate({inputRange: [0, 1], outputRange: ['-90deg', '0deg']})}]}};
  });
  const committedLaidOut = useRef(laidOut);
  useLayoutEffect(() => {
    if (committedLaidOut.current === laidOut) return;
    committedLaidOut.current = laidOut;
    onResize();
  }, [laidOut, onResize]);
  useEffect(() => {
    const fade = detailsFade({open, laidOut}, still);
    if (!fade) return;
    const timing = Animated.timing(opacity, {toValue: fade.to, duration: fade.ms, useNativeDriver: true});
    timing.start(({finished}) => { if (finished && fade.to === 0) dispatch({type: 'fadedOut'}); });
    return () => timing.stop();
  }, [open, laidOut, still, opacity]);
  const toggle = () => {
    // With no fade the details and the chevron land in the same frame as the layout.
    if (still) opacity.setValue(open ? 0 : 1);
    dispatch({type: 'toggle', still});
  };
  return {open, laidOut, toggle, opacity, chevron};
}
