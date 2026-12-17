import React, {type ReactNode} from 'react';
import {Pressable, StyleSheet, View, type GestureResponderEvent} from 'react-native';
import {GlassRim} from './ChatSurfaces';

/** Design-system Attention red (#F14E42) of the hang-up button. */
export const HANGUP_RED = '#F14E42';
/** The glyph colour on a selected (white) call button. */
export const SELECTED_INK = '#1B1B1B';

/**
 * One round Live call button (Figma 297:447): a [size] dp circle of Reference/Surface/Opacity 08 with the
 * GLASS rim, its glyph centred. Selected (sharing, muted) it inverts to white with a dark glyph; the
 * hang-up kind is the solid Attention red. Disabled buttons fade and ignore taps.
 */
export function LiveCallButton({testID, label, size, kind = 'glass', selected = false, disabled = false, onPress, children}: {
  testID: string;
  label: string;
  size: number;
  kind?: 'glass' | 'hangup';
  selected?: boolean;
  disabled?: boolean;
  onPress: (event: GestureResponderEvent) => void;
  children: ReactNode;
}) {
  const round = {width: size, height: size, borderRadius: size / 2};
  return <Pressable testID={testID} accessibilityRole="button" accessibilityLabel={label}
    accessibilityState={{disabled, selected}} disabled={disabled} onPress={onPress} hitSlop={4}
    style={({pressed}) => [styles.button, round,
      kind === 'hangup' ? styles.hangup : selected ? styles.selected : styles.glass,
      disabled && styles.disabled, pressed && !disabled && styles.pressed]}>
    {kind === 'glass' && !selected && <GlassRim radius={size / 2}/>}
    <View pointerEvents="none">{children}</View>
  </Pressable>;
}

const styles = StyleSheet.create({
  button: {alignItems: 'center', justifyContent: 'center', overflow: 'hidden'},
  glass: {backgroundColor: 'rgba(255,255,255,0.08)'},
  selected: {backgroundColor: '#FFFFFF'},
  hangup: {backgroundColor: HANGUP_RED},
  disabled: {opacity: 0.36},
  pressed: {opacity: 0.72},
});
