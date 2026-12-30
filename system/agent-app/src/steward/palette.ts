/**
 * My projects' colors. Its card and page stand on Home and its session has a window of its own, and all of
 * them follow the system's light or dark, as Home does; the chat's appearance is a setting of its own.
 */
import {createContext, createElement, useContext, type ComponentType} from 'react';
import {Appearance, useColorScheme} from 'react-native';
import {live} from '../chat/chatTheme';

type Scheme = 'light' | 'dark';
const scheme = (): Scheme => Appearance.getColorScheme() === 'dark' ? 'dark' : 'light';

type Pairs<K extends string> = Record<K, readonly [light: string, dark: string]>;
const paint = <K extends string>(pairs: Pairs<K>, look: Scheme): Record<K, string> =>
  Object.fromEntries(Object.entries<readonly [string, string]>(pairs).map(([role, [light, dark]]) => [role, look === 'dark' ? dark : light])) as Record<K, string>;

/** Each color's value in the system's appearance, from its pair for light and dark. */
export const pick = <K extends string>(pairs: Pairs<K>): Record<K, string> => paint(pairs, scheme());

/** What [build] makes of the colors, a style sheet or a palette: once per appearance, read through like the plain object. */
export function stewardStyles<T extends object>(build: () => T): T {
  const built: Partial<Record<Scheme, T>> = {};
  return live(() => built[scheme()] ??= build());
}

const SchemeContext = createContext<Scheme>('light');

/** [Root] in the system's appearance. A change draws the same tree again, so what is typed, picked or open in it stays. */
export function followingSystem<P extends object>(Root: ComponentType<P>): ComponentType<P> {
  return function StewardRoot(props: P) {
    const look = useColorScheme() === 'dark' ? 'dark' : 'light';
    return createElement(SchemeContext.Provider, {value: look}, createElement(Root, props));
  };
}

