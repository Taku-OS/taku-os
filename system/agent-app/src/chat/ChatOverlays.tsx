/**
 * Shared Chat Polish surfaces: the glass action menu (3-1-2, 3-2-2), centred dialogs (1-2 rename,
 * 3-3 delete) and the 40 dp pill buttons they and the panel detail (3-2-1) use.
 */
import React, {useEffect, useState, type ReactNode} from 'react';
import {useGlassBackdropFrame} from './GlassBackdrop';
import {ActivityIndicator, Animated, KeyboardAvoidingView, Modal, Pressable, StyleSheet, Text, TextInput, View, type StyleProp, type ViewStyle} from 'react-native';
import {ChromeIcon, type ChromeIconName} from './ChromeIcon';
import {GlassRim} from './ChatSurfaces';
import {FloatingControlGlass, TakuThemeProvider} from '../design-system';
import {StatusBar} from 'expo-status-bar';
import {chatColors, chatMotion, chatType, getChatAppearance, themedStyles} from './chatTheme';
import {chatText} from './chatText';
import {containsChinese} from '../theme';

type Language = 'en' | 'zh';

/** [selected] marks the choice in force in a menu of choices (stated to accessibility; give that row the check icon). */
export type MenuItem = {key: string; label: string; icon?: ChromeIconName; destructive?: boolean; dividerBefore?: boolean; disabled?: boolean; selected?: boolean; onPress: () => void};

/** The glass menu's corners (Rounded/3xl); its backdrop blur follows them. */
export const MENU_RADIUS = 24;
export const MENU_WIDTH = 182;

/**
 * 182 dp glass card, 8 dp padding, 24 dp corners; 20 dp icon + Body/lg rows, a Surface/200 rule
 * before Delete. Over a page inside a `GlassBackdropHost` (Figma 3-2-2 GLASS), what lies under the
 * card shows only as a blur.
 */
export function GlassMenu({items, style, testID}: {items: readonly MenuItem[]; style?: StyleProp<ViewStyle>; testID?: string}) {
  const [glassRef, onGlassLayout] = useGlassBackdropFrame(MENU_RADIUS);
  return <View ref={glassRef} onLayout={onGlassLayout} collapsable={false} testID={testID} accessibilityRole="menu" style={[styles.menu, style]}>
    <GlassRim radius={MENU_RADIUS}/>
    {items.map(item => <React.Fragment key={item.key}>
      {item.dividerBefore && <View style={styles.divider}/>}
      <Pressable testID={`menu-${item.key}`} accessibilityRole="menuitem" accessibilityState={{disabled: !!item.disabled, ...(item.selected === undefined ? {} : {selected: item.selected})}} disabled={item.disabled}
        onPress={item.onPress} style={({pressed}) => [styles.menuRow, pressed && styles.pressed, item.disabled && styles.disabled]}>
        {item.icon ? <ChromeIcon name={item.icon} size={20}/> : <View style={styles.iconSpace}/>}
        <Text numberOfLines={1} style={[chatType.bodyLg(containsChinese(item.label)), item.destructive ? styles.destructive : styles.primary]}>{item.label}</Text>
      </Pressable>
    </React.Fragment>)}
  </View>;
}

/** A 40 dp glass circle around a 24 dp icon (title rows, sidebar). */
export function RoundButton({icon, label, onPress, size = 40, iconSize = 24, testID, disabled, expanded, backdropBlurred}: {
  icon: ChromeIconName; label: string; onPress: () => void; size?: number; iconSize?: number;
  testID?: string; disabled?: boolean; expanded?: boolean; backdropBlurred?: boolean;
}) {
  return <Pressable testID={testID} accessibilityRole="button" accessibilityLabel={label} accessibilityState={{disabled: !!disabled, expanded}} disabled={disabled}
    onPress={onPress} hitSlop={4} style={({pressed}) => [styles.round, {width: size, height: size, borderRadius: size / 2}, pressed && styles.pillPressed, disabled && styles.disabled]}>
    <TakuThemeProvider appearance={getChatAppearance()}>
      <FloatingControlGlass diameter={size} backdropBlurred={backdropBlurred}/>
    </TakuThemeProvider>
    <ChromeIcon name={icon} size={iconSize}/>
  </Pressable>;
}

/** The 64 dp title row of the Panels pages (3-1, 3-2-1): a round button each side, Body/lg title centred. */
export function PageHeader({top, title, left, right, children}: {
  top: number; title: string; left: {icon: ChromeIconName; label: string; onPress: () => void; testID?: string};
  right?: {icon: ChromeIconName; label: string; onPress: () => void; testID?: string}; children?: ReactNode;
}) {
  return <View style={[styles.header, {paddingTop: top, height: top + 64}]} pointerEvents="box-none">
    {/* Every chat-styled page sets its own status bar; the app layout's default is dark (issue #52 item 3). */}
    <StatusBar style={getChatAppearance() === 'dark' ? 'light' : 'dark'}/>
    <Text accessibilityRole="header" numberOfLines={1} style={[chatType.bodyLg(containsChinese(title)), styles.primary, styles.headerTitle, {top: top + 20}]}>{title}</Text>
    <RoundButton {...left}/>
    {right ? <RoundButton {...right}/> : <View style={styles.headerSpacer}/>}
    {children}
  </View>;
}

