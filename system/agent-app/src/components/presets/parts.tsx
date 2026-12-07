/** Pieces shared by the preset cards: surface, lead-in, images, chips, dots and the action row. */
import React, {Children, createContext, useContext, useState, type ReactNode} from 'react';
import {StyleSheet, Text, View, type StyleProp, type TextStyle, type ViewStyle} from 'react-native';
import {containsCjk, radii, textStyle, type TextVariant, type Tone} from '../../feed/feedTokens';
import {toneColor, useCardSurface, useCardTheme, usePalette} from '../../feed/cardTheme';
import {FeedImage, FeedText} from '../../feed/feedVisual';
import {AssistantBubble} from '../../chat/ChatSurfaces';
import {CardLanguage} from '../genuiWidgets';
import {appIconUri, cardMediaUri, sentImageUri} from '../../native/composerPicker';

/** The few fixed words a preset draws itself; everything else is the reply's own data. */
const WORDS = {
  en: {decisions: 'Decisions', todos: 'To-dos', total: 'Total', source: 'Source:', hotels: 'Hotels'},
  zh: {decisions: '决策', todos: '待办', total: '合计', source: '来源：', hotels: '酒店'},
} as const;
export const usePresetWords = () => WORDS[useContext(CardLanguage) === 'zh' ? 'zh' : 'en'];

/** True inside a half-width Panel module, where a preset draws its compact arrangement. */
export const HalfSpan = createContext(false);
export const useHalf = () => useContext(HalfSpan);

/** Themed text with a style override, for the few Figma styles outside the named variants. */
export function Label({text, variant = 'body-md', tone = 'primary', lines, align, style}: {
  text: string; variant?: TextVariant; tone?: Tone; lines?: number; align?: 'left' | 'center' | 'right'; style?: StyleProp<TextStyle>;
}) {
  return <Text numberOfLines={lines} style={[textStyle(variant, containsCjk(text)), {color: toneColor(tone, useCardTheme())}, align ? {textAlign: align} : null, style]}>{text}</Text>;
}

/** The card's own surface: dark glass in the dark chat, the light glass card elsewhere (Figma 300:926). */
export function PresetFrame({children, style}: {children: ReactNode; style?: StyleProp<ViewStyle>}) {
  const colors = usePalette();
  // The Feed's native shell already draws the glass card and its padding around a card body.
  if (useCardSurface() === 'feed') return <View style={[styles.frame, styles.inShell, style]}>{children}</View>;
  return <View style={[styles.frame, {backgroundColor: colors.card}, style]}>{children}</View>;
}

/** The reply's sentence before its card: a chat bubble in the chat only (Figma 300:862). */
export function LeadIn({text}: {text?: string}) {
  const host = useCardSurface(), theme = useCardTheme();
  if (!text || host !== 'chat') return null;
  return <AssistantBubble><FeedText text={text} variant="body-lg" tone={theme === 'dark' ? 'inverseSoft' : 'secondary'} links/></AssistantBubble>;
}

/** The lead-in and the card, stacked as the conversation shows them. */
export function PresetShell({text, children}: {text?: string; children: ReactNode}) {
  return <View style={styles.shell}><LeadIn text={text}/>{children}</View>;
}

/** Image references a preset may hold; sent images, crops, fetched covers and app icons are read back from the assistant. */
export function mediaSource(ref: string | undefined): string | undefined {
  if (!ref) return undefined;
  const sent = /^taku-media:\/\/attachment\/([A-Za-z0-9-]{1,64})$/.exec(ref);
  if (sent) return sentImageUri(sent[1], false);
  const stored = /^taku-media:\/\/(crop|cache)\/([a-f0-9]{64})$/.exec(ref);
  if (stored) return cardMediaUri(stored[1] as 'crop' | 'cache', stored[2]);
  const app = /^taku-media:\/\/app-icon\/([A-Za-z][A-Za-z0-9_.]{1,200})$/.exec(ref);
  return app ? appIconUri(app[1]) : ref;
}

export function PresetImage({src, label, width = '100%', height, aspectRatio, radius = radii.xl, fit = 'cover', fallback}: {
  src?: string; label?: string; width?: number | `${number}%`; height?: number | `${number}%`; aspectRatio?: number; radius?: number; fit?: 'cover' | 'contain';
  /** Shown in a designed tile when there is no image: never an empty frame or a numbered circle. */
  fallback?: string;
}) {
  const colors = usePalette(), uri = mediaSource(src);
  // An image that no longer loads (an expired cover, a removed file) shows the placeholder instead.
  const [failed, setFailed] = useState<string | null>(null);
  if (uri && failed !== uri) return <FeedImage src={uri} label={label} width={width} height={height} aspectRatio={aspectRatio} radius={radius} fit={fit} onError={() => setFailed(uri)}/>;
  return <View accessibilityLabel={label} style={[styles.placeholder, {width, height, aspectRatio, borderRadius: radius, backgroundColor: colors.inset}]}>
    {fallback ? <Label text={fallback.slice(0, 1).toUpperCase()} variant="heading-xl" tone="tertiary"/> : null}
  </View>;
}

export function Chip({text, icon}: {text: string; icon?: ReactNode}) {
  return <View style={[styles.chip, {backgroundColor: usePalette().subtle}]}>{icon}<Label text={text} variant="body-sm" tone="tertiary" lines={1}/></View>;
}

export function Dots({count, index}: {count: number; index: number}) {
  const colors = usePalette();
  if (count < 2) return null;
  return <View accessible accessibilityLabel={`${index + 1} / ${count}`} style={styles.dots}>
    {Array.from({length: count}, (_, i) => <View key={i} style={[styles.dot, {backgroundColor: i === index ? colors.ink : colors.control}]}/>)}
  </View>;
}

/** The action buttons (the preset's children) side by side, sharing the width. */
export function ActionRow({children}: {children?: ReactNode}) {
  const buttons = Children.toArray(children);
  if (!buttons.length) return null;
  return <View style={styles.actions}>{buttons.map((button, i) => <View key={i} style={styles.action}>{button}</View>)}</View>;
}

const styles = StyleSheet.create({
  shell: {gap: 8},
  frame: {borderRadius: radii['3xl'], padding: 12, gap: 12, overflow: 'hidden'},
  inShell: {padding: 0, borderRadius: 0, backgroundColor: 'transparent'},
  placeholder: {alignItems: 'center', justifyContent: 'center', overflow: 'hidden'},
  chip: {flexDirection: 'row', alignItems: 'center', gap: 4, paddingHorizontal: 4, paddingVertical: 2, borderRadius: radii.base},
  dots: {flexDirection: 'row', alignItems: 'center', justifyContent: 'center', gap: 8, alignSelf: 'center'},
  dot: {width: 6, height: 6, borderRadius: 3},
  actions: {flexDirection: 'row', gap: 8},
  action: {flex: 1, minWidth: 0},
});
