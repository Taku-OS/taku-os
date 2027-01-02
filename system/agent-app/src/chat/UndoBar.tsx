import React, {useEffect, useState} from 'react';
import {Animated, Easing, StyleSheet} from 'react-native';
import {Toast} from '../design-system';
import {blur} from '../../../design-system/generated/tokens';
import {chatMotion} from './chatTheme';
import type {GlassRect} from './renderStability';
import {LEAVE_MS} from './listMotion';

export const UNDO_FADE_MS = 160;
const RISE_MS = 200, RISE = 8;

/** The pill over the sidebar's search field that says a Task was archived and takes it back; [bottom] is its place (dp). */
export function UndoBar({visible, message, undo, bottom, motion, onUndo, onCover}: {
  visible: boolean; message: string; undo: string; bottom: number; motion: boolean; onUndo: () => void;
  /** Where it lies while it is up, to be blurred under it; null once it goes. */
  onCover: (place: GlassRect | null) => void;
}) {
  const [shown] = useState(() => new Animated.Value(0));
  const [lift] = useState(() => new Animated.Value(RISE));
  const [mounted, setMounted] = useState(visible);
  const [up, setUp] = useState(false);
  const [place, setPlace] = useState<GlassRect | null>(null);
  if (visible && !mounted) setMounted(true);
  if (!visible && up) setUp(false);
  useEffect(() => {
    if (!visible) return;
    // The archived row may be leaving from right where the pill comes up.
    const timer = setTimeout(() => setUp(true), LEAVE_MS);
    return () => clearTimeout(timer);
  }, [visible]);
  useEffect(() => onCover(up ? place : null), [up, place, onCover]);
  useEffect(() => {
    Animated.parallel([
      Animated.timing(shown, {toValue: up ? 1 : 0, duration: UNDO_FADE_MS, easing: Easing.bezier(...chatMotion.fadeEase), useNativeDriver: true}),
      Animated.timing(lift, {toValue: up ? 0 : RISE, duration: RISE_MS, easing: Easing.bezier(...chatMotion.drawerEase), useNativeDriver: true}),
    ]).start(({finished}) => { if (finished && !visible) setMounted(false); });
  }, [visible, up, shown, lift]);
  if (!mounted) return null;
  return <Animated.View pointerEvents={visible ? 'box-none' : 'none'} style={[styles.bar, {bottom, opacity: shown}, motion && {transform: [{translateY: lift}]}]}
    onLayout={({nativeEvent: {layout: {x, y, width, height}}}) => setPlace({x, y, width, height, radius: height / 2, sigma: blur.base})}>
    <Toast tone="success" message={message} action={{label: undo, onPress: onUndo}} backdropBlurred/>
  </Animated.View>;
}

const styles = StyleSheet.create({bar: {position: 'absolute', alignSelf: 'center'}});
