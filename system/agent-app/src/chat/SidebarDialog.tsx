/**
 * A dialog over the sidebar, in the sidebar's own window: the dark and the blur behind it (ChatDim, the
 * sidebar's EdgeBlur) take over from the menu it was opened from. A Modal is a window of its own: opening
 * one holds this window's animations up, and its first frame is laid out for a screen without the system
 * bars, so the card shows up too high and drops.
 */
import React, {useEffect, useLayoutEffect, useRef, useState, type ReactNode} from 'react';
import {Animated, BackHandler, Easing, Pressable, StyleSheet} from 'react-native';
import {chatMotion} from './chatTheme';

export const DIALOG_OPEN_MS = 200, DIALOG_CLOSE_MS = 160;

export function SidebarDialog({title, keyboard, leaving, onCancel, onClosed, children}: {
  title: string;
  /** What an open keyboard covers of the sidebar (dp), 0 without one: the card stands in the middle of the rest. */
  keyboard: number;
  leaving: boolean;
  /** A tap beside the card, or Back. */
  onCancel: () => void;
  /** Gone, once [leaving]. */
  onClosed: () => void;
  children: ReactNode;
}) {
  const [shown] = useState(() => new Animated.Value(0));
  const cancel = useRef(onCancel), closed = useRef(onClosed);
  useEffect(() => { cancel.current = onCancel; closed.current = onClosed; });
  useLayoutEffect(() => {
    Animated.timing(shown, {toValue: leaving ? 0 : 1, duration: leaving ? DIALOG_CLOSE_MS : DIALOG_OPEN_MS, easing: Easing.bezier(...chatMotion.fadeEase), useNativeDriver: true})
      .start(({finished}) => { if (finished && leaving) closed.current(); });
  }, [leaving, shown]);
  useEffect(() => {
    if (leaving) return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => { cancel.current(); return true; });
    return () => back.remove();
  }, [leaving]);
  return <Animated.View pointerEvents={leaving ? 'none' : 'auto'} style={[styles.dialog, {paddingBottom: PADDING + keyboard, opacity: shown}]}>
    <Pressable style={StyleSheet.absoluteFill} accessibilityLabel={title} onPress={onCancel}/>
    {children}
  </Animated.View>;
}

const PADDING = 24;
const styles = StyleSheet.create({dialog: {...StyleSheet.absoluteFill, padding: PADDING, alignItems: 'center', justifyContent: 'center'}});
