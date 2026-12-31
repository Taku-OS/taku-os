import React, {type ReactNode} from 'react';
import {ActivityIndicator, Linking, Pressable, StyleSheet, Text, View} from 'react-native';
import {containsCjk, content, main, radii, shell, surface, textStyle, type TextVariant, type Tone} from './feedTokens';
import {CardThemeContext, palette, toneColor, useCardTheme, usePalette} from './cardTheme';
import {hasLinks, linkRuns} from '../chat/replyLinks';

export function FeedText({text, variant = 'body-md', tone = 'primary', lines, selectable, flex, accessibilityRole, links}: {
  text: string; variant?: TextVariant; tone?: Tone; lines?: number; selectable?: boolean; flex?: number; accessibilityRole?: 'header';
  /** Web links in the text (`[label](url)`, bare URLs) show their label and open on tap: a chat reply's lines. */
  links?: boolean;
}) {
  const runs = links ? linkRuns(text) : null, theme = useCardTheme();
  return <Text accessibilityRole={accessibilityRole} numberOfLines={lines} selectable={selectable} style={[textStyle(variant, containsCjk(text)), {color: toneColor(tone, theme)},
    flex != null ? {flex, minWidth: 0} : null]}>
    {runs && hasLinks(runs) ? runs.map((run, index) => run.url
      ? <Text key={index} accessibilityRole="link" accessibilityHint={run.url} suppressHighlighting={false} style={styles.link}
        onPress={() => { void Linking.openURL(run.url!).catch(() => {}); }}>{run.text}</Text>
      : run.text) : text}
  </Text>;
}

export function FeedSurface({kind, children}: {kind: 'card' | 'control'; children: ReactNode}) {
  const dark = useCardTheme() === 'dark' ? {backgroundColor: palette.dark.card} : null;
  return <View style={[kind === 'control' ? styles.surfaceControl : styles.surfaceCard, dark]}>{children}</View>;
}
export function FeedButton({label, variant = 'secondary', size = 'lg', busy, disabled, onPress}: {
  label: string; variant?: 'primary' | 'secondary'; size?: 'lg' | 'md'; busy?: boolean; disabled?: boolean; onPress: () => void;
}) {
  const theme = useCardTheme();
  const primary = variant === 'primary', inverse = theme === 'dark' ? !primary : primary;
  const ink = inverse ? main.surface : main.foreground;
  const background = theme === 'dark' ? (primary ? main.surface : surface[200]) : (primary ? main.foreground : content[200]);
  return <Pressable accessibilityRole="button" accessibilityLabel={label} accessibilityState={{busy, disabled: disabled || busy}} disabled={disabled || busy} onPress={onPress}
    style={({pressed}) => [styles.button, size === 'md' ? styles.buttonMd : styles.buttonLg, {backgroundColor: background},
      (pressed || busy) && styles.pressed, disabled && styles.disabled]}>
    {/* The label keeps the button's own ink whatever the card's theme. */}
    <CardThemeContext.Provider value="light">
      {busy ? <ActivityIndicator size={size === 'md' ? 12 : 16} color={ink}/> : null}
      <FeedText text={label} variant={size === 'md' ? 'body-md' : 'body-lg'} tone={inverse ? 'inverse' : 'foreground'} lines={1}/>
    </CardThemeContext.Provider>
  </Pressable>;
}
export function FeedPressable({label, onPress, children}: {label: string; onPress: () => void; children: ReactNode}) {
  return <Pressable accessibilityRole="button" accessibilityLabel={label} onPress={onPress}
    style={({pressed}) => pressed && styles.pressed}>{children}</Pressable>;
}
export function FeedStatus({text, state, children}: {text: string; state: 'info' | 'pending' | 'error'; children?: ReactNode}) {
  const ink = toneColor('secondary', useCardTheme());
  return <View accessibilityRole={state === 'error' ? 'alert' : undefined} accessibilityLiveRegion="polite" accessibilityState={{busy: state === 'pending'}} style={[styles.status, {backgroundColor: usePalette().subtle}]}>
    <View style={styles.statusRow}>{state === 'pending' ? <ActivityIndicator size="small" color={ink}/> : null}
      <FeedText text={text} variant="body-sm" tone="secondary" flex={1}/></View>{children}
  </View>;
}

const styles = StyleSheet.create({
  link: {textDecorationLine: 'underline'},
  surfaceCard: {...shell.card, overflow: 'hidden'}, surfaceControl: {...shell.control, height: undefined, minHeight: shell.control.height, overflow: 'hidden'},
  button: {flexDirection: 'row', alignSelf: 'stretch', alignItems: 'center', justifyContent: 'center', gap: 4, borderRadius: radii.full, overflow: 'hidden', paddingHorizontal: 12},
  buttonLg: {height: 40}, buttonMd: {height: 32}, pressed: {opacity: 0.6}, disabled: {opacity: 0.4},
  status: {paddingHorizontal: 12, paddingVertical: 8, borderRadius: radii.xl, gap: 8, minWidth: 0},
  statusRow: {flexDirection: 'row', alignItems: 'center', gap: 8},
});
