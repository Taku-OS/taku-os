import {useId, useState, type ReactNode} from 'react';
import {Platform, StyleSheet, View, type LayoutChangeEvent, type StyleProp, type ViewProps, type ViewStyle} from 'react-native';
import {requireNativeView} from 'expo';
import Svg, {Circle, Defs, LinearGradient, Path, Stop} from 'react-native-svg';
import {overColor, parseColor} from './color';
import {smoothRectPath} from './smoothCorners';
import {shadow, shape, useTakuTheme, type TakuTheme} from './theme';

export {overColor};

export type GlassPreset = keyof TakuTheme['glass']['blur'];

type NativeGlassProps = ViewProps & {
  /** [frost σ, refraction, depth, dispersion, light angle, light intensity]. */
  optics: number[];
  radius: number;
  smoothing: number;
  surface: string;
  rim: string;
  highlight: string;
  rimWidth: number;
};

/**
 * Android's liquid glass (`TakuGlassView`, modules/taku-agent), the renderer the Kotlin components
 * share (system/design-system/android/glass). Elsewhere (the web gallery, tests) a CSS backdrop
 * blur where the platform has one, under the same fill and rim.
 */
const NativeGlass = Platform.OS === 'android' ? requireNativeView<NativeGlassProps>('TakuAgent', 'TakuGlassView') : null;
const NativeWindowBlur = Platform.OS === 'android' ? requireNativeView<ViewProps & {sigma: number}>('TakuAgent', 'TakuWindowBlurView') : null;

/**
 * On web, CSS paints absolutely positioned layers above in-flow content such as a text input. A
 * surface therefore makes its own stacking context there and keeps its fill and glass below its
 * children; native platforms draw children in order and need neither.
 */
/** Style for a view that hosts a [SmoothShape] directly. */
export const smoothShapeHost: ViewStyle | null = Platform.OS === 'web' ? {zIndex: 0} : null;
const webStack = smoothShapeHost;
const webBehind: ViewStyle | null = Platform.OS === 'web' ? {zIndex: -1} : null;

function useSize(): [{width: number; height: number} | null, (event: LayoutChangeEvent) => void] {
  const [size, setSize] = useState<{width: number; height: number} | null>(null);
  return [size, (event) => {
    const {width, height} = event.nativeEvent.layout;
    setSize((old) => (old && old.width === width && old.height === height ? old : {width, height}));
  }];
}

export interface SmoothShapeProps {
  /** Fill color; omit for none. */
  fill?: string;
  /** A rim drawn inside the edge: one color, or [lit, unlit] for the glass light at -45°. */
  rim?: string | [string, string];
  rimWidth?: number;
  radius: number;
}

/**
 * A rounded rectangle with Figma's 60% corner smoothing filling its parent, drawn as SVG behind the
 * parent's other children. A pill or circle stays round. Give the parent [smoothShapeHost].
 */
export function SmoothShape({fill, rim, rimWidth = 1, radius}: SmoothShapeProps) {
  const [size, onLayout] = useSize();
  const w = size?.width ?? 0, h = size?.height ?? 0;
  const lit = Array.isArray(rim) ? rim[0] : rim;
  const unlit = Array.isArray(rim) ? rim[1] : rim;
  return (
    <View pointerEvents="none" style={[StyleSheet.absoluteFill, webBehind]} onLayout={onLayout}>
      {size && w > 0 && h > 0 ? (
        <Svg width={w} height={h}>
          {Array.isArray(rim) ? (
            <Defs>
              <LinearGradient id="rim" x1="0" y1="0" x2={w} y2={h} gradientUnits="userSpaceOnUse">
                <Stop offset="0" stopColor={lit} />
                <Stop offset="0.4" stopColor={unlit} />
                <Stop offset="0.6" stopColor={unlit} />
                <Stop offset="1" stopColor={lit} stopOpacity={0.6} />
              </LinearGradient>
            </Defs>
          ) : null}
          {fill ? <Path d={smoothRectPath(w, h, radius, shape.cornerSmoothing)} fill={fill} /> : null}
          {rim ? <Path d={smoothRectPath(w, h, radius, shape.cornerSmoothing, rimWidth / 2)} fill="none"
            stroke={Array.isArray(rim) ? 'url(#rim)' : unlit} strokeWidth={rimWidth} /> : null}
        </Svg>
      ) : null}
    </View>
  );
}

