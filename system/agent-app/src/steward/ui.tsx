/**
 * Direction A primitives: Hanken Grotesk body, Space Grotesk display, JetBrains Mono for code,
 * charcoal primary pills, soft secondary pills and orange reserved for what needs a person.
 */
import React from 'react';
import {ActivityIndicator, Pressable, StyleSheet, Text, View, type StyleProp, type TextStyle, type ViewStyle} from 'react-native';
import {Icon, type IconName} from './icons';
import {ink, stewardStyles} from './palette.ts';
import {statusColor} from './presentation.ts';
import type {SessionStatus} from './contract.ts';

export {ink};

type Weight = 'regular' | 'medium' | 'semibold' | 'display' | 'mono';
const FAMILY: Record<Weight, string> = {regular: 'TakuBody', medium: 'TakuBodyMedium', semibold: 'TakuBodySemiBold', display: 'TakuDisplay', mono: 'TakuCode'};

export function type(size: number, weight: Weight = 'regular', color: string = ink.primary, lineHeight = 1.45): TextStyle {
  return {fontFamily: FAMILY[weight], fontSize: size, lineHeight: Math.round(size * lineHeight * 10) / 10, color,
    letterSpacing: weight === 'mono' ? 0 : weight === 'display' ? -size * 0.012 : -size * 0.01, includeFontPadding: false};
}

/** The dot of a session's status; an idle one is as quiet as the ground lets it be. */
export const statusDot = (status: SessionStatus): string => status === 'idle' ? ink.faint : statusColor(status);

export function Dot({status, color, size = 7}: {status?: SessionStatus; color?: string; size?: number}) {
  return <View style={{width: size, height: size, borderRadius: size / 2, backgroundColor: color ?? (status ? statusDot(status) : ink.tertiary)}}/>;
}

/**
 * [minWidth] keeps a pill the same width while its label changes (Connect → spinner → Open), so
 * the row around it never jumps.
 */
export function PillButton({label, onPress, variant = 'primary', size = 'md', busy, disabled, icon, trailing, minWidth, style, accessibilityLabel}: {
  label: string; onPress?: () => void; variant?: 'primary' | 'secondary' | 'outline' | 'ghost' | 'danger'; size?: 'sm' | 'md' | 'lg';
  busy?: boolean; disabled?: boolean; icon?: IconName; trailing?: IconName; minWidth?: number; style?: StyleProp<ViewStyle>; accessibilityLabel?: string;
}) {
  const filled = variant === 'primary' || variant === 'danger';
  const color = variant === 'danger' ? '#FFFFFF' : filled ? ink.onInverse : ink.primary;
  const height = size === 'lg' ? 48 : size === 'sm' ? 36 : 44;
  const inset = size === 'sm' ? 14 : 18;
  return <Pressable accessibilityRole="button" accessibilityLabel={accessibilityLabel ?? label} accessibilityState={{busy: !!busy, disabled: !!(disabled || busy)}}
    disabled={disabled || busy} onPress={onPress}
    style={({pressed}) => [ui.pill, {minHeight: height, minWidth, paddingHorizontal: inset}, icon && !busy && {paddingLeft: inset - 2},
      variant === 'primary' && ui.primary, variant === 'secondary' && ui.secondary, variant === 'outline' && ui.outline, variant === 'danger' && ui.danger,
      pressed && !disabled && {opacity: 0.86, transform: [{scale: 0.97}]}, disabled && !busy && {opacity: 0.45}, style]}>
    {busy ? <ActivityIndicator size="small" color={color}/> : <>
      {icon ? <Icon name={icon} size={size === 'sm' ? 16 : 18} color={color} strokeWidth={size === 'sm' ? 2 : 1.8}/> : null}
      <Text numberOfLines={1} style={type(size === 'sm' ? 14 : 15.5, 'medium', color, 1.2)}>{label}</Text>
      {trailing ? <Icon name={trailing} size={17} color={color} strokeWidth={2}/> : null}
    </>}
  </Pressable>;
}

