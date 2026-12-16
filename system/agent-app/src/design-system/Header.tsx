import type {ReactNode} from 'react';
import {View, type StyleProp, type ViewStyle} from 'react-native';
import {FloatingControl} from './Button';
import type {BackdropRenderer} from './Glass';
import type {IconName} from './Icon';
import {TakuText} from './Text';
import {radius, size, space, useTakuTheme} from './theme';

export interface HeaderAction {
  icon: IconName;
  accessibilityLabel: string;
  onPress: () => void;
}

export interface HeaderProps {
  /** A centered title (Label/18 Tall), or pass [center] for a mark such as the chat's. */
  title?: string;
  center?: ReactNode;
  leading?: HeaderAction;
  trailing?: HeaderAction;
  backdrop?: BackdropRenderer;
  style?: StyleProp<ViewStyle>;
}

/** The top bar: 40px glass controls at both ends and a centered title (Figma Mobile / Header). */
export function Header({title, center, leading, trailing, backdrop, style}: HeaderProps) {
  const slot = (action?: HeaderAction) => (
    <View style={{width: size.header.control, height: size.header.control}}>
      {action ? <FloatingControl {...action} size="medium" backdrop={backdrop} /> : null}
    </View>
  );
  return (
    <View style={[{minHeight: size.header.height, padding: space.standard, gap: space.small, flexDirection: 'row', alignItems: 'center'}, style]}>
      {slot(leading)}
      <View style={{flex: 1, alignItems: 'center'}}>
        {center ?? (title ? <TakuText variant="label/18-tall" accessibilityRole="header" numberOfLines={1}>{title}</TakuText> : null)}
      </View>
      {slot(trailing)}
    </View>
  );
}

/** The home indicator for the bottom safe area; never an action. */
export function GestureIndicator() {
  const {colors} = useTakuTheme();
  return (
    <View accessible={false} style={{height: 24, alignItems: 'center', justifyContent: 'center'}}>
      <View style={{width: size.gestureIndicator.width, height: size.gestureIndicator.height, borderRadius: radius.full,
        backgroundColor: colors.labels.primary}} />
    </View>
  );
}
