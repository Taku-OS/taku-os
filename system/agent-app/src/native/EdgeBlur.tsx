import React from 'react';
import {Platform, View, type ViewProps} from 'react-native';
import {requireNativeView} from 'expo';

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
   * The Home feed's edge lens on the left and right (Figma "Taku · Edge Refraction"): children
   * running off either side magnify slightly, split their colours and soften.
   */
  refraction?: boolean;
};

export type GlassBackdrop = {x: number; y: number; width: number; height: number; radius: number; sigma: number};

type NativeProps = Omit<EdgeBlurProps, 'glass'> & {glass: number[] | null};

const NativeEdgeBlur: React.ComponentType<NativeProps> | null =
  Platform.OS === 'android' ? requireNativeView<NativeProps>('TakuAgent', 'EdgeBlurView') : null;

export function EdgeBlur({glass, ...props}: EdgeBlurProps) {
  if (!NativeEdgeBlur) {
    const {topSharp: _a, topFull: _b, bottomSharp: _c, bottomFull: _d, sigma: _e, fade: _f, uniformSigma: _g, refraction: _h, ...rest} = props;
    return <View {...rest}/>;
  }
  const cards = glass ? (Array.isArray(glass) ? glass : [glass]) as readonly GlassBackdrop[] : [];
  return <NativeEdgeBlur {...props} glass={cards.length ? cards.flatMap(card => [card.x, card.y, card.width, card.height, card.radius, card.sigma]) : null}/>;
}
