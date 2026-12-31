/**
 * The light or dark variant of a generated card. The surface hosting a card picks it, never the
 * model: the chat follows its appearance setting (dark by default), Panels and the Feed are light. A card pinned from the chat redraws light in its Panel.
 */
import {createContext, useContext} from 'react';
import {content, main, surface, tones, type Tone} from './feedTokens.ts';

type CardTheme = 'light' | 'dark';
type CardSurface = 'chat' | 'panel';

export const CardThemeContext = createContext<CardTheme>('light');
export const useCardTheme = (): CardTheme => useContext(CardThemeContext);

/** The theme a surface draws its cards in: only the chat follows its own appearance. */
export function cardThemeFor(host: CardSurface, chatAppearance: 'light' | 'dark'): CardTheme {
  return host === 'chat' ? chatAppearance : 'light';
}

/**
 * Dark labels are the white Figma "labels" (Conversation 300:862). The inverse tones stay white in
 * both themes: they are for text over a photo, which a theme never changes.
 */
const darkTones: Record<Tone, string> = {
  ...tones,
  primary: surface[900], secondary: surface[800], tertiary: surface[700], muted: surface[600], foreground: main.surface,
  link: '#8CC8FF',
};
export const toneColor = (tone: Tone, theme: CardTheme): string => theme === 'dark' ? darkTones[tone] : tones[tone];

/** Card colours by role. Dark values are the white-opacity fills of the dark conversation cards. */
export const palette = {
  light: {card: surface[900], subtle: content[50], inset: content[100], outline: content[600], ink: main.foreground},
  dark: {
    card: 'rgba(255,255,255,0.06)', subtle: 'rgba(255,255,255,0.04)', inset: 'rgba(255,255,255,0.06)',
    outline: 'rgba(255,255,255,0.48)', ink: main.surface,
  },
} as const;
type Palette = typeof palette.light | typeof palette.dark;
export const usePalette = (): Palette => palette[useCardTheme()];
