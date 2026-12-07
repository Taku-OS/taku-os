/**
 * Height motion for the Panel without LayoutAnimation (which snaps instead of animating inside
 * Android's nested scroll views): [AutoHeight] tweens its own height to whatever its content lays
 * out to, folds away when it leaves and grows in when it appears, while the content itself only
 * fades on the native driver. Rows keep their gestures: nothing here takes a touch. With the
 * system's Remove animations on, everything lands at once.
 */
import React, {useCallback, useEffect, useLayoutEffect, useRef, useState, useSyncExternalStore} from 'react';
import {AccessibilityInfo, Animated, Easing, type LayoutChangeEvent, type StyleProp, type ViewStyle} from 'react-native';
import {Icon} from './icons';
import {departures, liveDepartures, playMotion, withLeaving, MOTION, type Leaving, type Shown} from './motionPlan.ts';

const CURVE = Easing.bezier(0.2, 0.8, 0.2, 1);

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

/**
 * [appear]: grows from nothing when mounted (read once). [leaving]: folds to nothing, then
 * [onLeft]. [animateChanges]: also tween when the content changes size (an accordion row); off,
 * it follows its content between appearing and leaving (a section around rows that animate).
 * A new [changeKey] clips from the very frame the content changes, so nothing spills over.
 */
export function AutoHeight({children, appear = false, leaving = false, onLeft, animateChanges = true, changeKey, style}: {
  children: React.ReactNode; appear?: boolean; leaving?: boolean; onLeft?: () => void; animateChanges?: boolean;
  changeKey?: string | number | boolean; style?: StyleProp<ViewStyle>;
}) {
  const [height] = useState(() => new Animated.Value(0));
  const [fade] = useState(() => new Animated.Value(appear ? 0 : 1));
  const [appears] = useState(appear);
  const [fixed, setFixed] = useState(appear);
  const [clip, setClip] = useState(appear);
  const [lastKey, setLastKey] = useState(changeKey);
  const reduced = useReducedMotion();
  if (changeKey !== lastKey) {
    setLastKey(changeKey);
    if (fixed) setClip(true);
  }
  const natural = useRef(-1);
  const running = useRef<(() => void) | null>(null);
  const live = useRef({leaving, onLeft, animateChanges, reduced});
  useLayoutEffect(() => { live.current = {leaving, onLeft, animateChanges, reduced}; });
  useEffect(() => () => {
    running.current?.();
    fade.stopAnimation();
  }, [fade]);

  const tween = useCallback((to: number, planned: number, done: () => void, opacity = 1) => {
    const duration = live.current.reduced ? 0 : planned;
    playMotion(running, Animated.timing(height, {toValue: to, duration, easing: CURVE, useNativeDriver: false}), duration, () => {
      height.setValue(to);
      fade.setValue(opacity);
      done();
    });
  }, [fade, height]);
  const settle = useCallback(() => {
    if (live.current.leaving) return;
    setClip(false);
    setFixed(false);
  }, []);

  const onLayout = (e: LayoutChangeEvent) => {
    const next = e.nativeEvent.layout.height;
    if (next <= 0 && natural.current < 0 && appears) return;
    const before = natural.current;
    natural.current = next;
    if (live.current.leaving) return;
    if (before < 0) {
      if (appears) {
        Animated.timing(fade, {toValue: 1, duration: reduced ? 0 : MOTION.enter, easing: CURVE, useNativeDriver: true}).start();
        tween(next, MOTION.enter, settle);
      } else {
        height.setValue(next);
      }
      return;
    }
    if (!live.current.animateChanges) {
      if (!running.current) height.setValue(next);
      return;
    }
    if (Math.abs(before - next) < 0.5) {
      if (!running.current) {
        setClip(false);
        setFixed(false);
      }
      return;
    }
    if (!running.current) height.setValue(before);
    setFixed(true);
    setClip(true);
    tween(next, MOTION.move, settle);
  };

  const wasLeaving = useRef(false);
  useLayoutEffect(() => {
    if (leaving === wasLeaving.current) return;
    wasLeaving.current = leaving;
    if (leaving) {
      if (natural.current <= 0) {
        running.current?.();
        height.setValue(0);
        fade.setValue(0);
        live.current.onLeft?.();
        return;
      }
      // Mid-tween it folds from where it stands; otherwise from its laid-out height.
      if (!running.current) height.setValue(natural.current);
      setFixed(true);
      setClip(true);
      Animated.timing(fade, {toValue: 0, duration: live.current.reduced ? 0 : MOTION.fade, useNativeDriver: true}).start();
      tween(0, MOTION.leave, () => live.current.onLeft?.(), 0);
    } else if (natural.current > 0) {
      setFixed(true);
      setClip(true);
      Animated.timing(fade, {toValue: 1, duration: live.current.reduced ? 0 : MOTION.enter, useNativeDriver: true}).start();
      tween(natural.current, MOTION.enter, settle);
    } else {
      fade.setValue(1);
      settle();
    }
  }, [leaving, fade, height, tween, settle]);

  const constrained = fixed || leaving;
  return <Animated.View pointerEvents={leaving ? 'none' : 'auto'}
    style={[style, constrained && {height}, (clip || leaving) && {overflow: 'hidden'}]}>
    <Animated.View
      collapsable={false}
      onLayout={onLayout}
      style={[
        {opacity: fade},
        constrained && {position: 'absolute', top: 0, left: 0, right: 0},
      ]}
    >{children}</Animated.View>
  </Animated.View>;
}

