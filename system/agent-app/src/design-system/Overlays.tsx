import type {ReactNode} from 'react';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {Modal, Pressable, ScrollView, StyleSheet, View, useWindowDimensions, type StyleProp, type ViewStyle} from 'react-native';
import {Button} from './Button';
import {FrostedSurface, GlassSurface, SmoothSurface, WindowBlur, overColor} from './Glass';
import {TakuText} from './Text';
import {blur} from '../../../design-system/generated/tokens';
import {radius, size, space, useTakuTheme} from './theme';

/**
 * The dimming layer behind dialogs and sheets (Overlays/Scrim over Backdrop Blur/sm); a tap on it
 * calls [onPress]. Inside a `Modal` pass [window]: the modal's window frosts the app behind it,
 * which its own content cannot read.
 */
export function Scrim({onPress, window = false}: {onPress?: () => void; window?: boolean}) {
  const {colors} = useTakuTheme();
  return (
    <Pressable onPress={onPress} accessible={false} style={StyleSheet.absoluteFill}>
      {window ? (
        <>
          <WindowBlur blur={blur.sm} />
          <View style={[StyleSheet.absoluteFill, {backgroundColor: colors.overlays.scrim}]} />
        </>
      ) : <FrostedSurface blur={blur.sm} fill={colors.overlays.scrim} radius={0} style={StyleSheet.absoluteFill} />}
    </Pressable>
  );
}

export type ToastTone = 'success' | 'error' | 'info';

/**
 * A one-line status pill: a 6px tone dot and the message over the popup surface, frosting what is
 * behind it, with an [action] on it when there is something to do about it. The design sets no
 * position or duration; the host places it (above the composer or the gesture area) and hides it.
 * [backdropBlurred]: the host blurs what is behind it, as Chat's EdgeBlur does.
 */
export function Toast({tone, message, action, backdropBlurred = false, style}: {
  tone: ToastTone; message: string; action?: {label: string; onPress: () => void}; backdropBlurred?: boolean; style?: StyleProp<ViewStyle>;
}) {
  const {colors} = useTakuTheme();
  const dot = tone === 'success' ? colors.accents.green : tone === 'error' ? colors.accents.red : colors.accents.brand;
  const fill = overColor(colors.overlays.popupSurface, colors.fills.controlBackground);
  const row = {minHeight: size.toast.minHeight, paddingLeft: space.standard, paddingRight: action ? space.small : space.standard,
    paddingVertical: action ? space.small : space.regular, gap: space.small, flexDirection: 'row', alignItems: 'center'} as const;
  const content = <>
    <View style={{width: size.statusDot, height: size.statusDot, borderRadius: radius.full, backgroundColor: dot}} />
    <TakuText variant="body/16-24" numberOfLines={1}>{message}</TakuText>
    {action && <Button label={action.label} onPress={action.onPress} hierarchy="secondary" size="compact" style={{marginLeft: space.small}} />}
  </>;
  return (
    <View accessibilityRole="alert" accessibilityLiveRegion="polite" style={[{alignSelf: 'center'}, style]}>
      {backdropBlurred ? <View style={[row, {borderRadius: radius.full, backgroundColor: fill}]}>{content}</View>
        : <FrostedSurface blur={blur.base} fill={fill} radius={radius.full} style={row}>{content}</FrostedSurface>}
    </View>
  );
}

/**
 * The overlay card both dialogs and sheets use: control fill under the popup surface, 40 radius,
 * over liquid glass ([glass]), a large backdrop blur ([frosted]) or nothing.
 */
function OverlayCard({glass, frosted = false, width, children}: {glass: 'light' | 'soft' | false; frosted?: boolean; width: number; children: ReactNode}) {
  const {colors} = useTakuTheme();
  const style = {width, padding: space.standard, gap: space.standard};
  if (glass) {
    return <GlassSurface preset={glass} surface={colors.overlays.popupSurface} underlay={colors.fills.controlBackground}
      radius={radius.sheets} style={style}>{children}</GlassSurface>;
  }
  const fill = overColor(colors.overlays.popupSurface, colors.fills.controlBackground);
  return frosted ? <FrostedSurface blur={blur.lg} fill={fill} radius={radius.sheets} style={style}>{children}</FrostedSurface>
    : <SmoothSurface fill={fill} radius={radius.sheets} style={style}>{children}</SmoothSurface>;
}

