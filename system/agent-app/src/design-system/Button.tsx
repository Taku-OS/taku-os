import type {ReactNode} from 'react';
import {Pressable, View, type StyleProp, type ViewStyle} from 'react-native';
import {FloatingControlGlass, FrostedSurface, smoothShapeHost} from './Glass';
import {TakuIcon, type IconName} from './Icon';
import {TakuText} from './Text';
import {colors as schemes, opacity, radius, size, space, useTakuTheme, type TakuColors} from './theme';
import {blur} from '../../../design-system/generated/tokens';

/** Figma's four button hierarchies, plus the dialogs' destructive confirmation. */
export type ButtonHierarchy = 'attention' | 'primary' | 'secondary' | 'tertiary' | 'destructive';
export type ButtonSize = 'compact' | 'default' | 'comfortable';

/** Extends a control smaller than the 48 touch target to it, without changing its look. */
export const hitSlopFor = (extent: number) => Math.max(0, (size.touchTarget - extent) / 2);

interface Paint { fill: string; label: string; icon: string }

/** Container, label and icon colors of a button hierarchy (Figma Buttons, Icon Context). */
export function buttonPaint(colors: TakuColors, hierarchy: ButtonHierarchy, disabled: boolean, iconButton = false): Paint {
  if (disabled && hierarchy !== 'destructive') {
    return {fill: hierarchy === 'tertiary' ? 'transparent' : colors.fills.tagBackground,
      label: colors.labels.placeholder, icon: iconButton ? colors.labels.placeholder : colors.icons.placeholder};
  }
  switch (hierarchy) {
    case 'attention':
      return {fill: colors.actions.attention.background, label: colors.actions.attention.foreground, icon: colors.icons.onAttention};
    case 'primary':
      return {fill: colors.actions.primary.background, label: colors.actions.primary.foreground, icon: colors.icons.onPrimary};
    case 'destructive':
      return {fill: colors.actions.destructive.background, label: colors.labels.onDestructive, icon: colors.labels.onDestructive};
    case 'secondary':
      return {fill: colors.fills.controlBackground, label: colors.labels.primary, icon: iconButton ? colors.labels.solid : colors.icons.primary};
    default:
      return {fill: 'transparent', label: colors.labels.primary, icon: iconButton ? colors.labels.solid : colors.icons.primary};
  }
}

export interface ButtonProps {
  label: string;
  onPress?: () => void;
  hierarchy?: ButtonHierarchy;
  size?: ButtonSize;
  icon?: IconName;
  iconPosition?: 'left' | 'right';
  /** A mark of its own before the label instead of [icon], such as a sign-in provider's logo. */
  leading?: ReactNode;
  disabled?: boolean;
  /** Stretch to the parent's width (dialog and sheet buttons); otherwise the button hugs its label. */
  fill?: boolean;
  accessibilityLabel?: string;
  style?: StyleProp<ViewStyle>;
}

/** A pill text button: Attention, Primary, Secondary or Tertiary at 32, 40 or 48. */
export function Button({label, onPress, hierarchy = 'primary', size: buttonSize = 'default', icon, iconPosition = 'left', leading,
  disabled = false, fill = false, accessibilityLabel, style}: ButtonProps) {
  const {colors} = useTakuTheme();
  const paint = buttonPaint(colors, hierarchy, disabled);
  const height = size.button[buttonSize];
  const glyph = icon ? <TakuIcon name={icon} size={size.buttonIcon[buttonSize]} color={paint.icon} /> : null;
  return (
    <Pressable onPress={onPress} disabled={disabled} accessibilityRole="button" accessibilityLabel={accessibilityLabel ?? label}
      accessibilityState={{disabled}} hitSlop={{top: hitSlopFor(height), bottom: hitSlopFor(height)}}
      style={({pressed}) => [{
        height, paddingHorizontal: space.regular, borderRadius: radius.full, backgroundColor: paint.fill,
        flexDirection: 'row', alignItems: 'center', justifyContent: 'center', gap: space.tight,
        alignSelf: fill ? 'stretch' : 'flex-start', flexGrow: fill ? 1 : 0, flexBasis: fill ? 0 : 'auto',
        // A busy destructive confirmation keeps its red at 0.4 (Dialog, State=Busy); other hierarchies change color.
        opacity: disabled && hierarchy === 'destructive' ? opacity.disabled : pressed ? opacity.pressed : 1,
      }, style]}>
      {leading ?? (iconPosition === 'left' ? glyph : null)}
      <TakuText variant={buttonSize === 'compact' ? 'label/14' : 'label/16-tall'} color={paint.label} numberOfLines={1}>{label}</TakuText>
      {iconPosition === 'right' ? glyph : null}
    </Pressable>
  );
}

