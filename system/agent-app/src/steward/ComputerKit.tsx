/**
 * The pieces My projects' computer screens are built from, in the session list's language: a soft
 * glass tray of white 16 dp tiles 7 dp apart and 8 dp in, a 22 dp glass drawer that opens in
 * place, the account chip, and the 8 dp inner boxes (commands, codes, fields) that sit concentric
 * inside a tile.
 */
import React from 'react';
import {ActivityIndicator, Pressable, StyleSheet, Text, View, type ScrollView, type StyleProp, type TextInput, type ViewStyle} from 'react-native';
import {Icon, ProjectsMark, type IconName} from './icons';
import {AutoHeight, Chevron} from './Motion';
import {TILE} from './presentation.ts';
import type {PromptPart, Tone} from './relayFlow.ts';
import {v4} from './SessionCards';
import {Dot, IconButton, ink, type, ui} from './ui';

export const kitInk = {drawer: '#5B677A', prompt: '#EEF1F5', field: '#F1F3F6', promptText: '#2C3440', excerpt: '#4A5260', avatar: '#3F4A5D'} as const;

export const toneColor = (tone: Tone): string => tone === 'ok' ? ink.ok : tone === 'wait' ? ink.orange : ink.tertiary;

/** The page title row every My projects screen shares; [right] is a 44 dp control or its space. */
export function PageHead({title, right}: {title: string; right?: React.ReactNode}) {
  return <View style={kit.head}>
    <Text accessibilityRole="header" style={type(24, 'display', ink.primary, 1.05)}>{title}</Text>
    {right ?? <View style={{width: 44, height: 44}}/>}
  </View>;
}

export interface PageMenuItem {label: string; icon: IconName; run: () => void}

/** The ··· menu under the title: tapping outside closes it. */
export function PageMenu({items, onClose}: {items: PageMenuItem[]; onClose: () => void}) {
  return <>
    <Pressable style={StyleSheet.absoluteFill} onPress={onClose} accessibilityLabel="Close menu"/>
    <View accessibilityRole="menu" style={kit.menu}>
      {items.map(item => <Pressable key={item.label} accessibilityRole="menuitem" onPress={() => { onClose(); item.run(); }}
        style={({pressed}) => [kit.menuItem, pressed && {backgroundColor: 'rgba(0,0,0,0.05)'}]}>
        <Icon name={item.icon} size={18} color={ink.secondary}/>
        <Text style={type(15, 'regular')}>{item.label}</Text>
      </Pressable>)}
    </View>
  </>;
}

export function Tray({children, style}: {children: React.ReactNode; style?: StyleProp<ViewStyle>}) {
  return <View style={[kit.tray, style]}>{children}</View>;
}

export function Tile({children, style}: {children: React.ReactNode; style?: StyleProp<ViewStyle>}) {
  return <View style={[kit.tile, style]}>{children}</View>;
}

export function SectionHead({title, count, right, rightTone}: {title: string; count?: number; right?: string; rightTone?: string}) {
  return <View style={kit.sec}>
    <Text style={type(14, 'semibold', ink.sectionInk, 1.3)}>{title}</Text>
    {count !== undefined ? <Text style={type(13, 'regular', ink.sectionCount, 1.3)}>{count}</Text> : null}
    <View style={{flex: 1}}/>
    {right ? <Text style={[type(12.5, 'regular', rightTone ?? ink.tertiary, 1.4), kit.tabular]}>{right}</Text> : null}
  </View>;
}

/** Who is signed in: a masked email, or just "Taku account" when the account can't be read. */
export function AccountChip({account}: {account: {initial: string; label: string} | null}) {
  return <View style={kit.chip} accessibilityLabel={account ? `Signed in as ${account.label}, Taku account` : 'Taku account'}>
    {account ? <View style={kit.avatar}><Text style={type(11.5, 'semibold', '#FFFFFF', 1)}>{account.initial}</Text></View> : <ProjectsMark size={22}/>}
    {account ? <Text numberOfLines={1} style={[type(13.5, 'medium', ink.primary, 1.3), {flexShrink: 1}]}>{account.label}</Text> : null}
    <Text style={type(13, 'regular', account ? ink.tertiary : ink.primary, 1.3)}>Taku account</Text>
  </View>;
}

