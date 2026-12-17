import React from 'react';
import Svg, {Line, Path, Rect} from 'react-native-svg';

interface IconProps {
  color?: string;
  size?: number;
}

/** Camera / screen-share video icon (Figma 297:447). */
export function LiveVideoIcon({color = '#FFFFFF', size = 20}: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Rect x="2.5" y="5.5" width="13.5" height="13" rx="3" stroke={color} strokeWidth={1.9} />
      <Path
        d="M16 10.2L20.4 7.3C21 6.9 21.75 7.33 21.75 8.05V15.95C21.75 16.67 21 17.1 20.4 16.7L16 13.8V10.2Z"
        stroke={color}
        strokeWidth={1.9}
        strokeLinejoin="round"
      />
    </Svg>
  );
}

/** Active microphone icon. */
export function LiveMicIcon({color = '#FFFFFF', size = 20}: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Rect x="8.5" y="3" width="7" height="11.5" rx="3.5" stroke={color} strokeWidth={1.9} />
      <Path
        d="M5.5 11.5C5.5 15.09 8.41 18 12 18C15.59 18 18.5 15.09 18.5 11.5"
        stroke={color}
        strokeWidth={1.9}
        strokeLinecap="round"
      />
      <Line x1="12" y1="18" x2="12" y2="21.2" stroke={color} strokeWidth={1.9} strokeLinecap="round" />
    </Svg>
  );
}

/** Muted microphone icon with slash (shown on inverted white button). */
export function LiveMicOffIcon({color = '#111214', size = 20}: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M8.5 6.5C8.5 4.57 10.07 3 12 3C13.93 3 15.5 4.57 15.5 6.5V10.5M15.5 11C15.5 12.93 13.93 14.5 12 14.5C10.95 14.5 10.01 14.04 9.37 13.3"
        stroke={color}
        strokeWidth={1.9}
        strokeLinecap="round"
      />
      <Path
        d="M5.5 11.5C5.5 15.09 8.41 18 12 18C13.75 18 15.34 17.31 16.51 16.18M18.5 11.5C18.5 12.5 18.27 13.45 17.87 14.3"
        stroke={color}
        strokeWidth={1.9}
        strokeLinecap="round"
      />
      <Line x1="12" y1="18" x2="12" y2="21.2" stroke={color} strokeWidth={1.9} strokeLinecap="round" />
      <Line x1="4" y1="4" x2="20" y2="20" stroke={color} strokeWidth={2} strokeLinecap="round" />
    </Svg>
  );
}

/** Phone hangup icon (white glyph on #F14E42 red pill). */
export function LiveHangupIcon({color = '#FFFFFF', size = 22}: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M21.2 15.1C19.6 13.8 17.3 12.9 14.8 12.6C13.9 12.5 12.9 12.4 12 12.4C11.1 12.4 10.1 12.5 9.2 12.6C6.7 12.9 4.4 13.8 2.8 15.1C2.3 15.5 2.1 16.2 2.4 16.8L3.7 18.9C4 19.4 4.7 19.6 5.3 19.3L8.2 17.8C8.7 17.5 9 17 9 16.4V14.9C10 14.7 11 14.6 12 14.6C13 14.6 14 14.7 15 14.9V16.4C15 17 15.3 17.5 15.8 17.8L18.7 19.3C19.3 19.6 20 19.4 20.3 18.9L21.6 16.8C21.9 16.2 21.7 15.5 21.2 15.1Z"
        fill={color}
      />
    </Svg>
  );
}

/** Minimize fullscreen Live UI into the in-chat floating card. */
export function LiveMinimizeIcon({color = '#FFFFFF', size = 18}: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M6.5 9.5L12 15L17.5 9.5"
        stroke={color}
        strokeWidth={2}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </Svg>
  );
}

/** Compact waveform mark for call record rows (Spec B 2.8). */
export function LiveWaveformIcon({color = '#8E8E93', size = 16}: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 20 20" fill="none">
      <Line x1="3" y1="8.5" x2="3" y2="11.5" stroke={color} strokeWidth={1.8} strokeLinecap="round" />
      <Line x1="6.5" y1="5.5" x2="6.5" y2="14.5" stroke={color} strokeWidth={1.8} strokeLinecap="round" />
      <Line x1="10" y1="3.5" x2="10" y2="16.5" stroke={color} strokeWidth={1.8} strokeLinecap="round" />
      <Line x1="13.5" y1="6.5" x2="13.5" y2="13.5" stroke={color} strokeWidth={1.8} strokeLinecap="round" />
      <Line x1="17" y1="8.5" x2="17" y2="11.5" stroke={color} strokeWidth={1.8} strokeLinecap="round" />
    </Svg>
  );
}

/** Menu hamburger icon for dark fullscreen Live header. */
export function LiveMenuIcon({color = '#FFFFFF', size = 18}: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Line x1="4" y1="7" x2="20" y2="7" stroke={color} strokeWidth={2} strokeLinecap="round" />
      <Line x1="4" y1="12" x2="16" y2="12" stroke={color} strokeWidth={2} strokeLinecap="round" />
      <Line x1="4" y1="17" x2="20" y2="17" stroke={color} strokeWidth={2} strokeLinecap="round" />
    </Svg>
  );
}

/** Close X icon for call detail bottom sheet. */
export function LiveCloseIcon({color = '#FFFFFF', size = 16}: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M6.5 6.5L17.5 17.5M17.5 6.5L6.5 17.5"
        stroke={color}
        strokeWidth={2}
        strokeLinecap="round"
      />
    </Svg>
  );
}
