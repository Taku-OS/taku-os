/**
 * The taku_service card's Details fold on the UI thread. The details lay out once, at full height,
 * inside a clip whose height is their height × progress; the same progress turns the chevron and,
 * in the same frame, scrolls the chat list along a path planned at the tap. The JS thread only
 * starts a motion and hears when it rests, so a busy conversation cannot make the card lag.
 */
import {useEffect, useLayoutEffect, useReducer, useRef} from 'react';
import type {FlatList, LayoutChangeEvent, View} from 'react-native';
import {Easing, measure, ReduceMotion, scrollTo, useAnimatedReaction, useAnimatedRef, useAnimatedStyle, useSharedValue, withDelay, withTiming,
  type AnimatedRef, type SharedValue} from 'react-native-reanimated';
import {scheduleOnRN, scheduleOnUI} from 'react-native-worklets';
import type {ChatMessageBlock} from '../model/chatPresentation';
import {useReducedMotion} from '../steward/Motion';
import {confirmPress, FOLD, FOLDED, foldDuration, foldPath, openPath, reduceFold, restingDistance, type ListPath, type RestingReach} from './cardMotion';

/** The chat list, as a card that changes its height moves it (AgentChatScreen). */
export interface ChatListFollow {
  list: AnimatedRef<FlatList<ChatMessageBlock>>;
  offset: SharedValue<number>;
  /** Cleared when a finger takes the list mid-motion: the card stops moving it. */
  following: SharedValue<boolean>;
  /** The band where rows read, in the list's coordinates: under the title row, above the composer. */
  visibleTop: number;
  visibleBottom: number;
  /**
   * A motion starts on a card whose details are [detailsHeight] tall and now [open]: hold room under
   * the content so no frame clamps the list, and say how far the content reaches once it rests.
   */
  begin(detailsHeight: number, open: boolean): RestingReach;
  /** The card rests with the list [distance] from its end; measured from the list when the UI thread never said. */
  rest(distance?: number): void;
  /** The card left before it rested: its room goes, and the list is the conversation's again. */
  leave(): void;
}

const CURVE = Easing.bezier(...FOLD.ease);
/**
 * useReducedMotion picks the motion (the fold, or landing at once behind a 150 ms fade). Reanimated
 * reads Remove animations only at startup and would otherwise finish these timings at once itself.
 */
const AS_PLANNED = ReduceMotion.Never;
/** The settle comes from the animation; this is the watchdog if a paused UI thread never reports it. */
const SETTLE_GRACE_MS = 180;