export function Laptop({size = 40, off}: {size?: number; off?: boolean}) {
  return <View style={[kit.laptop, {width: size, height: size, borderRadius: size * 0.29}, off && {opacity: 0.6}]}>
    <Icon name="laptop" size={Math.round(size * 0.55)} color={ink.secondary}/>
  </View>;
}

/** A computer's line in a tile: laptop, name, status dot and line, and whatever ends the row. */
export function ComputerLine({name, status, tone, trailing, onPress, expanded}: {
  name: string; status: string; tone: Tone; trailing?: React.ReactNode; onPress?: () => void; expanded?: boolean;
}) {
  const body = <>
    <Laptop off={tone === 'idle'}/>
    <View style={{flex: 1, minWidth: 0}}>
      <Text numberOfLines={1} style={type(15.5, 'medium', ink.primary, 1.3)}>{name}</Text>
      <View style={[ui.row, {gap: 6, marginTop: 2}]}>
        <Dot color={toneColor(tone)}/>
        <Text numberOfLines={1} style={[type(13, 'regular', ink.secondary, 1.35), {flexShrink: 1}]}>{status}</Text>
      </View>
    </View>
    {trailing}
  </>;
  if (!onPress) return <View style={kit.line}>{body}</View>;
  return <Pressable accessibilityRole="button" accessibilityState={{expanded}} accessibilityLabel={`${name}, ${status}`} onPress={onPress}
    style={({pressed}) => [kit.line, pressed && {opacity: 0.75}]}>{body}</Pressable>;
}

/** A 44 dp glass bar: a link to another screen ([onPress]) or a drawer that opens in place ([open]). */
export function GlassDrawer({icon, title, open, onPress, children, style}: {
  icon: IconName; title: string; open?: boolean; onPress: () => void; children?: React.ReactNode; style?: StyleProp<ViewStyle>;
}) {
  const drawer = open !== undefined;
  return <View style={[kit.drawer, style]}>
    <Pressable accessibilityRole="button" accessibilityState={drawer ? {expanded: open} : undefined} accessibilityLabel={title}
      onPress={onPress} style={({pressed}) => [kit.bar, pressed && {opacity: 0.75}]}>
      <Icon name={icon} size={17} color={kitInk.drawer} strokeWidth={1.9}/>
      <Text style={[type(14, 'semibold', ink.sectionInk, 1.3), {flex: 1}]}>{title}</Text>
      {drawer ? <Chevron open={!!open} color={kitInk.drawer}/> : <Icon name="chevronRight" size={16} color={kitInk.drawer} strokeWidth={2}/>}
    </Pressable>
    {drawer ? <Opening open={!!open}><View style={kit.drawerBody}>{children}</View></Opening> : null}
  </View>;
}

/** Content that grows in when [open] turns on and folds away when it turns off. */
export function Opening({open, children}: {open: boolean; children: React.ReactNode}) {
  const [mounted, setMounted] = React.useState(open);
  if (open && !mounted) setMounted(true);
  if (!mounted) return null;
  return <AutoHeight appear={open} leaving={!open} onLeft={() => setMounted(false)}>{children}</AutoHeight>;
}

export function Hairline({style}: {style?: StyleProp<ViewStyle>}) {
  return <View style={[kit.hair, style]}/>;
}

/** A shell command in an 8 dp box with its copy button. */
export function CommandBox({command, copied, onCopy, style}: {command: string; copied: boolean; onCopy: () => void; style?: StyleProp<ViewStyle>}) {
  return <View style={[kit.cmd, style]}>
    <Text selectable style={[type(13, 'mono', kitInk.promptText, 1.3), {flex: 1}]}>{command}</Text>
    <IconButton icon={copied ? 'check' : 'copy'} size={36} color={copied ? ink.okInk : ink.primary} label={copied ? 'Copied' : 'Copy command'} onPress={onCopy}/>
  </View>;
}

/** A prompt clamped to two lines in an 8 dp box; a tap shows all of it. */
export function Excerpt({parts, open, onToggle}: {parts: PromptPart[]; open: boolean; onToggle: () => void}) {
  return <AutoHeight changeKey={open}>
    <Pressable accessibilityRole="button" accessibilityState={{expanded: open}} accessibilityLabel={open ? 'Show less of the prompt' : 'Show the whole prompt'}
      onPress={onToggle} style={kit.excerpt}>
      <Text numberOfLines={open ? undefined : 2} style={type(12, 'mono', kitInk.excerpt, 1.5)}>
        {parts.map((part, index) => part.strong ? <Text key={index} style={kit.strong}>{part.text}</Text> : part.text)}
      </Text>
    </Pressable>
  </AutoHeight>;
}

