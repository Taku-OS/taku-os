/**
 * Backdrop blur for floating glass cards (the shared `GlassMenu`). A card can't blur what lies
 * under it by itself; the page's `EdgeBlur` does it for the rect the card reports. A page wraps its
 * content in `GlassBackdropHost`, and every glass card rendered inside — menus in a `Modal`
 * included — blurs the page content under its rounded rect (Figma GLASS, σ `chatBlur.glassSigma`).
 * Outside a host a card is plain translucent glass.
 */
import React, {createContext, useCallback, useContext, useEffect, useId, useRef, useState} from 'react';
import {StyleSheet, View, type LayoutChangeEvent} from 'react-native';
import {EdgeBlur, type EdgeBlurProps} from '../native/EdgeBlur';
import {chatBlur} from './chatTheme';

type Frame = {x: number; y: number; width: number; height: number; radius: number};
type Report = (key: string, frame: Frame | null) => void;

const GlassBackdropContext = createContext<Report | null>(null);

/** An `EdgeBlur` that also blurs under the glass cards shown over it (the newest one wins). */
export function GlassBackdropHost({children, style, ...props}: Omit<EdgeBlurProps, 'glass' | 'ref'> & {children?: React.ReactNode}) {
  const [frames, setFrames] = useState<readonly [string, Frame][]>([]);
  const [origin, setOrigin] = useState({x: 0, y: 0});
  const host = useRef<React.ComponentRef<typeof View>>(null);
  const locate = useCallback(() => {
    host.current?.measureInWindow((x, y) => setOrigin(current => current.x === x && current.y === y ? current : {x, y}));
  }, []);
  const report = useCallback<Report>((key, frame) => {
    // A host can move without a new layout (a sheet that slides into place): find it again when a card appears.
    if (frame) locate();
    setFrames(current => {
      const rest = current.filter(([other]) => other !== key);
      return frame ? [...rest, [key, frame]] : rest.length === current.length ? current : rest;
    });
  }, [locate]);
  const card = frames.at(-1)?.[1];
  const onLayout = (event: LayoutChangeEvent) => {
    props.onLayout?.(event);
    locate();
  };
  return <GlassBackdropContext.Provider value={report}>
    {/* Expo's native-view adapter is not a React Native View measurement handle. */}
    <View ref={host} collapsable={false} style={style} onLayout={onLayout}>
    <EdgeBlur {...props} style={StyleSheet.absoluteFill} onLayout={undefined}
      glass={card ? {...card, x: card.x - origin.x, y: card.y - origin.y, sigma: chatBlur.glassSigma} : null}>
      {children}
    </EdgeBlur>
    </View>
  </GlassBackdropContext.Provider>;
}

/**
 * Reports this card's on-screen rect to the nearest host while it is shown: put the returned ref
 * and layout handler on the card's own View.
 */
export function useGlassBackdropFrame(radius: number) {
  const report = useContext(GlassBackdropContext);
  const key = useId();
  const ref = useRef<React.ComponentRef<typeof View>>(null);
  useEffect(() => () => report?.(key, null), [key, report]);
  const onLayout = useCallback(() => {
    if (!report) return;
    // The page and a Modal's window both start at the screen's top-left, so window rects compare.
    ref.current?.measureInWindow((x, y, width, height) => { if (width > 0 && height > 0) report(key, {x, y, width, height, radius}); });
  }, [key, radius, report]);
  return [ref, onLayout] as const;
}