export interface SmoothSurfaceProps extends ViewProps {
  fill: string;
  radius: number;
  style?: StyleProp<ViewStyle>;
  children?: ReactNode;
}

/** A container filled with [fill] in a smoothed rounded rectangle; children paint above it. */
export function SmoothSurface({fill, radius, style, children, ...rest}: SmoothSurfaceProps) {
  return (
    <View {...rest} style={[{borderRadius: radius}, webStack, style]}>
      <SmoothShape fill={fill} radius={radius} />
      {children}
    </View>
  );
}

interface GlassLayerProps {
  optics: number[];
  surface: string;
  radius: number;
  rim: boolean;
}

/** The glass itself, first inside its surface: native liquid glass on Android, CSS blur on web. */
function GlassLayer({optics, surface, radius, rim}: GlassLayerProps) {
  const {glass} = useTakuTheme();
  const rimColor = rim ? glass.rim : 'transparent';
  const highlight = rim ? glass.highlight : 'transparent';
  if (NativeGlass) {
    return <NativeGlass pointerEvents="none" style={StyleSheet.absoluteFill} optics={optics} radius={radius}
      smoothing={shape.cornerSmoothing} surface={surface} rim={rimColor} highlight={highlight} rimWidth={glass.rimWidth} />;
  }
  const frost = optics[0];
  // React Native Web passes backdropFilter through to CSS; it is not in React Native's style types.
  // Its region is rounded to radius × (1 + smoothing), which stays inside the smoothed outline.
  const blur = Platform.OS === 'web' && frost > 0
    ? ({backdropFilter: `blur(${frost}px)`, borderRadius: Math.min(radius * (1 + shape.cornerSmoothing), 9999)} as unknown as ViewStyle) : null;
  return (
    <View pointerEvents="none" style={[StyleSheet.absoluteFill, webBehind]}>
      {blur ? <View style={[StyleSheet.absoluteFill, blur]} /> : null}
      <SmoothShape fill={surface} rim={rim ? [highlight, rimColor] : undefined} rimWidth={glass.rimWidth} radius={radius} />
    </View>
  );
}

/**
 * A surface's own clip: plain rounded corners of the same radius, which contain the smoothed
 * outline, so the glass shows whole and children stay inside.
 */
const clipRadius = (radius: number) => Math.min(radius, 9999);

// react-native-svg replaces a stop color's alpha with stopOpacity on Android.
function gradientStop(color: string) {
  const [red, green, blue, stopOpacity] = parseColor(color);
  return {stopColor: `rgb(${red}, ${green}, ${blue})`, stopOpacity};
}

/**
 * Floating Control / Glass (4137:855, 4137:864). Keep the soft lens, but confine
 * its light to two fine arcs. The gradient spans the diagonal diameter of the
 * circle, so both highlights reach their peaks even on the 32 dp control.
 */
