import React, {memo, useMemo} from 'react';
import {Platform, View, type ViewProps} from 'react-native';
import {requireNativeView} from 'expo';
import {flattenGlass, type GlassRect} from '../chat/renderStability';

/**
 * Progressive edge blur over its children (Android 13+, `EdgeBlurView` in modules/taku-agent):
 * the top zone is sharp at `topSharp` and fully blurred and faded at `topFull`; the bottom zone
 * is sharp at `bottomSharp` and full at `bottomFull`. Positions are dp from the view's top; a
 * negative sharp edge turns that zone off. Elsewhere it is a plain View.
 */
export type EdgeBlurProps = ViewProps & {
  topSharp?: number; topFull?: number; bottomSharp?: number; bottomFull?: number;
  /** Largest σ in dp, at the full edges. */
  sigma?: number;
  fade?: boolean;
  /** A uniform blur (σ dp) over everything, e.g. under a long-press menu; 0 for none. */
  uniformSigma?: number;
  /**
   * The backdrops of glass cards floating over the children (dp, in this view's coordinates): inside
   * each rounded rect the children show only as a Gaussian blur of σ `sigma`. The cards must not overlap.
   */
  glass?: GlassBackdrop | readonly GlassBackdrop[] | null;
  /**
   * How long `uniformSigma` and `glass` take to come in and to go out (ms); 0, the default, for at once.
   * Both run on `chatMotion.fadeEase`. The `glass` mixes in and out as a card fading with it does; one
   * `uniformSigma` that goes while another over it comes in the same time leaves the blur as it is.
   */
  rampMs?: number; glassRampMs?: number;
  /**
   * The Home feed's edge lens on the left and right (Figma "Taku · Edge Refraction"): children
   * running off either side magnify slightly, split their colours and soften.
   */
  refraction?: boolean;
};

export type GlassBackdrop = GlassRect;

type NativeProps = Omit<EdgeBlurProps, 'glass'> & {glass: number[] | null};

const NativeEdgeBlur: React.ComponentType<NativeProps> | null =
  Platform.OS === 'android' ? requireNativeView<NativeProps>('TakuAgent', 'EdgeBlurView') : null;

export const EdgeBlur = memo(function EdgeBlur({glass, ...props}: EdgeBlurProps) {
  // Keep the flattened array reference stable whenever [glass] is memoized by the caller so React
  // Native does not send a redundant props transaction that clears and re-applies RenderEffect.
  const flatGlass = useMemo(() => flattenGlass(glass), [glass]);
  if (!NativeEdgeBlur) {
    const {topSharp: _a, topFull: _b, bottomSharp: _c, bottomFull: _d, sigma: _e, fade: _f, uniformSigma: _g, refraction: _h, rampMs: _i, glassRampMs: _j, ...rest} = props;
    return <View {...rest}/>;
  }
  return <NativeEdgeBlur {...props} glass={flatGlass}/>;
});
