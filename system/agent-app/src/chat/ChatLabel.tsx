/** The conversation's text and colour roles, shared by the chat screen and the cards it holds. */
import React from 'react';
import {StyleSheet, Text, View, type TextProps} from 'react-native';
import {colors as baseColors, containsChinese, typography, type TypeRole} from '../theme';
import {chatColors, themed} from './chatTheme';

export const chatInk = themed(() => ({...baseColors, ink: chatColors.textPrimary, secondary: chatColors.textSecondary,
  muted: chatColors.textTertiary, border: chatColors.hairline, subtle: chatColors.fillControl,
  control: chatColors.fillControl, surface: chatColors.surfaceRaised, page: chatColors.backdropFallback,
  error: chatColors.textError, errorSurface: chatColors.errorSurface}));

export function Label({children, role = 'body', style, ...props}: Omit<TextProps, 'role'> & {role?: TypeRole}) {
  const value = typeof children === 'string' ? children : '';
  return <Text {...props} style={[typography(role, containsChinese(value)), {color: chatInk.ink}, style]}>{children}</Text>;
}

/** The 6 dp dot before a card's heading. */
export function StatusDot({color}: {color: string}) {
  return <View style={[styles.dot, {backgroundColor: color}]}/>;
}

const styles = StyleSheet.create({dot: {width: 6, height: 6, borderRadius: 3, flexShrink: 0}});