export interface IconButtonProps {
  icon: IconName;
  accessibilityLabel: string;
  onPress?: () => void;
  hierarchy?: ButtonHierarchy;
  size?: ButtonSize;
  disabled?: boolean;
  style?: StyleProp<ViewStyle>;
}

/** A circular icon-only button in the same hierarchies and sizes as [Button]. */
export function IconButton({icon, accessibilityLabel, onPress, hierarchy = 'secondary', size: buttonSize = 'default', disabled = false, style}: IconButtonProps) {
  const {colors} = useTakuTheme();
  const paint = buttonPaint(colors, hierarchy, disabled, true);
  const extent = size.iconButton[buttonSize];
  return (
    <Pressable onPress={onPress} disabled={disabled} accessibilityRole="button" accessibilityLabel={accessibilityLabel}
      accessibilityState={{disabled}} hitSlop={hitSlopFor(extent)}
      style={({pressed}) => [{width: extent, height: extent, borderRadius: radius.full, backgroundColor: paint.fill,
        alignItems: 'center', justifyContent: 'center', opacity: pressed ? opacity.pressed : 1}, style]}>
      <TakuIcon name={icon} size={size.iconButtonIcon[buttonSize]} color={paint.icon} />
    </Pressable>
  );
}

export type FloatingControlSize = 'small' | 'medium' | 'large';

export interface FloatingControlProps {
  icon: IconName;
  accessibilityLabel: string;
  onPress?: () => void;
  /** Glass follows the appearance; Solid is a near-white disc in both appearances (Figma pins it to light). */
  variant?: 'glass' | 'solid';
  size?: FloatingControlSize;
  style?: StyleProp<ViewStyle>;
}

/**
 * A round floating action over content: voice input, header actions, content views. Glass is
 * Glass/Soft liquid glass; Solid frosts what is behind it (Backdrop Blur/lg).
 */
export function FloatingControl({icon, accessibilityLabel, onPress, variant = 'glass', size: controlSize = 'medium', style}: FloatingControlProps) {
  const {colors} = useTakuTheme();
  // Solid is pinned to the light appearance in Figma, so it reads the light roles in both.
  const solid = schemes.light;
  const extent = size.floatingControl[controlSize];
  const glyph = <TakuIcon name={icon} size={size.floatingControlIcon[controlSize]}
    color={variant === 'solid' ? solid.labels.solid : colors.labels.solid} />;
  return (
    <Pressable onPress={onPress} accessibilityRole="button" accessibilityLabel={accessibilityLabel} hitSlop={hitSlopFor(extent)}
      style={({pressed}) => [{width: extent, height: extent, opacity: pressed ? opacity.pressed : 1}, style]}>
      {variant === 'glass' ? (
        <View style={[smoothShapeHost, {flex: 1, alignItems: 'center', justifyContent: 'center'}]}>
          <FloatingControlGlass diameter={extent} />
          {glyph}
        </View>
      ) : (
        <FrostedSurface blur={blur.lg} fill={solid.backgrounds.translucent.primary} radius={extent / 2}
          style={{flex: 1, alignItems: 'center', justifyContent: 'center'}}><View>{glyph}</View></FrostedSurface>
      )}
    </Pressable>
  );
}
