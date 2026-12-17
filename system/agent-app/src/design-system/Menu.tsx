import {Fragment} from 'react';
import {Pressable, View, type StyleProp, type ViewStyle} from 'react-native';
import {GlassSurface, SmoothShape, smoothShapeHost} from './Glass';
import {TakuIcon, type IconName} from './Icon';
import {Divider} from './List';
import {TakuText} from './Text';
import {opacity, radius, size, space, useTakuTheme} from './theme';
import {menuDividerBefore} from './menuRules';

export {menuDividerBefore};

export interface MenuItemProps {
  label: string;
  icon?: IconName;
  selected?: boolean;
  disabled?: boolean;
  onPress?: () => void;
}

/** A drawer navigation item: control-background fill when selected or pressed, 0.4 when disabled. */
export function MenuItem({label, icon, selected = false, disabled = false, onPress}: MenuItemProps) {
  const {colors} = useTakuTheme();
  return (
    <Pressable onPress={onPress} disabled={disabled} accessibilityRole="menuitem" accessibilityState={{selected, disabled}}
      style={{minHeight: size.menuItem.minHeight, paddingHorizontal: space.small, paddingVertical: space.regular,
        flexDirection: 'row', alignItems: 'center', gap: space.small, opacity: disabled ? opacity.disabled : 1, ...smoothShapeHost}}>
      {({pressed}) => (
        <>
          <SmoothShape fill={selected || pressed ? colors.fills.controlBackground : 'transparent'} radius={radius.compactCards} />
          {icon ? <TakuIcon name={icon} size={size.menuItem.icon} color={colors.icons.primary} /> : null}
          <TakuText variant="body/16-24" style={{flex: 1}}>{label}</TakuText>
        </>
      )}
    </Pressable>
  );
}

export interface PopupMenuAction {
  label: string;
  icon?: IconName;
  destructive?: boolean;
  onPress: () => void;
}

export interface PopupMenuProps {
  actions: PopupMenuAction[];
  style?: StyleProp<ViewStyle>;
}

/**
 * A contextual menu on the popup surface over Glass/Popup Menu liquid glass. Destructive actions go last; the
 * menu inserts the one divider the design allows (see [menuDividerBefore]). Position it yourself,
 * next to the control that opened it.
 */
export function PopupMenu({actions, style}: PopupMenuProps) {
  const {colors} = useTakuTheme();
  const divider = menuDividerBefore(actions.map((action) => !!action.destructive));
  return (
    <GlassSurface preset="popupMenu" surface={colors.overlays.popupSurface} radius={radius.cardsAndMenus}
      style={[{width: size.popupMenu.width, padding: space.small, gap: space.tight}, style]}>
      <View accessibilityRole="menu" style={{gap: space.tight}}>
        {actions.map((action, index) => (
          <Fragment key={index}>
            {index === divider ? <Divider /> : null}
            <Pressable onPress={action.onPress} accessibilityRole="menuitem"
              style={({pressed}) => ({minHeight: size.popupMenu.itemMinHeight, padding: space.small, flexDirection: 'row',
                alignItems: 'center', gap: space.small, opacity: pressed ? opacity.pressed : 1})}>
              {action.icon ? <TakuIcon name={action.icon} size={size.popupMenu.icon}
                color={action.destructive ? colors.icons.destructive : colors.icons.primary} /> : null}
              <TakuText variant="body/18-tall" color={action.destructive ? 'destructive' : 'primary'} style={{flex: 1}}>{action.label}</TakuText>
            </Pressable>
          </Fragment>
        ))}
      </View>
    </GlassSurface>
  );
}
