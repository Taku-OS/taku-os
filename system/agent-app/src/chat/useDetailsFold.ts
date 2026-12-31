/**
 * The taku_service card's Details on screen: an RN Animated opacity on the native driver, which the
 * chevron turns with. This is the one place the card reads Remove animations. Nothing here holds
 * the chat list or Confirm, so a card that leaves mid-fade leaves nothing behind.
 */
import {useEffect, useReducer, useState} from 'react';
import {Animated} from 'react-native';
import {useReducedMotion} from '../hooks/useReducedMotion';
import {detailsFade, FOLDED, reduceDetailsFold} from './detailsFold';

export function useDetailsFold() {
  const still = useReducedMotion();
  const [{open, laidOut}, dispatch] = useReducer(reduceDetailsFold, FOLDED);
  const [{opacity, chevron}] = useState(() => {
    const value = new Animated.Value(0);
    return {opacity: value, chevron: {transform: [{rotate: value.interpolate({inputRange: [0, 1], outputRange: ['-90deg', '0deg']})}]}};
  });
  useEffect(() => {
    const fade = detailsFade({open, laidOut}, still);
    if (!fade) return;
    if (fade.ms === 0) {
      opacity.setValue(fade.to);
      if (fade.to === 0) dispatch({type: 'fadedOut'});
      return;
    }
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