export function IconButton({icon, onPress, label, size = 44, fill, color = ink.primary, style}: {
  icon: IconName; onPress: () => void; label: string; size?: number; fill?: string; color?: string; style?: StyleProp<ViewStyle>;
}) {
  return <Pressable accessibilityRole="button" accessibilityLabel={label} onPress={onPress} hitSlop={6}
    style={({pressed}) => [{width: size, height: size, borderRadius: size / 2, alignItems: 'center', justifyContent: 'center', backgroundColor: fill}, pressed && {opacity: 0.7}, style]}>
    <Icon name={icon} size={Math.round(size * 0.5)} color={color}/>
  </Pressable>;
}

export function Toggle({value, onChange, disabled, label}: {value: boolean; onChange: (next: boolean) => void; disabled?: boolean; label: string}) {
  return <Pressable accessibilityRole="switch" accessibilityLabel={label} accessibilityState={{checked: value, disabled}} disabled={disabled}
    onPress={() => onChange(!value)} hitSlop={8} style={[ui.switch, !value && ui.switchOff, disabled && {opacity: 0.5}]}>
    <View style={[ui.knob, {left: value ? 19 : 3}]}/>
  </Pressable>;
}

export function DiffNumbers({added, removed, size = 13}: {added: number; removed: number; size?: number}) {
  return <Text style={type(size, 'mono', ink.okInk, 1.3)}>+{added}<Text style={{color: ink.del}}>{`  −${removed}`}</Text></Text>;
}

export function SectionLabel({title, count}: {title: string; count?: number}) {
  return <View style={ui.section}>
    <Text style={type(14, 'semibold', ink.sectionInk, 1.3)}>{title}</Text>
    {count !== undefined ? <Text style={type(13, 'regular', ink.sectionCount, 1.3)}>{count}</Text> : null}
  </View>;
}

export function Notice({text, tone = 'info', action, onAction}: {text: string; tone?: 'info' | 'error'; action?: string; onAction?: () => void}) {
  return <View style={[ui.notice, tone === 'error' && ui.noticeError]}>
    <Icon name={tone === 'error' ? 'alert' : 'refresh'} size={16} color={tone === 'error' ? ink.del : ink.secondary}/>
    <Text style={[type(13.5, 'regular', tone === 'error' ? ink.errorText : ink.secondary, 1.35), {flex: 1}]}>{text}</Text>
    {action && onAction ? <Pressable onPress={onAction} hitSlop={8}><Text style={type(13.5, 'medium', ink.primary, 1.35)}>{action}</Text></Pressable> : null}
  </View>;
}

export const ui = stewardStyles(() => StyleSheet.create({
  pill: {flexDirection: 'row', alignItems: 'center', justifyContent: 'center', gap: 6, borderRadius: 999},
  primary: {backgroundColor: ink.inverse},
  secondary: {backgroundColor: ink.soft},
  outline: {backgroundColor: ink.dock, borderWidth: 1, borderColor: ink.line},
  danger: {backgroundColor: ink.danger},
  switch: {width: 40, height: 24, borderRadius: 12, backgroundColor: ink.inverse},
  switchOff: {backgroundColor: ink.switchOff},
  knob: {position: 'absolute', top: 3, width: 18, height: 18, borderRadius: 9, backgroundColor: ink.onInverse},
  section: {flexDirection: 'row', alignItems: 'baseline', gap: 8, marginTop: 22, marginBottom: 10, marginHorizontal: 4},
  card: {padding: 16, borderRadius: 24, backgroundColor: ink.card},
  notice: {flexDirection: 'row', alignItems: 'center', gap: 8, paddingHorizontal: 14, paddingVertical: 10, borderRadius: 16, backgroundColor: ink.glassNotice},
  noticeError: {backgroundColor: ink.errorFill},
  row: {flexDirection: 'row', alignItems: 'center'},
}));
