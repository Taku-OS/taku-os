import React, {useLayoutEffect, useState} from 'react';
import {Animated, Easing, StyleSheet} from 'react-native';
import {chatMotion} from './chatTheme';

/**
 * The dark over everything behind a menu or a dialog. One layer for both, so that one handing over to
 * the other goes straight from its dark ([alpha], see `chatDim`) to the other's.
 */
export function ChatDim({alpha, ms}: {alpha: number; ms: number}) {
  const [shown] = useState(() => new Animated.Value(0));
  useLayoutEffect(() => {
    Animated.timing(shown, {toValue: alpha, duration: ms, easing: Easing.bezier(...chatMotion.fadeEase), useNativeDriver: true}).start();
  }, [alpha, ms, shown]);
  return <Animated.View testID="sidebar-dim" pointerEvents="none" style={[styles.dim, {opacity: shown}]}/>;
}

const styles = StyleSheet.create({dim: {...StyleSheet.absoluteFill, backgroundColor: '#000000'}});
