import React, {useEffect, type ReactNode} from 'react';
import {View} from 'react-native';
import {Button, IconButton, SmoothSurface, TakuText, radius, space, useTakuTheme, type ButtonProps} from '../design-system';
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
 * A one-time code to type on another page: large and spaced, with a copy button beside it. It is
 * kept out of screenshots and the recents preview while it shows ([holdSecureScreen]).
 */
export function CodeTile({code, copyLabel, onCopy}: {code: string; copyLabel: string; onCopy?: () => void}) {
  const {colors} = useTakuTheme();
  useEffect(() => holdSecureScreen(), []);
  return <SmoothSurface fill={colors.fills.controlBackground} radius={radius.compactCards}
    style={{flexDirection: 'row', alignItems: 'center', gap: space.tight, paddingVertical: space.tight, paddingLeft: space.standard, paddingRight: space.tight}}>
    <TakuText variant="title/24-compact" selectable accessibilityLabel={code.split('').join(' ')}
      style={{flex: 1, letterSpacing: 3}}>{code}</TakuText>
    {onCopy ? <IconButton icon="copy" hierarchy="tertiary" accessibilityLabel={copyLabel} onPress={onCopy} /> : null}
  </SmoothSurface>;
}