export function FloatingControlGlass({diameter, backdropBlurred = false}: {diameter: number; backdropBlurred?: boolean}) {
  const {glass, scheme} = useTakuTheme();
  const id = useId();
  const r = diameter / 2;
  const angle = glass.lightAngle * Math.PI / 180;
  const x = r * Math.cos(angle), y = r * Math.sin(angle);
  const axis = {x1: r - x, y1: r + y, x2: r + x, y2: r - y, gradientUnits: 'userSpaceOnUse'} as const;
  const {surface, tintStart, tintEnd, rimStart, rimEnd, innerEdge, rimWidth: width, rimFade} = glass.floatingControl;
  const optics = [glass.blur.soft, glass.refraction.soft, glass.depth.soft, glass.dispersion.soft, glass.lightAngle, 0];
  const near = gradientStop(rimStart), far = gradientStop(rimEnd);
  return (
    <View pointerEvents="none" style={[StyleSheet.absoluteFill, webBehind, {borderRadius: r}, scheme === 'light' && {boxShadow: shadow.base}]}>
      {/* Chat's EdgeBlur already frosts the whole header. Avoid recording the list again per button. */}
      {backdropBlurred ? <View style={[StyleSheet.absoluteFill, {borderRadius: r, backgroundColor: surface}]} />
        : <GlassLayer optics={optics} surface={surface} radius={r} rim={false} />}
      <Svg width={diameter} height={diameter}>
        <Defs>
          <LinearGradient id={id + '-tint'} {...axis}>
            <Stop offset="0" {...gradientStop(tintStart)} />
            <Stop offset="1" {...gradientStop(tintEnd)} />
          </LinearGradient>
          <LinearGradient id={id + '-rim'} {...axis}>
            <Stop offset="0" {...near} />
            <Stop offset={rimFade} stopColor={near.stopColor} stopOpacity={0} />
            <Stop offset={1 - rimFade} stopColor={far.stopColor} stopOpacity={0} />
            <Stop offset="1" {...far} />
          </LinearGradient>
        </Defs>
        {/* On white, a narrow refracted edge separates the highlight from the canvas. */}
        <Circle cx={r} cy={r} r={r - width} fill="none" stroke={innerEdge} strokeWidth={width} />
        <Circle cx={r} cy={r} r={r - width / 2} fill={`url(#${id}-tint)`}
          stroke={`url(#${id}-rim)`} strokeWidth={width} />
      </Svg>
    </View>
  );
}

export interface GlassSurfaceProps {
  /** Figma glass preset: frost, refraction, depth, dispersion and light. */
  preset?: GlassPreset;
  /** The fill over the glass; defaults to the glass fill. Overlays pass `overlays.popupSurface`. */
  surface?: string;
  /** A fill Figma stacks under [surface] (overlay cards: `fills.controlBackground`). */
  underlay?: string;
  radius: number;
  style?: StyleProp<ViewStyle>;
  children?: ReactNode;
}

/**
 * Liquid glass (Figma GLASS): what is behind the surface is frosted, bent at the edge with a slight
 * colour split, and lit from the top-left, under a translucent fill and a 1px rim, with smoothed
 * corners. On Android this is real: the native view reads what the app draws behind the surface in
 * the same window (a `Modal` is its own window; its `Scrim` frosts the app behind it instead).
 */
export function GlassSurface({preset = 'soft', surface, underlay, radius, style, children}: GlassSurfaceProps) {
  const {glass} = useTakuTheme();
  const top = surface ?? glass.surface;
  const fill = underlay ? overColor(top, underlay) : top;
  const optics = [glass.blur[preset], glass.refraction[preset], glass.depth[preset], glass.dispersion[preset], glass.lightAngle, glass.lightIntensity];
  return (
    <View style={[{borderRadius: clipRadius(radius), overflow: 'hidden'}, webStack, style]}>
      <GlassLayer optics={optics} surface={fill} radius={radius} rim />
      {children}
    </View>
  );
}

export interface FrostedSurfaceProps {
  /** Backdrop blur, the CSS radius (σ) from `blur`. */
  blur: number;
  fill: string;
  radius: number;
  style?: StyleProp<ViewStyle>;
  children?: ReactNode;
}

/** Figma Backdrop Blur: what is behind the surface frosted under [fill], with smoothed corners; no lens, no rim. */
export function FrostedSurface({blur, fill, radius, style, children}: FrostedSurfaceProps) {
  return (
    <View style={[{borderRadius: clipRadius(radius), overflow: 'hidden'}, webStack, style]}>
      <GlassLayer optics={[blur, 0, 0, 0, -45, 0]} surface={fill} radius={radius} rim={false} />
      {children}
    </View>
  );
}

/**
 * Frosts everything behind the window it is in (σ [blur]) while mounted: the backdrop of a React
 * Native `Modal`, whose own content cannot read the app behind it. Android only; nothing elsewhere.
 */
export function WindowBlur({blur}: {blur: number}) {
  return NativeWindowBlur ? <NativeWindowBlur pointerEvents="none" style={{width: 0, height: 0}} sigma={blur} /> : null;
}
