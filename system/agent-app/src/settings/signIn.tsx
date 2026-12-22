import React, {useEffect, type ReactNode} from 'react';
import {Pressable, View} from 'react-native';
import {Button, IconButton, SmoothSurface, TakuText, hitSlopFor, opacity, radius, space, useTakuTheme, type ButtonProps} from '../design-system';
import {holdSecureScreen} from '../native/agent';
import * as Clipboard from 'expo-clipboard';
import {FormCard, useSettings} from './kit';
import {RefreshMark} from './SignInMarks';

/*
 * The sign-in steps' shared look (Taku account, ChatGPT, runtime subscriptions, Gemini): one short
 * line, at most one main button and one other choice, then small links for going back and for the
 * alternative. A step shows only what that step needs.
 */

/**
 * One step of a sign-in in the Settings form card: [line] on top, then the step's controls. A step
 * that reports a problem with the account (a failed sign-in, an unreadable status) passes [refresh]:
 * a small gray icon beside the line that asks the runtime to check the account again.
 */
export function SignInStep({title, line, tone = 'secondary', refresh, children}: {
  title?: string; line?: string; tone?: 'secondary' | 'destructive'; refresh?: {label: string; disabled?: boolean; onPress: () => void};
  children?: ReactNode;
}) {
  const text = line ? <TakuText variant="body/16-24" color={tone} accessibilityLiveRegion="polite" style={{flex: 1}}>{line}</TakuText> : null;
  return <FormCard title={title}>
    {refresh ? <View style={{flexDirection: 'row', alignItems: 'flex-start', gap: space.tight}}>
      {text ?? <View style={{flex: 1}} />}
      <RefreshButton {...refresh} />
    </View> : text}
    {children}
  </FormCard>;
}

/** The small gray refresh icon (Lucide refresh-cw) with a full touch target around it. */
function RefreshButton({label, disabled = false, onPress}: {label: string; disabled?: boolean; onPress: () => void}) {
  const {colors} = useTakuTheme();
  const extent = 24;
  return <Pressable onPress={onPress} disabled={disabled} accessibilityRole="button" accessibilityLabel={label} accessibilityState={{disabled}}
    hitSlop={hitSlopFor(extent)} style={({pressed}) => ({width: extent, height: extent, alignItems: 'center', justifyContent: 'center',
      opacity: disabled ? opacity.disabled : pressed ? opacity.pressed : 1})}>
    <RefreshMark color={colors.icons.quaternary} size={18} />
  </Pressable>;
}

/** A step's full-width button (Primary for its main action, Secondary for the other choice). */
export function StepButton(props: Omit<ButtonProps, 'fill'>) {
  return <Button {...props} fill style={[{flexBasis: 'auto'}, props.style]} />;
}

/** A small text action under a step's buttons. */
export function StepLink(props: Omit<ButtonProps, 'hierarchy' | 'size' | 'fill'>) {
  return <Button {...props} hierarchy="tertiary" size="compact" />;
}

/** Going back (or cancelling) on the left, the alternative on the right. */
export function StepLinks({left, right}: {left?: ReactNode; right?: ReactNode}) {
  return <View style={{flexDirection: 'row', justifyContent: 'space-between', alignItems: 'center'}}>
    {left ?? <View />}{right ?? null}
  </View>;
}

/** A step's problem, read out as it appears. */
export function ErrorLine({text}: {text: string}) {
  return text ? <TakuText variant="caption/12-compact" color="destructive" accessibilityLiveRegion="polite">{text}</TakuText> : null;
}

/** Copies a code or link and confirms it with [done] (already translated). */
export function useCopy() {
  const {toast} = useSettings();
  return (value: string, done: string) => void Clipboard.setStringAsync(value).then(() => toast(done), () => undefined);
}

/**
 * A one-time code to type on another page: large and spaced, with a copy button beside it. TalkBack
 * reads [label] (what the code is for) before its characters. It is kept out of screenshots and the
 * recents preview while it shows ([holdSecureScreen]).
 */
export function CodeTile({code, label, copyLabel, onCopy}: {code: string; label: string; copyLabel: string; onCopy?: () => void}) {
  const {colors} = useTakuTheme();
  useEffect(() => holdSecureScreen(), []);
  return <SmoothSurface fill={colors.fills.controlBackground} radius={radius.compactCards}
    style={{flexDirection: 'row', alignItems: 'center', gap: space.tight, paddingVertical: space.tight, paddingLeft: space.standard, paddingRight: space.tight}}>
    <TakuText variant="title/24-compact" selectable accessibilityLabel={`${label}: ${code.split('').join(' ')}`}
      style={{flex: 1, letterSpacing: 3}}>{code}</TakuText>
    {onCopy ? <IconButton icon="copy" hierarchy="tertiary" accessibilityLabel={copyLabel} onPress={onCopy} /> : null}
  </SmoothSurface>;
}
