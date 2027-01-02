import {Children, Fragment, isValidElement, type ReactNode} from 'react';
import {Pressable, View, type StyleProp, type ViewStyle} from 'react-native';
import {SmoothSurface} from './Glass';
import {TakuIcon} from './Icon';
import {TakuText} from './Text';
import {Toggle} from './Toggle';
import {opacity, radius, size, space, useTakuTheme} from './theme';

/** A 1px separator in the separator color; it stretches with its parent. */
export function Divider({style}: {style?: StyleProp<ViewStyle>}) {
  const {colors} = useTakuTheme();
  return <View accessibilityElementsHidden importantForAccessibility="no-hide-descendants"
    style={[{height: size.divider, alignSelf: 'stretch', backgroundColor: colors.separators.default}, style]} />;
}

export type StatusTone = 'active' | 'idle' | 'error';

/** A connection status: a 6px dot (green, tertiary or red) and a caption. */
export function StatusIndicator({tone, label}: {tone: StatusTone; label: string}) {
  const {colors} = useTakuTheme();
  const dot = tone === 'active' ? colors.accents.green : tone === 'error' ? colors.accents.red : colors.labels.tertiary;
  return (
    <View style={{flexDirection: 'row', alignItems: 'center', gap: space.small}} accessibilityLabel={label}>
      <View style={{width: size.statusDot, height: size.statusDot, borderRadius: radius.full, backgroundColor: dot}} />
      <TakuText variant="caption/12-compact" color="tertiary">{label}</TakuText>
    </View>
  );
}

export interface ListGroupProps {
  title?: string;
  children: ReactNode;
  style?: StyleProp<ViewStyle>;
}

/**
 * A titled settings card: rows on the tag-background fill, 24 radius, 12 inner side padding and a
 * divider between rows (never above the first or below the last).
 */
export function ListGroup({title, children, style}: ListGroupProps) {
  const {colors} = useTakuTheme();
  const rows = Children.toArray(children).filter(isValidElement);
  return (
    <View style={[{gap: space.standard}, style]}>
      {title ? <TakuText variant="label/16" accessibilityRole="header">{title}</TakuText> : null}
      <SmoothSurface fill={colors.fills.tagBackground} radius={radius.cardsAndMenus} style={{paddingHorizontal: space.regular, overflow: 'hidden'}}>
        {rows.map((row, index) => (
          <Fragment key={row.key ?? index}>
            {index > 0 ? <Divider /> : null}
            {row}
          </Fragment>
        ))}
      </SmoothSurface>
    </View>
  );
}

export type ListRowType = 'nav' | 'info' | 'toggle' | 'select' | 'secret' | 'action' | 'destructive' | 'external';

export interface ListRowProps {
  type?: ListRowType;
  label: string;
  /** Complete spoken label for the row, including its trailing value when present. */
  accessibilityLabel?: string;
  /** Supporting text under the label; it wraps and grows the row. */
  note?: string;
  /** Trailing value (nav, info, secret). A secret's value is shown as given; mask it before passing it. */
  value?: string;
  /** Toggle: on or off. Select: whether this row is the selected one. */
  selected?: boolean;
  /** For toggles, pass a handler to open details, null for switch-only, or omit to toggle the whole row. */
  onPress?: (() => void) | null;
  /** Toggle rows: called with the new value; the whole row takes the tap unless [onPress] is set as well. */
  onValueChange?: (value: boolean) => void;
  /** Secret rows: reveal or hide the value (a tap anywhere on the row). */
  onReveal?: () => void;
  revealed?: boolean;
  disabled?: boolean;
  /** A connection or availability status shown before the trailing content (nav, info, external). */
  status?: {tone: StatusTone; label: string};
  /** A navigation row that opens the download confirmation or progress page. */
  download?: boolean;
  /** Notes that report a problem read in the destructive color. */
  noteTone?: 'secondary' | 'destructive';
}