export interface DialogProps {
  visible: boolean;
  title: string;
  message?: string;
  /** Input dialogs put a field here (TextField) instead of a message. */
  children?: ReactNode;
  confirmLabel: string;
  cancelLabel: string;
  onConfirm: () => void;
  onCancel: () => void;
  /** A destructive confirmation (Delete, Uninstall) in red. */
  destructive?: boolean;
  /** While the action runs: the confirmation shows [busyLabel] and is disabled; Cancel stays enabled. */
  busy?: boolean;
  busyLabel?: string;
  /** Glass (Glass/Light) for dialogs over conversation content; flat elsewhere. */
  glass?: boolean;
}

/** A centered confirmation, input or destructive dialog over the scrim (Figma Mobile / Dialog). */
export function Dialog({visible, title, message, children, confirmLabel, cancelLabel, onConfirm, onCancel, destructive = false,
  busy = false, busyLabel, glass = false}: DialogProps) {
  const {width} = useWindowDimensions();
  return (
    <Modal visible={visible} transparent animationType="fade" onRequestClose={onCancel} statusBarTranslucent>
      <View style={{flex: 1, alignItems: 'center', justifyContent: 'center'}}>
        <Scrim onPress={busy ? undefined : onCancel} window />
        <OverlayCard glass={glass ? 'light' : false} width={Math.min(size.dialog.width, width - 2 * space.standard)}>
          <TakuText variant="label/16-tall" accessibilityRole="header" style={{textAlign: 'center'}}>{title}</TakuText>
          {message ? <TakuText variant="body/16-24" color="secondary">{message}</TakuText> : null}
          {children ? <View style={{marginBottom: space.section - space.standard}}>{children}</View> : null}
          <View style={{flexDirection: 'row', gap: space.small}}>
            <Button label={cancelLabel} hierarchy="secondary" fill onPress={onCancel} />
            <Button label={busy && busyLabel ? busyLabel : confirmLabel} hierarchy={destructive ? 'destructive' : 'primary'}
              fill disabled={busy} onPress={onConfirm} />
          </View>
        </OverlayCard>
      </View>
    </Modal>
  );
}

export interface BottomSheetProps {
  visible: boolean;
  title: string;
  /** Selection sheets hold a ListGroup of select rows; action sheets hold MenuItems. */
  children: ReactNode;
  cancelLabel: string;
  onCancel: () => void;
  /** `actions` uses Glass/Soft; `selection` a large backdrop blur. */
  type?: 'selection' | 'actions';
}

/**
 * A floating sheet near the bottom edge: title, content and a full-width Cancel (Figma Mobile / Bottom
 * Sheet). Content taller than about half the window scrolls inside the card; the title and Cancel stay.
 */
export function BottomSheet({visible, title, children, cancelLabel, onCancel, type = 'selection'}: BottomSheetProps) {
  const {width, height} = useWindowDimensions();
  const insets = useSafeAreaInsets();
  return (
    <Modal visible={visible} transparent animationType="slide" onRequestClose={onCancel} statusBarTranslucent navigationBarTranslucent>
      <View style={{flex: 1, alignItems: 'center', justifyContent: 'flex-end', padding: space.standard,
        paddingBottom: space.standard + insets.bottom}}>
        <Scrim onPress={onCancel} window />
        <OverlayCard glass={type === 'actions' ? 'soft' : false} frosted={type === 'selection'} width={Math.min(size.sheet.width, width - 2 * space.standard)}>
          <TakuText variant="label/16-tall" accessibilityRole="header" style={{textAlign: 'center'}}>{title}</TakuText>
          <ScrollView style={{maxHeight: Math.max(160, height * 0.55)}} contentContainerStyle={{gap: type === 'actions' ? space.tight : 0}}
            bounces={false} showsVerticalScrollIndicator={false}>{children}</ScrollView>
          <Button label={cancelLabel} hierarchy="secondary" fill onPress={onCancel} style={{flexBasis: 'auto'}} />
        </OverlayCard>
      </View>
    </Modal>
  );
}
