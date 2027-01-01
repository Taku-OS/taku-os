import React, {type ReactNode} from 'react';
import {Platform, View, type ViewProps} from 'react-native';
import {requireNativeView} from 'expo';
import type {RowMotion} from '../chat/listMotion';

const NativeRowMotion: React.ComponentType<ViewProps & {motion: number[] | null}> | null =
  Platform.OS === 'android' ? requireNativeView('TakuAgent', 'RowMotionView') : null;

const FADES = {in: 1, none: 0, out: -1};

/**
 * Plays [motion] on its one child, from the very frame the list changes in (`RowMotionView` in
 * modules/taku-agent). A motion that follows another takes over at once; none leaves the last one be.
 */
export function RowMotionView({motion, children, ...props}: ViewProps & {motion: RowMotion | undefined; children: ReactNode}) {
  if (!NativeRowMotion) return <View {...props}>{children}</View>;
  return <NativeRowMotion {...props} motion={motion ? [motion.change, motion.shift, FADES[motion.fades ?? 'none'], motion.wait, motion.move, motion.fade] : null}>
    {children}
  </NativeRowMotion>;
}
