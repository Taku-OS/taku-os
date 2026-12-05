import React, {useEffect, useState} from 'react';
import {Animated, Easing, StyleSheet, View} from 'react-native';
import {ChromeIcon} from './ChromeIcon';
import {chatColors, themedStyles} from './chatTheme';
import {useMotionAllowed} from './useMotionAllowed';
import {WorkingDots} from './WorkingDots';

/**
 * What the main conversation is doing, as Taku Bot shows it at the top of the sidebar:
 * - `working`: a turn is running (0-0 1725:3040): the eyes look down at the work, a dark badge
 *   carries the nine-dot loader;
 * - `message`: a reply the user has not read yet (0-1 1725:2951): the eyes look up toward the
 *   orange chat badge;
 * - `idle`: nothing to report: the same upward gaze as 0-1, without a badge.
 */
export type TakuBotState = 'idle' | 'working' | 'message';

/** Eye offset from the face's centre (dp): down at the work (0-0), else up and right (0-1 Eyes 1725:2952). */
const LOOKING_UP = {x: 11, y: -8};
const GAZE: Record<TakuBotState, {x: number; y: number}> = {
  idle: LOOKING_UP,
  working: {x: -10, y: 2},
  message: LOOKING_UP,
};

/**
 * The Taku Bot face (Figma 1725:3040), 80 dp unless [size] scales it whole; its eyes glide to the new
 * gaze when the state changes. [badge] off drops the working / message disc (the chat's title row).
 */
export function TakuBotAvatar({state, size = 80, badge = true}: {state: TakuBotState; size?: number; badge?: boolean}) {
  const moving = useMotionAllowed();
  const [gaze] = useState(() => new Animated.ValueXY(GAZE[state]));
  useEffect(() => {
    const to = GAZE[state];
    if (!moving) { gaze.setValue(to); return; }
    const glide = Animated.timing(gaze, {toValue: to, duration: 240, easing: Easing.out(Easing.cubic), useNativeDriver: true});
    glide.start();
    return () => glide.stop();
  }, [gaze, state, moving]);
  const face = <View style={styles.face}>
    <Animated.View style={[styles.eyes, {transform: gaze.getTranslateTransform()}]}>
      <View style={styles.eye}/>
      <View style={styles.eye}/>
    </Animated.View>
    {badge && state !== 'idle' && <View testID={`taku-bot-${state}`} style={[styles.badge, state === 'working' ? styles.working : styles.message]}>
      {state === 'working' ? <WorkingDots size={12} color="#FFFFFF"/> : <ChromeIcon name="botMessage" size={12} color="#FFFFFF"/>}
    </View>}
  </View>;
  if (size === 80) return face;
  // Smaller faces are the same drawing scaled, so corners, eyes and gaze keep their proportions.
  return <View style={{width: size, height: size}}>
    <View style={{transform: [{scale: size / 80}], transformOrigin: 'top left'}}>{face}</View>
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  face: {width: 80, height: 80, borderRadius: 24, backgroundColor: chatColors.botFace, alignItems: 'center', justifyContent: 'center'},
  eyes: {flexDirection: 'row', gap: 8},
  eye: {width: 10, height: 24, borderRadius: 5, backgroundColor: chatColors.botInk},
  // 0-1 1725:2955 / 0-0 1725:3044: a 24 dp disc at (58, 58) whose 4 dp Content/800 ring is drawn
  // OUTSIDE it (strokeAlign OUTSIDE), so the badge is 32 dp across from (54, 54) and runs 6 dp past
  // the face's corner. A React Native border is drawn inside the box, hence the 32 dp box (issue #131 V04:
  // a 24 dp box left only a 16 dp disc).
  badge: {position: 'absolute', left: 54, top: 54, width: 32, height: 32, borderRadius: 16, borderWidth: 4,
    borderColor: chatColors.botRing, alignItems: 'center', justifyContent: 'center', overflow: 'hidden'},
  working: {backgroundColor: chatColors.botInk},
  message: {backgroundColor: chatColors.brand},
}));