const inkPairs = {
  // Text, from the loudest to the quietest.
  primary: ['#1B1B1B', '#EDEDED'], secondary: ['rgba(0,0,0,0.64)', 'rgba(255,255,255,0.72)'],
  tertiary: ['rgba(0,0,0,0.48)', 'rgba(255,255,255,0.58)'], note: ['rgba(0,0,0,0.5)', 'rgba(255,255,255,0.62)'],
  faint: ['rgba(0,0,0,0.32)', 'rgba(255,255,255,0.42)'], chevron: ['rgba(0,0,0,0.28)', 'rgba(255,255,255,0.42)'], muted: ['#5E666A', '#A9B1B6'],
  chipText: ['#3D423D', '#D0D4D0'], codeText: ['#2C3440', '#D3DAE4'], excerpt: ['#4A5260', '#B9C1CE'], intro: ['#3F4A5D', '#C2CBD9'],
  sectionInk: ['#1F2A38', '#DCE3EC'], sectionCount: ['#465265', '#AEB8C6'], drawer: ['#5B677A', '#A9B4C4'], synced: ['#55627A', '#A9B4C4'],
  settledTitle: ['#2F3640', '#CBD1D9'], readLabel: ['#4A5568', '#B4BECD'], replyText: ['#2A2E33', '#DADDE1'], quietText: ['#5A4F45', '#D6CCC3'],
  quietIcon: ['#77716A', '#B5AFA8'], sendGlyph: ['#6B7276', '#A9B1B6'], link: ['#0066A8', '#7DBDF0'],
  // What needs a person, how a run goes and what changed.
  orange: ['#FF5A1F', '#FF5A1F'], orangeInk: ['#B8400F', '#FFA27A'], askFill: ['#F7EEE8', '#3A2A22'], askText: ['#2A2622', '#F0E6DF'],
  run: ['#4F86B0', '#7FB4DC'], ok: ['#2F9B4E', '#57C277'], okInk: ['#237A3C', '#7AD394'], okFill: ['#E2F0E6', '#1F3A29'], del: ['#C2412D', '#FF8A75'],
  danger: ['#C2412D', '#B93A27'], errorText: ['#8A2A1B', '#FFB3A4'], errorFill: ['#FBEAE7', '#3C2320'], failureText: ['#5A1D14', '#FFCABF'],
  addText: ['#1E5A32', '#9BE0B0'], addFill: ['#E8F5EC', '#1E3527'], hunkText: ['#6B7280', '#A3ABB8'], hunkFill: ['#F3F5F8', '#2E3035'],
  // Grounds: a sheet or a tile hides what is behind it, the glass ones let the wallpaper through.
  canvas: ['#C6D3E8', '#16191F'], sheet: ['#F2F4F7', '#1C1D20'], sheetFoot: ['rgba(242,244,247,0.96)', 'rgba(28,29,32,0.96)'],
  tile: ['#FFFFFF', '#26272A'], tilePressed: ['#F6F8FB', '#2F3034'], field: ['#F1F3F6', '#34363B'], code: ['#EEF1F5', '#303236'],
  popover: ['rgba(255,255,255,0.985)', 'rgba(43,44,48,0.985)'], dock: ['rgba(255,255,255,0.9)', 'rgba(38,39,42,0.94)'],
  card: ['rgba(255,255,255,0.92)', 'rgba(38,39,42,0.92)'],
  glassHigh: ['rgba(255,255,255,0.82)', 'rgba(255,255,255,0.14)'], glass: ['rgba(255,255,255,0.74)', 'rgba(255,255,255,0.09)'],
  glassControl: ['rgba(255,255,255,0.72)', 'rgba(255,255,255,0.12)'], glassNotice: ['rgba(255,255,255,0.66)', 'rgba(255,255,255,0.1)'],
  glassChip: ['rgba(255,255,255,0.62)', 'rgba(255,255,255,0.1)'], glassSoft: ['rgba(255,255,255,0.55)', 'rgba(255,255,255,0.08)'],
  glassDrawer: ['rgba(255,255,255,0.52)', 'rgba(255,255,255,0.08)'], glassPressed: ['rgba(255,255,255,0.35)', 'rgba(255,255,255,0.08)'],
  glassEdge: ['rgba(255,255,255,0.7)', 'rgba(255,255,255,0.1)'], stepEdge: ['rgba(255,255,255,0.6)', 'rgba(255,255,255,0.08)'],
  changesFill: ['rgba(232,237,244,0.8)', 'rgba(255,255,255,0.07)'], autoFill: ['rgba(226,240,230,0.9)', 'rgba(31,58,41,0.9)'],
  scrim: ['rgba(28,38,52,0.3)', 'rgba(0,0,0,0.56)'], scrimSoft: ['rgba(28,38,52,0.16)', 'rgba(0,0,0,0.4)'],
  // Fills and lines drawn on them.
  soft: ['rgba(0,0,0,0.07)', 'rgba(255,255,255,0.12)'], chip: ['rgba(0,0,0,0.06)', 'rgba(255,255,255,0.1)'],
  wash: ['rgba(0,0,0,0.05)', 'rgba(255,255,255,0.09)'], washLight: ['rgba(0,0,0,0.04)', 'rgba(255,255,255,0.07)'],
  quote: ['rgba(0,0,0,0.03)', 'rgba(255,255,255,0.05)'], pressed: ['rgba(0,0,0,0.045)', 'rgba(255,255,255,0.08)'],
  control: ['rgba(18,20,18,0.05)', 'rgba(255,255,255,0.09)'], sendIdle: ['rgba(18,20,18,0.08)', 'rgba(255,255,255,0.14)'],
  switchOff: ['rgba(0,0,0,0.18)', 'rgba(255,255,255,0.32)'], hairline: ['rgba(0,0,0,0.07)', 'rgba(255,255,255,0.1)'],
  edge: ['rgba(0,0,0,0.08)', 'rgba(255,255,255,0.12)'], line: ['rgba(0,0,0,0.1)', 'rgba(255,255,255,0.14)'],
  rule: ['rgba(0,0,0,0.12)', 'rgba(255,255,255,0.16)'], divider: ['rgba(0,0,0,0.14)', 'rgba(255,255,255,0.18)'],
  quoteEdge: ['rgba(0,0,0,0.2)', 'rgba(255,255,255,0.24)'],
  // A filled button, a chosen chip and a toast, with what stands on them.
  inverse: ['#1B1B1B', '#EDEDED'], segmentOn: ['#252525', '#EDEDED'], onInverse: ['#FFFFFF', '#1B1B1B'],
  onInverseSoft: ['rgba(255,255,255,0.7)', 'rgba(27,27,27,0.7)'], onInverseFaint: ['rgba(255,255,255,0.45)', 'rgba(27,27,27,0.5)'],
} satisfies Pairs<string>;
const inks = {light: paint(inkPairs, 'light'), dark: paint(inkPairs, 'dark')};
export type StewardPalette = typeof inks.light;

/** The colors of the system's appearance, read through like a plain object. */
export const ink: StewardPalette = live(() => inks[scheme()]);

/**
 * The colors of the system's appearance as an object of their own for each. A component that skips renders (`memo`) or
 * hands colors to one that caches by identity takes them from here: it draws again when the appearance changes.
 */
export const useStewardPalette = (): StewardPalette => inks[useContext(SchemeContext)];
