import type {ReactNode} from 'react';
import {StyleSheet, View, type StyleProp, type ViewStyle} from 'react-native';
import {useTakuTheme, type TakuTheme} from './theme';

export type GlassPreset = keyof TakuTheme['glass']['blur'];

/**
 * Renders the blurred backdrop behind a glass surface. React Native has no backdrop filter, so a
 * host that bundles a blur view (expo-blur, a native module) passes one in; without it the
 * surface keeps its translucent fill, rim and highlight and skips the blur.
 */
export type BackdropRenderer = (blurRadius: number) => ReactNode;

export interface GlassSurfaceProps {
  /** Figma glass preset; sets the backdrop blur. */
  preset?: GlassPreset;
  /** The surface fill; defaults to the glass fill. Overlays pass `overlays.popupSurface`. */
  surface?: string;
  radius: number;
  backdrop?: BackdropRenderer;
  style?: StyleProp<ViewStyle>;
  children?: ReactNode;
}

/**
 * Figma's Glass approximated with what every platform can draw: backdrop blur (when a renderer is
 * given), a translucent fill, a 1px rim inside the edge and a brighter top-left rim for the -45
 * degree light. Refraction, depth and dispersion are not reproduced.
 */
export function GlassSurface({preset = 'soft', surface, radius, backdrop, style, children}: GlassSurfaceProps) {
  const {glass} = useTakuTheme();
  const blur = glass.blur[preset];
  // Fill and rim belong to the container, so content always paints above them.
  return (
    <View style={[{borderRadius: radius, overflow: 'hidden', backgroundColor: surface ?? glass.surface, borderWidth: glass.rimWidth,
      borderColor: glass.rim, borderTopColor: glass.highlight, borderLeftColor: glass.highlight}, style]}>
      {backdrop && blur > 0 ? <View style={StyleSheet.absoluteFill} pointerEvents="none">{backdrop(blur)}</View> : null}
      {children}
    </View>
  );
}