export function StepBadge({n, state}: {n: number; state: 'todo' | 'active' | 'done'}) {
  return <View style={[kit.badge, state === 'done' && {backgroundColor: ink.okFill}]}>
    {state === 'done' ? <Icon name="check" size={15} color={ink.okInk} strokeWidth={2.2}/>
      : state === 'active' ? <ActivityIndicator size="small" color={ink.secondary}/>
      : <Text style={[type(13, 'semibold', ink.secondary, 1), kit.tabular]}>{n}</Text>}
  </View>;
}

export function RunTag({label}: {label: string}) {
  return <View style={kit.tag}><Text style={type(12, 'medium', v4.runInk, 1.2)}>{label}</Text></View>;
}

/** Quiet text buttons under a block (Enter a code instead · Cancel). */
export function MinorActions({actions}: {actions: {label: string; onPress: () => void}[]}) {
  return <View style={kit.minor}>
    {actions.map(action => <Pressable key={action.label} accessibilityRole="button" onPress={action.onPress}
      style={({pressed}) => [kit.minorButton, pressed && {backgroundColor: 'rgba(0,0,0,0.05)', transform: [{scale: 0.97}]}]}>
      <Text style={type(13.5, 'medium', ink.secondary, 1.3)}>{action.label}</Text>
    </Pressable>)}
  </View>;
}

/** One action inside a tile: icon, title (and its consequence), an optional value and chevron. */
export function ActionRow({icon, title, detail, value, danger, chevron, onPress, disabled}: {
  icon: IconName; title: string; detail?: string; value?: string; danger?: boolean; chevron?: boolean; onPress: () => void; disabled?: boolean;
}) {
  return <Pressable accessibilityRole="button" accessibilityLabel={title} onPress={onPress} disabled={disabled}
    style={({pressed}) => [kit.act, pressed && {backgroundColor: 'rgba(0,0,0,0.04)'}, disabled && {opacity: 0.45}]}>
    <View style={{width: 24, alignItems: 'center'}}><Icon name={icon} size={20} color={danger ? ink.del : ink.secondary}/></View>
    <View style={{flex: 1, minWidth: 0}}>
      <Text style={type(15, 'medium', danger ? ink.del : ink.primary, 1.4)}>{title}</Text>
      {detail ? <Text style={type(13, 'regular', ink.secondary, 1.35)}>{detail}</Text> : null}
    </View>
    {value ? <Text style={[type(13, 'regular', ink.tertiary, 1.35), kit.tabular]}>{value}</Text> : null}
    {chevron ? <Icon name="chevronRight" size={18} color={ink.tertiary}/> : null}
  </Pressable>;
}

export function Waiting({text}: {text: string}) {
  return <View accessibilityLiveRegion="polite" style={[ui.row, {gap: 8, justifyContent: 'center', marginTop: 10}]}>
    <ActivityIndicator size="small" color={ink.secondary}/>
    <Text style={type(13, 'regular', ink.secondary, 1.35)}>{text}</Text>
  </View>;
}

type ScrollHandle = React.RefObject<React.ComponentRef<typeof ScrollView> | null>;

/** Brings a focused field above the keyboard inside the page's scroll, once the keyboard has opened. */
export function revealField(scroll: ScrollHandle, field: React.ComponentRef<typeof TextInput> | null) {
  setTimeout(() => {
    const container = scroll.current?.getInnerViewRef();
    if (!container || !field) return;
    field.measureLayout(container, (_x, y) => scroll.current?.scrollTo({y: Math.max(0, y - 160), animated: true}));
  }, 250);
}