export type PillVariant = 'secondary' | 'primary' | 'destructive';

/**
 * Figma "Medium" button: 40 dp pill; Surface/200 (secondary), Main/Surface/Default (primary), red text (destructive).
 * [busy], its label gives way to a spinner. Android's grows from nothing: a label gone at once would leave the button empty meanwhile.
 */
export function PillButton({label, variant = 'secondary', icon, iconSize = 20, busy, disabled, onPress, style, testID}: {
  label: string; variant?: PillVariant; icon?: ChromeIconName; iconSize?: number; busy?: boolean; disabled?: boolean; onPress: () => void;
  style?: StyleProp<ViewStyle>; testID?: string;
}) {
  const primary = variant === 'primary';
  const color = primary ? chatColors.pillText : variant === 'destructive' ? chatColors.destructive : chatColors.textPrimary;
  const content = <>
    {icon && <ChromeIcon name={icon} size={iconSize} color={color}/>}
    <Text numberOfLines={1} style={[chatType.bodyLg(containsChinese(label)), {color}]}>{label}</Text>
  </>;
  return <Pressable testID={testID} accessibilityRole="button" accessibilityLabel={label} accessibilityState={{disabled: !!disabled || !!busy, busy: !!busy}}
    disabled={disabled || busy} onPress={onPress}
    style={({pressed}) => [styles.pill, primary && styles.pillPrimary, pressed && styles.pillPressed, (disabled || busy) && styles.disabled, style]}>
    {!primary && <GlassRim radius={20}/>}
    {busy ? <><FadingOut style={styles.pillContent}>{content}</FadingOut><ActivityIndicator size="small" color={color} style={StyleSheet.absoluteFill}/></> : content}
  </Pressable>;
}

/** What gives way to something else, from the moment it is put here. */
function FadingOut({children, style}: {children: ReactNode; style: StyleProp<ViewStyle>}) {
  const [shown] = useState(() => new Animated.Value(1));
  useEffect(() => { Animated.timing(shown, {toValue: 0, duration: chatMotion.colorMs, useNativeDriver: true}).start(); }, [shown]);
  return <Animated.View style={[style, {opacity: shown}]}>{children}</Animated.View>;
}

/** 1-2 / 3-3: a 332 dp glass card with 40 dp corners. */
function DialogCard({title, children, testID}: {title: string; children: ReactNode; testID?: string}) {
  return <View testID={testID} accessibilityViewIsModal style={styles.dialog}>
    <View pointerEvents="none" style={styles.dialogGlass}/>
    <GlassRim radius={40}/>
    <Text accessibilityRole="header" style={[chatType.bodyLgMedium(containsChinese(title)), styles.primary, styles.dialogTitle]}>{title}</Text>
    <View style={styles.dialogBody}>{children}</View>
  </View>;
}

/** Puts a dialog's card over the Content/800 scrim, in a window of its own. */
function DialogWindow({title, children, onClose}: {title: string; children: ReactNode; onClose: () => void}) {
  return <Modal transparent animationType="fade" statusBarTranslucent navigationBarTranslucent onRequestClose={onClose}>
    <KeyboardAvoidingView behavior="padding" style={styles.scrim}>
      <Pressable style={StyleSheet.absoluteFill} accessibilityLabel={title} onPress={onClose}/>
      {children}
    </KeyboardAvoidingView>
  </Modal>;
}

export function DialogActions({children}: {children: ReactNode}) {
  return <View style={styles.dialogActions}>{children}</View>;
}

/** Figma 1-2 rename: the current name in a Content/500 field, Cancel and Confirm. */
export function RenameDialog({title, label, initial, language, busy, error, onCancel, onConfirm}: {
  title: string; label: string; initial: string; language: Language; busy: boolean; error: string; onCancel: () => void; onConfirm: (value: string) => void;
}) {
  const t = chatText(language);
  const [value, setValue] = useState(initial);
  const valid = !!value.trim() && value.trim().length <= 120;
  return <DialogWindow title={title} onClose={onCancel}><DialogCard title={title} testID="rename-dialog">
    <TextInput testID="rename-input" value={value} onChangeText={setValue} autoFocus selectTextOnFocus maxLength={120} accessibilityLabel={label}
      editable={!busy} returnKeyType="done" onSubmitEditing={() => { if (valid) onConfirm(value.trim()); }}
      style={[chatType.bodyLg(containsChinese(value)), styles.field]} placeholderTextColor={chatColors.placeholder}/>
    {!!error && <Text accessibilityLiveRegion="polite" style={[chatType.bodyMd(language === 'zh'), styles.error]}>{error}</Text>}
    <DialogActions>
      <PillButton label={t('cancel')} onPress={onCancel} style={styles.grow}/>
      <PillButton testID="rename-confirm" label={t('confirm')} variant="primary" busy={busy} disabled={!valid} onPress={() => onConfirm(value.trim())} style={styles.grow}/>
    </DialogActions>
  </DialogCard></DialogWindow>;
}

