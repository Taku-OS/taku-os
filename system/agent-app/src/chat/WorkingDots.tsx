import React, {useEffect, useState} from 'react';
import {StyleSheet, View} from 'react-native';
import {chatColors, themedStyles} from './chatTheme';
import {restPose, thinkingPose} from './dotMatrix';
import {useMotionAllowed} from './useMotionAllowed';

const CENTRES = [2, 8, 14];

/** The 16 dp nine-dot loader from the app-building capsule, in the chat's text colour. */
export function WorkingDots({size = 16}: {size?: number}) {
  const moving = useMotionAllowed();
  // Unmount the animation when paused so resuming starts from the rest pose.
  return moving ? <AnimatedDots size={size}/> : <Dots size={size} pose={restPose()}/>;
}

function AnimatedDots({size}: {size: number}) {
  const [time, setTime] = useState<number | null>(null);
  useEffect(() => {
    let frame = 0;
    const start = Date.now();
    const tick = () => { setTime(Date.now() - start); frame = requestAnimationFrame(tick); };
    frame = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(frame);
  }, []);
  return <Dots size={size} pose={time === null ? restPose() : thinkingPose(time)}/>;
}

function Dots({size, pose}: {size: number; pose: ReturnType<typeof restPose>}) {
  const unit = size / 16;
  return <View pointerEvents="none" style={{width: size, height: size}}>
    {CENTRES.flatMap((cy, row) => CENTRES.map((cx, col) => {
      const index = row * 3 + col, radius = 2 * unit * pose.scale[index];
      return <View key={index} style={[styles.dot, {
        left: cx * unit - radius, top: cy * unit - radius, width: radius * 2, height: radius * 2, borderRadius: radius,
        opacity: pose.opacity[index],
      }]}/>;
    }))}
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  dot: {position: 'absolute', backgroundColor: chatColors.textPrimary},
}));
