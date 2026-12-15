import React, {useEffect, useState} from 'react';
import {Animated, Easing} from 'react-native';
import {ChromeIcon} from '../chat/ChromeIcon';
import {useMotionAllowed} from '../chat/useMotionAllowed';

/** The icon before a button's label while an app is being connected (Lucide loader), turning once a second. */
export function Spinner({size = 14, color}: {size?: number; color: string}) {
  const moving = useMotionAllowed();
  const [turn] = useState(() => new Animated.Value(0));
  useEffect(() => {
    if (!moving) return;
    const loop = Animated.loop(Animated.timing(turn, {toValue: 1, duration: 1000, easing: Easing.linear, useNativeDriver: true, isInteraction: false}));
    loop.start();
    return () => loop.stop();
  }, [turn, moving]);
  return <Animated.View style={{transform: [{rotate: turn.interpolate({inputRange: [0, 1], outputRange: ['0deg', '360deg']})}]}}>
    <ChromeIcon name="loader" size={size} color={color}/>
  </Animated.View>;
}