export interface ShownRow<T> extends Shown<T> {
  /** Arrived after the list was first shown, so it grows in. */
  entering: boolean;
}

/**
 * [items] plus the rows that just left, kept in place (marked leaving) until [left] is called for
 * them, so a session moving between zones folds out of one while it grows into the other.
 */
export function useLeavingList<T>(items: T[], keyOf: (item: T) => string): [ShownRow<T>[], (key: string) => void] {
  const keys = items.map(keyOf).join('\n');
  const [seen, setSeen] = useState({keys, items});
  const [leaving, setLeaving] = useState<Leaving<T>[]>([]);
  const [fresh, setFresh] = useState<ReadonlySet<string>>(() => new Set());
  if (keys !== seen.keys) {
    const before = new Set(seen.keys ? seen.keys.split('\n') : []);
    // Only grow rows in once the list has already hydrated; initial empty -> populated renders at full height.
    setFresh(before.size > 0 ? new Set(items.map(keyOf).filter(key => !before.has(key))) : new Set());
    setLeaving(current => departures(seen.items, items, keyOf, current));
    setSeen({keys, items});
  }
  useEffect(() => {
    if (!leaving.length) return;
    const deadline = Math.min(...leaving.map(entry => entry.expiresAt));
    const timer = setTimeout(() => {
      setLeaving(current => liveDepartures(current, Math.max(deadline, Date.now())));
    }, Math.max(0, deadline - Date.now()));
    return () => clearTimeout(timer);
  }, [leaving]);
  const left = useCallback((key: string) => setLeaving(current => current.filter(entry => entry.key !== key)), []);
  return [withLeaving(items, leaving, keyOf).map(row => ({...row, entering: !row.leaving && fresh.has(row.key)})), left];
}

/** Content that fades in on the native driver when it mounts (an accordion's opened card). */
export function FadeIn({children, duration = MOTION.enter, style}: {children: React.ReactNode; duration?: number; style?: StyleProp<ViewStyle>}) {
  const [show] = useState(() => new Animated.Value(0));
  const reduced = useReducedMotion();
  useEffect(() => {
    Animated.timing(show, {toValue: 1, duration: reduced ? 0 : duration, easing: CURVE, useNativeDriver: true}).start();
  }, [show, duration, reduced]);
  return <Animated.View style={[style, {opacity: show}]}>{children}</Animated.View>;
}

/** A drawer's chevron: points down shut, turns half a turn open, on the drawer's own curve. */
export function Chevron({open, color, size = 16}: {open: boolean; color: string; size?: number}) {
  const [turn] = useState(() => new Animated.Value(open ? 1 : 0));
  const reduced = useReducedMotion();
  useEffect(() => {
    Animated.timing(turn, {toValue: open ? 1 : 0, duration: reduced ? 0 : 300, easing: CURVE, useNativeDriver: true}).start();
  }, [open, turn, reduced]);
  return <Animated.View style={{transform: [{rotate: turn.interpolate({inputRange: [0, 1], outputRange: ['0deg', '180deg']})}]}}>
    <Icon name="chevronDown" size={size} color={color} strokeWidth={2}/>
  </Animated.View>;
}
