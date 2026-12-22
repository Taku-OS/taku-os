import React, {useEffect, type ReactNode} from 'react';
import {Pressable, View} from 'react-native';
import {Button, SmoothSurface, TakuText, opacity, radius, space, useTakuTheme, type ButtonProps} from '../design-system';
import {holdSecureScreen} from '../native/agent';
import {FormCard} from './kit';

/*
 * The sign-in steps' shared look (Taku account, ChatGPT, runtime subscriptions, Gemini): one short
 * line, at most one main button and one other choice, then small links for going back and for the
 * alternative. A step shows only what that step needs.
 */

/** One step of a sign-in in the Settings form card: [line] on top, then the step's controls. */
export function SignInStep({title, line, tone = 'secondary', children}: {
  title?: string; line?: string; tone?: 'secondary' | 'destructive'; children?: ReactNode;
}) {
  return <FormCard title={title}>
    {line ? <TakuText variant="body/16-24" color={tone} accessibilityLiveRegion="polite">{line}</TakuText> : null}
    {children}
  </FormCard>;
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

/**
 * A one-time code to type on another page: large, spaced, and copied with a tap. It is kept out of
 * screenshots and the recents preview while it shows ([holdSecureScreen]).
 */
export function CodeTile({code, hint, onCopy}: {code: string; hint: string; onCopy?: () => void}) {
  const {colors} = useTakuTheme();
  useEffect(() => holdSecureScreen(), []);
  return <Pressable onPress={onCopy} disabled={!onCopy} accessibilityRole={onCopy ? 'button' : undefined}
    accessibilityLabel={`${code.split('').join(' ')}. ${hint}`} style={({pressed}) => ({opacity: pressed ? opacity.pressed : 1})}>
    <SmoothSurface fill={colors.fills.controlBackground} radius={radius.compactCards}
      style={{paddingVertical: space.standard, paddingHorizontal: space.standard, alignItems: 'center', gap: space.tight}}>
      <TakuText variant="title/24-compact" selectable={!onCopy} style={{letterSpacing: 3}}>{code}</TakuText>
      <TakuText variant="caption/12-compact" color="secondary">{hint}</TakuText>
    </SmoothSurface>
  </Pressable>;
}
