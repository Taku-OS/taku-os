import {Pressable, View, type StyleProp, type ViewStyle} from 'react-native';
import {Button} from './Button';
import {SmoothSurface} from './Glass';
import {TakuIcon} from './Icon';
import {StatusIndicator, type StatusTone} from './List';
import {TakuText} from './Text';
import {opacity, radius, size, space, useTakuTheme} from './theme';

export interface AccountCardProps {
  /** One or two letters for the avatar. */
  initial: string;
  name: string;
  status: {tone: StatusTone; label: string};
  onPress?: () => void;
  accessibilityLabel?: string;
}

/** The settings account summary (Figma Mobile / Account): avatar, name, status and a chevron; the whole card is the target. */
export function AccountCard({initial, name, status, onPress, accessibilityLabel}: AccountCardProps) {
  const {colors} = useTakuTheme();
  return (
    <Pressable onPress={onPress} disabled={!onPress} accessibilityRole="button" accessibilityLabel={accessibilityLabel ?? `${name}, ${status.label}`}
      style={({pressed}) => ({opacity: pressed && onPress ? opacity.pressed : 1})}>
      <SmoothSurface fill={colors.fills.tagBackground} radius={radius.cardsAndMenus}
        style={{padding: space.regular, gap: space.standard, flexDirection: 'row', alignItems: 'center'}}>
        <View style={{width: 56, height: 56, borderRadius: radius.full, backgroundColor: colors.fills.tagBackground,
          alignItems: 'center', justifyContent: 'center', overflow: 'hidden'}}>
          <TakuText variant="title/24-compact">{initial}</TakuText>
        </View>
        <View style={{flex: 1, gap: space.tight}}>
          <TakuText variant="title/24-compact" numberOfLines={1}>{name}</TakuText>
          <StatusIndicator tone={status.tone} label={status.label} />
        </View>
        {onPress ? <TakuIcon name="chevronRight" size={size.listRow.navIcon} color={colors.icons.primary} /> : null}
      </SmoothSurface>
    </Pressable>
  );
}

export interface MeterProps {
  label: string;
  /** The figure on the right, such as "62%". */
  value: string;
  /** 0 to 1. */
  fraction: number;
  /** A line under the bar, such as when the limit resets. */
  note?: string;
}

/**
 * A usage row: label and figure over a 4px bar. The bar is the control fill, the used part the primary
 * label color, turning to the warning color from 80% and the critical color from 95%.
 */
export function Meter({label, value, fraction, note}: MeterProps) {
  const {colors} = useTakuTheme();
  const used = Math.max(0, Math.min(1, Number.isFinite(fraction) ? fraction : 0));
  const fill = used >= 0.95 ? colors.status.critical : used >= 0.8 ? colors.status.warning : colors.labels.primary;
  return (
    <View accessible accessibilityRole="progressbar" accessibilityLabel={label}
      accessibilityValue={{min: 0, max: 100, now: Math.round(used * 100), text: value}}
      style={{minHeight: size.listRow.minHeight, paddingVertical: space.standard, gap: space.small}}>
      <View style={{flexDirection: 'row', alignItems: 'center', gap: space.regular}}>
        <TakuText variant="body/16-24" style={{flex: 1}}>{label}</TakuText>
        <TakuText variant="body/16-24" color="secondary">{value}</TakuText>
      </View>
      <View style={{height: 4, borderRadius: radius.full, backgroundColor: colors.fills.controlBackground, overflow: 'hidden'}}>
        <View style={{width: `${used * 100}%`, height: 4, borderRadius: radius.full, backgroundColor: fill}} />
      </View>
      {note ? <TakuText variant="caption/12-compact" color="secondary">{note}</TakuText> : null}
    </View>
  );
}

/** A loading placeholder the height of a settings row (56, or 76 with a note line), for inside a ListGroup. */
export function SkeletonRow({note = false}: {note?: boolean}) {
  const {colors} = useTakuTheme();
  const bar = (width: number | `${number}%`, height: number) =>
    <View style={{width, height, borderRadius: radius.full, backgroundColor: colors.fills.insetContentBackground}} />;
  return (
    <View accessibilityElementsHidden importantForAccessibility="no-hide-descendants"
      style={{minHeight: note ? 76 : size.listRow.minHeight, paddingVertical: space.standard, flexDirection: 'row', alignItems: 'center', gap: space.regular}}>
      <View style={{flex: 1, gap: space.small}}>
        {bar('45%', 16)}
        {note ? bar('70%', 12) : null}
      </View>
      {bar(56, 16)}
    </View>
  );
}

/** One line of text and an optional button, where a list has nothing to show. No illustration. */
export function EmptyState({message, actionLabel, onAction, style}: {message: string; actionLabel?: string; onAction?: () => void; style?: StyleProp<ViewStyle>}) {
  return (
    <View style={[{minHeight: size.listRow.minHeight, paddingVertical: space.standard, gap: space.regular, alignItems: 'flex-start', justifyContent: 'center'}, style]}>
      <TakuText variant="body/16-24" color="tertiary">{message}</TakuText>
      {actionLabel && onAction ? <Button label={actionLabel} hierarchy="secondary" size="compact" onPress={onAction} /> : null}
    </View>
  );
}
