import type {ReactNode} from 'react';
import {Modal, Pressable, StyleSheet, View, useWindowDimensions, type StyleProp, type ViewStyle} from 'react-native';
import {Button} from './Button';
import {GlassSurface, type BackdropRenderer} from './Glass';
import {TakuText} from './Text';
import {blur} from '../../../design-system/generated/tokens';
import {radius, size, space, useTakuTheme} from './theme';

/** The dimming layer behind dialogs and sheets; a tap on it calls [onPress]. */
export function Scrim({onPress, backdrop}: {onPress?: () => void; backdrop?: BackdropRenderer}) {
  const {colors} = useTakuTheme();
  return (
    <Pressable onPress={onPress} accessible={false} style={StyleSheet.absoluteFill}>
      {backdrop ? <View style={StyleSheet.absoluteFill}>{backdrop(blur.sm)}</View> : null}
      <View style={[StyleSheet.absoluteFill, {backgroundColor: colors.overlays.scrim}]} />
    </Pressable>
  );
}

export type ToastTone = 'success' | 'error' | 'info';

/**
 * A one-line status pill: a 6px tone dot and the message over the popup surface. The design sets
 * no position or duration; the host places it (above the composer or the gesture area) and hides it.
 */
export function Toast({tone, message, backdrop, style}: {tone: ToastTone; message: string; backdrop?: BackdropRenderer; style?: StyleProp<ViewStyle>}) {
  const {colors} = useTakuTheme();
  const dot = tone === 'success' ? colors.accents.green : tone === 'error' ? colors.accents.red : colors.accents.brand;
  return (
    <View accessibilityRole="alert" accessibilityLiveRegion="polite"
      style={[{alignSelf: 'center', borderRadius: radius.full, overflow: 'hidden', backgroundColor: colors.fills.controlBackground}, style]}>
      {backdrop ? <View style={StyleSheet.absoluteFill}>{backdrop(blur.base)}</View> : null}
      <View style={{minHeight: size.toast.minHeight, paddingHorizontal: space.standard, paddingVertical: space.regular, gap: space.small,
        flexDirection: 'row', alignItems: 'center', backgroundColor: colors.overlays.popupSurface}}>
        <View style={{width: size.statusDot, height: size.statusDot, borderRadius: radius.full, backgroundColor: dot}} />
        <TakuText variant="body/16-24" numberOfLines={1}>{message}</TakuText>
      </View>
    </View>
  );
}

/** The overlay card both dialogs and sheets use: control fill under the popup surface, 40 radius. */
function OverlayCard({glass, backdrop, width, children}: {glass: 'light' | 'soft' | false; backdrop?: BackdropRenderer; width: number; children: ReactNode}) {
  const {colors} = useTakuTheme();
  const body = <View style={{padding: space.standard, gap: space.standard, backgroundColor: colors.overlays.popupSurface}}>{children}</View>;
  return (
    <View style={{width, borderRadius: radius.sheets, overflow: 'hidden', backgroundColor: colors.fills.controlBackground}}>
      {glass ? <GlassSurface preset={glass} surface="transparent" radius={radius.sheets} backdrop={backdrop}>{body}</GlassSurface>
        : <>{backdrop ? <View style={StyleSheet.absoluteFill}>{backdrop(blur.lg)}</View> : null}{body}</>}
    </View>
  );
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
  backdrop?: BackdropRenderer;
}

/** A centered confirmation, input or destructive dialog over the scrim (Figma Mobile / Dialog). */
export function Dialog({visible, title, message, children, confirmLabel, cancelLabel, onConfirm, onCancel, destructive = false,
  busy = false, busyLabel, glass = false, backdrop}: DialogProps) {
  const {width} = useWindowDimensions();
  return (
    <Modal visible={visible} transparent animationType="fade" onRequestClose={onCancel} statusBarTranslucent>
      <View style={{flex: 1, alignItems: 'center', justifyContent: 'center'}}>
        <Scrim onPress={busy ? undefined : onCancel} backdrop={backdrop} />
        <OverlayCard glass={glass ? 'light' : false} backdrop={backdrop} width={Math.min(size.dialog.width, width - 2 * space.standard)}>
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
  backdrop?: BackdropRenderer;
}

/** A floating sheet near the bottom edge: title, content and a full-width Cancel (Figma Mobile / Bottom Sheet). */
export function BottomSheet({visible, title, children, cancelLabel, onCancel, type = 'selection', backdrop}: BottomSheetProps) {
  const {width} = useWindowDimensions();
  return (
    <Modal visible={visible} transparent animationType="slide" onRequestClose={onCancel} statusBarTranslucent>
      <View style={{flex: 1, alignItems: 'center', justifyContent: 'flex-end', padding: space.standard}}>
        <Scrim onPress={onCancel} backdrop={backdrop} />
        <OverlayCard glass={type === 'actions' ? 'soft' : false} backdrop={backdrop} width={Math.min(size.sheet.width, width - 2 * space.standard)}>
          <TakuText variant="label/16-tall" accessibilityRole="header" style={{textAlign: 'center'}}>{title}</TakuText>
          <View style={{gap: type === 'actions' ? space.tight : 0}}>{children}</View>
          <Button label={cancelLabel} hierarchy="secondary" fill onPress={onCancel} style={{flexBasis: 'auto'}} />
        </OverlayCard>
      </View>
    </Modal>
  );
}
