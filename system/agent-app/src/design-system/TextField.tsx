import {useState, type ComponentRef, type Ref} from 'react';
import {Pressable, TextInput, View, type StyleProp, type TextInputProps, type ViewStyle} from 'react-native';
import {GlassSurface} from './Glass';
import {TakuIcon} from './Icon';
import {TakuText} from './Text';
import {containsCjk, opacity, radius, size, space, textStyle, useTakuTheme} from './theme';

type InputProps = Omit<TextInputProps, 'style' | 'editable' | 'placeholderTextColor' | 'secureTextEntry'>;

export interface TextFieldProps extends InputProps {
  label?: string;
  /** Shown below the field in the destructive color; the field itself gets no outline. */
  error?: string;
  disabled?: boolean;
  /** A password field: masked, with an eye button that reveals it. A disabled field's eye button is disabled too. */
  secure?: boolean;
  style?: StyleProp<ViewStyle>;
  /** The input itself, to focus it. */
  ref?: Ref<ComponentRef<typeof TextInput>>;
}

/** A borderless pill field with an optional caption label and error text (Figma Mobile / Text Field). */
export function TextField({label, error, disabled = false, secure = false, value, style, ...input}: TextFieldProps) {
  const {colors} = useTakuTheme();
  const [revealed, setRevealed] = useState(false);
  return (
    <View style={[{gap: space.small, opacity: disabled ? opacity.disabled : 1}, style]}>
      {label ? <TakuText variant="caption/12-compact" color="secondary">{label}</TakuText> : null}
      <View style={{height: size.field.height, borderRadius: radius.full, backgroundColor: colors.fills.controlBackground,
        paddingHorizontal: space.standard, flexDirection: 'row', alignItems: 'center', gap: space.small}}>
        <TextInput {...input} value={value} editable={!disabled} secureTextEntry={secure && !revealed}
          placeholderTextColor={colors.labels.placeholder} accessibilityLabel={input.accessibilityLabel ?? label}
          style={[textStyle('body/16-24', containsCjk(value ?? '')), {flex: 1, color: colors.labels.primary, paddingVertical: 0}]} />
        {secure ? (
          <Pressable onPress={() => setRevealed(!revealed)} disabled={disabled} hitSlop={16} accessibilityRole="button"
            accessibilityLabel={revealed ? 'Hide password' : 'Show password'} accessibilityState={{disabled}}>
            <TakuIcon name={revealed ? 'eyeOff' : 'eyeOn'} size={size.field.icon} color={colors.icons.primary} />
          </Pressable>
        ) : null}
      </View>
      {error ? <TakuText variant="caption/12-compact" color="destructive" accessibilityLiveRegion="polite">{error}</TakuText> : null}
    </View>
  );
}

export interface SearchFieldProps extends InputProps {
  disabled?: boolean;
  /** Clears the query; the clear button shows while there is a query, and is disabled with the field. */
  onClear?: () => void;
  style?: StyleProp<ViewStyle>;
}

/** The floating search input: popup surface on compact glass, search glyph, clear button (Figma Floating Input). */
export function SearchField({disabled = false, onClear, value, style, ...input}: SearchFieldProps) {
  const {colors} = useTakuTheme();
  const filled = !!value;
  return (
    <GlassSurface preset="compactSurfaces" surface={colors.overlays.popupSurface} radius={size.field.height / 2}
      style={[{height: size.field.height, paddingHorizontal: space.standard, flexDirection: 'row', alignItems: 'center',
        gap: space.small, opacity: disabled ? opacity.disabled : 1}, style]}>
      <TakuIcon name="search" size={size.field.icon} color={filled ? colors.icons.primary : colors.icons.placeholder} />
      <TextInput {...input} value={value} editable={!disabled} placeholderTextColor={colors.labels.placeholder}
        accessibilityRole="search" style={[textStyle('body/16-24', containsCjk(value ?? '')), {flex: 1, color: colors.labels.primary, paddingVertical: 0}]} />
      {filled && onClear ? (
        <Pressable onPress={onClear} disabled={disabled} hitSlop={16} accessibilityRole="button" accessibilityLabel="Clear search"
          accessibilityState={{disabled}}>
          <TakuIcon name="close" size={size.field.icon} color={colors.icons.primary} />
        </Pressable>
      ) : null}
    </GlassSurface>
  );
}
