/**
 * The light or dark variant of a generated card. The surface hosting a card picks it, never the
 * model (docs/gui-card-refactor-proposal.md §5): the chat follows its appearance setting (dark by
 * default), Panels and the Feed are light. A card pinned from the chat redraws light in its Panel.
 */
import {createContext, useContext} from 'react';
import {content, fills, frosted, main, surface, tones, type Fill, type Tone} from './feedTokens.ts';

export type CardTheme = 'light' | 'dark';
/** Where a card is shown; a preset's lead-in sentence is a chat bubble only in the chat. */
export type CardSurface = 'chat' | 'panel' | 'feed';

export const CardThemeContext = createContext<CardTheme>('light');
export const CardSurfaceContext = createContext<CardSurface>('chat');
export const useCardTheme = (): CardTheme => useContext(CardThemeContext);
export const useCardSurface = (): CardSurface => useContext(CardSurfaceContext);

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
  light: {
    card: surface[900], subtle: content[50], inset: content[100], control: content[200], strong: content[300], outline: content[600],
    ink: main.foreground, onInk: main.surface, item: frosted.medium, hairline: content[200],
  },
  dark: {
    card: 'rgba(255,255,255,0.06)', subtle: 'rgba(255,255,255,0.04)', inset: 'rgba(255,255,255,0.06)', control: 'rgba(255,255,255,0.08)',
    strong: 'rgba(255,255,255,0.16)', outline: 'rgba(255,255,255,0.48)', ink: main.surface, onInk: main.foreground, item: 'rgba(255,255,255,0.06)',
    hairline: 'rgba(255,255,255,0.16)',
  },
} as const;
export type Palette = typeof palette.light | typeof palette.dark;
export const usePalette = (): Palette => palette[useCardTheme()];

/** Fill tokens: the grey content tints become their white counterparts on a dark card. */
export function fillColor(fill: Fill, theme: CardTheme): string {
  if (theme === 'light') return fills[fill];
  switch (fill) {
    case 'content-50': return palette.dark.subtle;
    case 'content-100': return palette.dark.inset;
    case 'content-200': return palette.dark.control;
    case 'white': return palette.dark.control;
    case 'foreground': return main.surface;
    default: return fills[fill];
  }
}