/** One settings row: label (and note) on the left, the type's trailing content on the right. */
export function ListRow({type = 'nav', label, note, value, selected = false, onPress, onValueChange, onReveal, revealed = false, disabled = false,
  status, download, accessibilityLabel, noteTone = 'secondary'}: ListRowProps) {
  const {colors} = useTakuTheme();
  const caption = <>
    <TakuText variant="body/16-24" color={type === 'destructive' ? 'destructive' : 'primary'}>{label}</TakuText>
    {note ? <TakuText variant="caption/12-compact" color={noteTone}>{note}</TakuText> : null}
  </>;
  // Keep the switch independently operable even when the detail action is unavailable.
  if (type === 'toggle' && onPress !== undefined && onValueChange) {
    const captionStyle: ViewStyle = {flex: 1, alignSelf: 'stretch', justifyContent: 'center', paddingVertical: space.standard, gap: space.tight};
    return <View style={{minHeight: size.listRow.minHeight, flexDirection: 'row', alignItems: 'center', gap: space.regular}}>
      {onPress ? <Pressable onPress={onPress} disabled={disabled} accessibilityRole="button"
        style={({pressed}) => [captionStyle, {opacity: disabled ? opacity.disabled : pressed ? opacity.pressed : 1}]}>{caption}</Pressable>
        : <View style={captionStyle}>{caption}</View>}
      <Toggle value={selected} size="medium" disabled={disabled} accessibilityLabel={label} onValueChange={onValueChange} />
    </View>;
  }
  const press = type === 'toggle' ? () => onValueChange?.(!selected) : type === 'secret' ? onReveal ?? onPress : onPress;
  const badge = status ? <StatusIndicator tone={status.tone} label={status.label} /> : null;
  const trailing = (() => {
    switch (type) {
      case 'nav':
        return <>{badge}{value ? <TakuText variant="body/16-24" color="secondary" numberOfLines={1} style={{flexShrink: 1}}>{value}</TakuText> : null}
          <TakuIcon name={download ? 'arrowDown' : 'chevronRight'} size={download ? size.listRow.selectIcon : size.listRow.navIcon} color={colors.icons.secondary} /></>;
      case 'info':
        return badge || value ? <>{badge}{value ? <TakuText variant="body/16-24" color="secondary" numberOfLines={1} style={{flexShrink: 1}}>{value}</TakuText> : null}</> : null;
      case 'toggle':
        return <View pointerEvents="none"><Toggle value={selected} size="medium" /></View>;
      case 'select':
        return <View style={{width: size.listRow.selectIcon, height: size.listRow.selectIcon}}>
          {selected ? <TakuIcon name="check" size={size.listRow.selectIcon} color={colors.icons.primary} /> : null}</View>;
      case 'secret':
        return <>{value ? <TakuText variant="body/16-24" color="tertiary" numberOfLines={1}>{value}</TakuText> : null}
          <TakuIcon name={revealed ? 'eyeOn' : 'eyeOff'} size={size.listRow.selectIcon} color={colors.icons.tertiary} /></>;
      case 'external':
        return <>{badge}{value ? <TakuText variant="body/16-24" color="secondary" numberOfLines={1} style={{flexShrink: 1}}>{value}</TakuText> : null}
          <TakuIcon name="arrowTopRight" size={size.listRow.navIcon} color={colors.icons.primary} /></>;
      default:
        return null;
    }
  })();
  const role = type === 'toggle' ? 'switch' : type === 'select' ? 'radio' : type === 'external' ? 'link' : type === 'info' ? 'text' : 'button';
  return (
    <Pressable onPress={press ?? undefined} disabled={disabled || !press} accessibilityRole={role} accessibilityLabel={accessibilityLabel}
      accessibilityState={{disabled, ...(type === 'toggle' ? {checked: selected} : type === 'select' ? {selected} : {})}}
      accessibilityValue={!accessibilityLabel && value && (type !== 'secret' || revealed) ? {text: value} : undefined}
      accessibilityHint={type === 'secret' ? (revealed ? 'Hides the value' : 'Shows the value') : undefined}
      style={({pressed}) => ({minHeight: size.listRow.minHeight, paddingVertical: space.standard, flexDirection: 'row',
        alignItems: 'center', gap: space.regular, opacity: disabled ? opacity.disabled : pressed && press ? opacity.pressed : 1})}>
      <View style={{flex: 1, gap: space.tight, justifyContent: 'center'}}>{caption}</View>
      {trailing ? <View style={{flexDirection: 'row', alignItems: 'center', gap: space.small, minHeight: 24, flexShrink: 1, maxWidth: '60%'}}>{trailing}</View> : null}
    </Pressable>
  );
}
