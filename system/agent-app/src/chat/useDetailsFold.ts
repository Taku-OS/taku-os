/**
 * The taku_service card's Details on screen: an RN Animated opacity on the native driver, which the
 * chevron turns with. Opening asks the chat list to show the card that grew (AgentChatScreen moves
 * it once, when the list's content takes the new height). Nothing here holds the list or Confirm,
 * so a card that leaves mid-fade leaves nothing behind.
 */
import {useEffect, useReducer, useRef, useState, type ComponentRef, type RefObject} from 'react';
import {Animated, type View} from 'react-native';
import {useReducedMotion} from '../steward/Motion';
import {detailsFade, FOLDED, reduceDetailsFold} from './detailsFold';

type ViewHandle = ComponentRef<typeof View>;

/** A card that just grew in place: the card, and the row that grew it. */
export interface GrownCard {
  card: RefObject<ViewHandle | null>;
  row: RefObject<ViewHandle | null>;
}

export function useDetailsFold(onGrow: (grown: GrownCard) => void) {
  const still = useReducedMotion();
  const [{open, laidOut}, dispatch] = useReducer(reduceDetailsFold, FOLDED);
  const [{opacity, chevron}] = useState(() => {
    const value = new Animated.Value(0);
    return {opacity: value, chevron: {transform: [{rotate: value.interpolate({inputRange: [0, 1], outputRange: ['-90deg', '0deg']})}]}};
  });
  const card = useRef<ViewHandle>(null), row = useRef<ViewHandle>(null);
  useEffect(() => {
    const fade = detailsFade({open, laidOut}, still);
    if (!fade) return;
    const timing = Animated.timing(opacity, {toValue: fade.to, duration: fade.ms, useNativeDriver: true});
    timing.start(({finished}) => { if (finished && fade.to === 0) dispatch({type: 'fadedOut'}); });
    return () => timing.stop();
  }, [open, laidOut, still, opacity]);
  const toggle = () => {
    if (!laidOut) onGrow({card, row});
    // With no fade the details and the chevron land in the same frame as the layout.
    if (still) opacity.setValue(open ? 0 : 1);
    dispatch({type: 'toggle', still});
  };
  return {open, laidOut, toggle, card, row, opacity, chevron};
}