/** What is done sooner shows no sign of waiting: a spinner that only flashes reads as something else. */
const WAIT_SHOWN_MS = 300;

/** Whether to show that something [busy] takes a while. Once [leaving], what shows it stays as it is. */
function useWaiting(busy: boolean, leaving: boolean): boolean {
  const [waiting, setWaiting] = useState(false);
  if (waiting && !busy && !leaving) setWaiting(false);
  useEffect(() => {
    if (!busy || leaving) return;
    const timer = setTimeout(() => setWaiting(true), WAIT_SHOWN_MS);
    return () => clearTimeout(timer);
  }, [busy, leaving]);
  return waiting;
}

type DeleteCardProps = {
  title: string; name: string; body: string; language: Language; busy: boolean; error: string; confirmLabel?: string;
  /** The card is fading out. */
  leaving?: boolean;
  onCancel: () => void; onConfirm: () => void;
};

/** [DeleteCard] in a window of its own. */
export function DeleteDialog(props: DeleteCardProps) {
  return <DialogWindow title={props.title} onClose={props.onCancel}><DeleteCard {...props}/></DialogWindow>;
}

/** Figma 3-3: "<name> panel" in Surface/900, then the warning in Surface/700; Cancel and a red Delete. */
export function DeleteCard({title, name, body, language, busy, error, confirmLabel, leaving = false, onCancel, onConfirm}: DeleteCardProps) {
  const t = chatText(language);
  const waiting = useWaiting(busy, leaving);
  return <DialogCard title={title} testID="delete-dialog">
    <Text style={[chatType.bodyLg(language === 'zh' || containsChinese(name)), styles.secondary]}>
      <Text style={styles.primary}>{name} </Text>{body}
    </Text>
    {!!error && <Text accessibilityLiveRegion="polite" style={[chatType.bodyMd(language === 'zh'), styles.error]}>{error}</Text>}
    <DialogActions>
      <PillButton label={t('cancel')} onPress={onCancel} style={styles.grow}/>
      <PillButton testID="delete-confirm" label={confirmLabel ?? t('panelDelete')} variant="destructive" busy={waiting} onPress={() => { if (!busy) onConfirm(); }} style={styles.grow}/>
    </DialogActions>
  </DialogCard>;
}

const styles = themedStyles(() => StyleSheet.create({
  round: {alignItems: 'center', justifyContent: 'center', zIndex: 0},
  header: {position: 'absolute', left: 0, right: 0, top: 0, flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', paddingHorizontal: 16},
  headerTitle: {position: 'absolute', left: 72, right: 72, textAlign: 'center'},
  headerSpacer: {width: 40, height: 40},
  menu: {width: MENU_WIDTH, padding: 8, gap: 4, borderRadius: MENU_RADIUS, backgroundColor: chatColors.glass, overflow: 'hidden'},
  menuRow: {flexDirection: 'row', alignItems: 'center', gap: 8, paddingHorizontal: 8, paddingVertical: 8, borderRadius: 9999},
  divider: {height: 1, backgroundColor: chatColors.fillControl},
  iconSpace: {width: 20, height: 20},
  pill: {height: 40, flexDirection: 'row', gap: 4, alignItems: 'center', justifyContent: 'center', paddingHorizontal: 16, borderRadius: 9999,
    backgroundColor: chatColors.fillControl},
  pillContent: {flexDirection: 'row', gap: 4, alignItems: 'center', flexShrink: 1},
  pillPrimary: {backgroundColor: chatColors.pill},
  pillPressed: {opacity: 0.75},
  scrim: {flex: 1, alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.scrim, padding: 24},
  dialog: {width: 332, maxWidth: '100%', borderRadius: 40, paddingBottom: 16, overflow: 'hidden', backgroundColor: chatColors.fillControl},
  dialogGlass: {...StyleSheet.absoluteFill, backgroundColor: chatColors.glass},
  dialogTitle: {textAlign: 'center', paddingHorizontal: 16, paddingVertical: 16},
  dialogBody: {paddingHorizontal: 16, gap: 24},
  dialogActions: {flexDirection: 'row', gap: 8},
  field: {color: chatColors.textSecondary, backgroundColor: chatColors.fieldInset, borderRadius: 9999, paddingHorizontal: 12, paddingVertical: 12},
  pressed: {backgroundColor: chatColors.fillControl},
  disabled: {opacity: 0.45},
  primary: {color: chatColors.textPrimary},
  secondary: {color: chatColors.textTertiary},
  destructive: {color: chatColors.destructive},
  error: {color: chatColors.textError},
  grow: {flex: 1},
}));
