import React from 'react';
import {StyleSheet, View} from 'react-native';
import Svg, {Defs, LinearGradient, Rect, Stop} from 'react-native-svg';
import {chatMetrics, getChatAppearance} from './chatTheme';

/**
 * Figma 1725:5496 / 5516 / 5684. These scrims belong to the window backdrop, not
 * to the message list: fading an empty list cannot darken the Home behind it.
 * Keep the middle transparent; the native window already applies Content/900 once.
 */
export function ChatBackdropChrome({width, height, statusBar, composerTop, keyboardBottom}: {
  width: number; height: number; statusBar: number; composerTop: number; keyboardBottom: number;
}) {
  if (getChatAppearance() !== 'dark' || width <= 0 || height <= 0) return null;
  const bottom = Math.max(0, height - keyboardBottom);
  const start = Math.max(0, Math.min(composerTop, bottom));
  return <View pointerEvents="none" accessible={false} importantForAccessibility="no-hide-descendants" style={StyleSheet.absoluteFill}>
    <Svg width={width} height={height}>
      <Defs>
        <LinearGradient id="chat-top-frost" x1="0%" y1="0%" x2="0%" y2="100%">
          <Stop offset="0" stopColor="#000000" stopOpacity={1}/>
          <Stop offset="1" stopColor="#000000" stopOpacity={0}/>
        </LinearGradient>
        <LinearGradient id="chat-bottom-frost" x1="0%" y1="0%" x2="0%" y2="100%">
          <Stop offset="0" stopColor="#000000" stopOpacity={0}/>
          <Stop offset="1" stopColor="#000000" stopOpacity={0.92}/>
        </LinearGradient>
      </Defs>
      <Rect width={width} height={statusBar} fill="#000000"/>
      <Rect y={statusBar} width={width} height={chatMetrics.header} fill="url(#chat-top-frost)"/>
      {bottom > start && <Rect y={start} width={width} height={bottom - start} fill="url(#chat-bottom-frost)"/>}
    </Svg>
  </View>;
}
