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

/** Lucide phone, rotated to hang up. The wider viewport centres the horizontal receiver. */
export function LiveHangupIcon({color = '#FFFFFF', size = 22}: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="-3 -4 30 30" fill="none">
      <Path
        d="M13.832 16.568a1 1 0 0 0 1.213-.303l.355-.465A2 2 0 0 1 17 15h3a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2A18 18 0 0 1 2 4a2 2 0 0 1 2-2h3a2 2 0 0 1 2 2v3a2 2 0 0 1-.8 1.6l-.468.351a1 1 0 0 0-.292 1.233 14 14 0 0 0 6.392 6.384"
        transform="rotate(135 12 12)"
        stroke={color}
        strokeWidth={2.5}
        strokeLinecap="round"
        strokeLinejoin="round"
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