export const kit = StyleSheet.create({
  head: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', minHeight: 52, paddingTop: 6, paddingLeft: 18, paddingRight: 12},
  menu: {position: 'absolute', top: 52, right: 12, minWidth: 228, padding: 6, borderRadius: 20, backgroundColor: 'rgba(255,255,255,0.98)',
    shadowColor: '#14202D', shadowOpacity: 0.28, shadowRadius: 24, shadowOffset: {width: 0, height: 14}, elevation: 12},
  menuItem: {flexDirection: 'row', alignItems: 'center', gap: 12, minHeight: 46, paddingHorizontal: 12, borderRadius: 14},
  tray: {padding: TILE.inset, gap: TILE.gap, borderRadius: TILE.trayRadius, backgroundColor: v4.tray, borderWidth: 1, borderColor: v4.trayEdge},
  tile: {padding: 8, borderRadius: TILE.radius, backgroundColor: '#FFFFFF', borderWidth: 1, borderColor: v4.tileEdge,
    shadowColor: '#283E60', shadowOpacity: 0.08, shadowRadius: 6, shadowOffset: {width: 0, height: 2}, elevation: 1},
  sec: {flexDirection: 'row', alignItems: 'baseline', gap: 8, marginTop: 18, marginBottom: 8, marginHorizontal: 4},
  tabular: {fontVariant: ['tabular-nums']},
  chip: {flexDirection: 'row', alignItems: 'center', gap: 8, alignSelf: 'flex-start', maxWidth: '100%', height: 36, marginTop: 6, paddingLeft: 7, paddingRight: 14,
    borderRadius: 18, backgroundColor: 'rgba(255,255,255,0.62)'},
  avatar: {width: 22, height: 22, borderRadius: 11, backgroundColor: kitInk.avatar, alignItems: 'center', justifyContent: 'center'},
  laptop: {backgroundColor: kitInk.prompt, alignItems: 'center', justifyContent: 'center'},
  line: {flexDirection: 'row', alignItems: 'center', gap: 12, minHeight: 48, paddingTop: 2, paddingBottom: 2, paddingLeft: 2, paddingRight: 4},
  drawer: {borderRadius: 22, backgroundColor: 'rgba(255,255,255,0.52)', borderWidth: 1, borderColor: 'rgba(255,255,255,0.55)', overflow: 'hidden'},
  bar: {flexDirection: 'row', alignItems: 'center', gap: 8, height: 44, paddingLeft: 15, paddingRight: 13},
  drawerBody: {paddingHorizontal: TILE.inset - 1, paddingBottom: TILE.inset - 1, gap: TILE.gap},
  hair: {height: 1, backgroundColor: ink.hairline},
  cmd: {flexDirection: 'row', alignItems: 'center', gap: 4, minHeight: 44, paddingLeft: 14, paddingRight: 4, borderRadius: 8, backgroundColor: kitInk.prompt},
  excerpt: {marginTop: 8, paddingHorizontal: 12, paddingVertical: 10, borderRadius: 8, backgroundColor: kitInk.prompt},
  strong: {fontFamily: 'TakuCode', color: ink.primary, fontWeight: '700'},
  codeBar: {flexDirection: 'row', alignItems: 'baseline', justifyContent: 'space-between', paddingHorizontal: 14, paddingVertical: 12, borderRadius: 8,
    backgroundColor: kitInk.field},
  badge: {width: 28, height: 28, borderRadius: 14, alignItems: 'center', justifyContent: 'center', backgroundColor: kitInk.field},
  tag: {height: 22, paddingHorizontal: 8, borderRadius: 11, justifyContent: 'center', backgroundColor: v4.runFill},
  minor: {flexDirection: 'row', justifyContent: 'center', gap: 4, marginTop: 4},
  minorButton: {minHeight: 40, paddingHorizontal: 12, borderRadius: 20, justifyContent: 'center'},
  act: {flexDirection: 'row', alignItems: 'center', gap: 12, minHeight: 48, paddingVertical: 8, paddingHorizontal: 6, borderRadius: 8},
  // Inputs inside a tile or card: the 8 dp inner radius, concentric with the 16 dp tile.
  field: {minHeight: 48, paddingHorizontal: 14, borderRadius: 8, backgroundColor: kitInk.field, ...type(15, 'regular')},
  sixDigits: {...type(20, 'mono', ink.primary, 1.2), letterSpacing: 3.6, textAlign: 'center'},
  deviceCode: {...type(17, 'mono', ink.primary, 1.2), letterSpacing: 1.4},
  fingerprint: {marginTop: 8, paddingHorizontal: 12, paddingVertical: 10, borderRadius: 8, backgroundColor: kitInk.prompt},
  px: {paddingHorizontal: 6},
});