export function useDetailsFold(follow: ChatListFollow) {
  const reduced = useReducedMotion();
  const [state, dispatch] = useReducer(reduceFold, FOLDED);
  const progress = useSharedValue(0), fade = useSharedValue(0), height = useSharedValue(0);
  const path = useSharedValue<ListPath>({base: 0, span: 0});
  const reach = useSharedValue<RestingReach>({open: 0, folded: 0});
  const card = useAnimatedRef<View>(), trigger = useAnimatedRef<View>();
  const {list, offset, following} = follow;
  const live = useRef({follow, reduced});
  useLayoutEffect(() => { live.current = {follow, reduced}; });
  const measured = useRef(0);
  const inFlight = useRef<number | null>(null);
  const watchdog = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const start = useRef<{open: boolean; reach: RestingReach | null} | null>(null);

  useAnimatedReaction(() => progress.value, (now, previous) => {
    if (previous === null || !following.value) return;
    scrollTo(list, 0, path.value.base + path.value.span * now, false);
  });

  const toggle = () => {
    // A tap at rest plans the list's path; a tap mid-motion retraces the same path.
    const fresh = state.motion === null;
    start.current = {open: !state.open, reach: fresh ? follow.begin(measured.current, state.open) : null};
    dispatch({type: 'toggle'});
  };

  // After the commit that holds the list's room, so the first frame already has it.
  useLayoutEffect(() => {
    const motion = state.motion, run = start.current;
    if (motion === null || !run) return;
    start.current = null;
    inFlight.current = motion;
    const {follow: {visibleTop, visibleBottom}, reduced: still} = live.current;
    const target = run.open ? 1 : 0, fresh = run.reach;
    const settle = (distance?: number) => {
      if (inFlight.current !== motion) return;
      inFlight.current = null;
      clearTimeout(watchdog.current);
      live.current.follow.rest(distance);
      dispatch({type: 'settled', motion});
    };
    clearTimeout(watchdog.current);
    watchdog.current = setTimeout(settle, (still ? FOLD.reducedFadeMs : run.open ? FOLD.openMs : FOLD.closeMs) + SETTLE_GRACE_MS);
    scheduleOnUI(() => {
      'worklet';
      if (fresh) {
        reach.value = fresh;
        const box = measure(list), cardBox = measure(card), triggerBox = measure(trigger);
        following.value = box !== null && cardBox !== null && triggerBox !== null;
        if (box && cardBox && triggerBox) {
          path.value = target === 1
            ? openPath({offset: offset.value, cardBottom: cardBox.pageY + cardBox.height - box.pageY,
              triggerTop: triggerBox.pageY - box.pageY, detailsHeight: height.value, visibleTop, visibleBottom, reach: fresh})
            : foldPath(offset.value, fresh);
        }
      }
      // The motion rests in this one UI callback: the card at its height and the list at its end of
      // the path land in the same frame, and only then is the list the user's again. Mappers, the
      // reaction above among them, run only after this callback has turned following off.
      const rest = (finished?: boolean) => {
        'worklet';
        if (!finished) return;
        progress.value = target;
        const at = following.value ? path.value.base + path.value.span * target : offset.value;
        if (following.value) scrollTo(list, 0, at, false);
        following.value = false;
        scheduleOnRN(settle, restingDistance(reach.value, target === 1, at));
      };
      if (still) {
        // The card and the list land at once: before the details fade in, after they fade out (in rest).
        if (target === 1) progress.value = 1;
        fade.value = withTiming(target, {duration: FOLD.reducedFadeMs, reduceMotion: AS_PLANNED}, rest);
        return;
      }
      const duration = foldDuration(progress.value, target);
      progress.value = withTiming(target, {duration, easing: CURVE, reduceMotion: AS_PLANNED}, rest);
      fade.value = target === 1
        ? withDelay(duration * FOLD.fadeInFrom, withTiming(1, {duration: duration * (1 - FOLD.fadeInFrom), reduceMotion: AS_PLANNED}), AS_PLANNED)
        : withTiming(0, {duration: duration * FOLD.fadeOutBy, reduceMotion: AS_PLANNED});
    });
  }, [state.motion, card, trigger, list, offset, following, path, reach, progress, fade, height]);

  // A card answered, cancelled or switched away mid-motion: its animations stop with it (useSharedValue),
  // so it never rests, and it stops moving the list here.
  useEffect(() => () => {
    if (inFlight.current === null) return;
    inFlight.current = null;
    clearTimeout(watchdog.current);
    live.current.follow.following.set(false);
    live.current.follow.leave();
  }, []);

  const clip = useAnimatedStyle(() => ({height: height.value * progress.value}));
  const details = useAnimatedStyle(() => ({opacity: fade.value}));
  const chevron = useAnimatedStyle(() => ({transform: [{rotate: `${-90 + 90 * progress.value}deg`}]}));
  const onDetailsLayout = (event: LayoutChangeEvent) => {
    measured.current = event.nativeEvent.layout.height;
    height.set(measured.current);
  };
  const confirmProps = (busy: boolean, confirm: () => void) => confirmPress(state, busy, confirm);
  return {open: state.open, confirmProps, toggle, card, trigger, clip, details, chevron, onDetailsLayout};
}
