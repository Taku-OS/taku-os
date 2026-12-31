/**
 * Long press on a sidebar Task: the row lifts into a card where it stands while the rest dims (the
 * sidebar's ChatDim), and a glass menu opens from the card's corner, below the card or above it when it
 * would not fit. Closing runs the same way back, so the last frame is the row itself. A card whose row
 * is leaving the list fades out where it is, one whose row has a new place flies there on its own ground
 * and settles into it, and one whose row goes under a dialog fades into the row, blurred by then.
 */
import React, {useEffect, useLayoutEffect, useRef, useState, type ReactNode} from 'react';
import {Animated, BackHandler, Easing, Pressable, StyleSheet, View} from 'react-native';
import {GlassMenu, MENU_RADIUS, MENU_WIDTH, type MenuItem} from './ChatOverlays';
import {chatBlur, chatColors, chatMetrics, chatMotion, themedStyles} from './chatTheme';
import {chatText} from './chatText';
import {leavingMotion} from './listMotion';
import type {GlassRect} from './renderStability';
import {DIALOG_OPEN_MS} from './SidebarDialog';
import {RowMotionView} from '../native/RowMotion';

/** How the card goes: back into its row, out with its row, to its row's new place, or into its row as that goes under a dialog. */
export type CardExit = 'back' | 'leave' | 'fly' | 'sink';

/** How far the row sinks under the finger before it lifts. */
export const LIFT_SCALE = 0.98;
/** Everything around the menu, and the menu itself, which is gone before the rest is back as it was. */
export const MENU_OPEN_MS = 220, MENU_CLOSE_MS = 160;
export const MENU_FADE_IN_MS = 160, MENU_FADE_OUT_MS = 120;
const GROUND_MS = 120, FLY_MS = 340, SETTLE_MS = 150;
/** The card reaches past the row on each side, so its text keeps its place inside 12 dp of padding. */
const OUTSET = 4;
const CARD_RADIUS = 24;
const GAP = 8;
/** GlassMenu: 8 dp padding, 40 dp rows and 1 dp rules, 4 dp apart. */
const expectedHeight = (items: readonly MenuItem[]) => {
  const rules = items.filter(item => item.dividerBefore).length;
  return 16 + items.length * 40 + rules + (items.length + rules - 1) * 4;
};

/** Where the card and its menu are while the menu is open (dp in the sidebar); [below]: the menu hangs under the card. */
export type MenuPlace = {card: GlassRect; menu: GlassRect; below: boolean};

/**
 * Places the card of a row at [y] and its [items] inside the band from [top] to [bottom]: a row half
 * under the title row or the search field comes into it as it lifts. Known before anything is laid
 * out, so what lies under the menu blurs as the menu comes in; [menuHeight] corrects it once measured.
 */
export function placeMenu({y, height}: {y: number; height: number}, items: readonly MenuItem[], {top, bottom, width}: {top: number; bottom: number; width: number},
  menuHeight = expectedHeight(items)): MenuPlace {
  const x = chatMetrics.side - OUTSET, cardTop = Math.max(top, Math.min(y, bottom - height)), below = cardTop + height + GAP + menuHeight <= bottom;
  return {below, card: {x, y: cardTop, width: width - 2 * x, height, radius: CARD_RADIUS, sigma: chatBlur.glassSigma},
    menu: {x, y: below ? cardTop + height + GAP : cardTop - GAP - menuHeight, width: MENU_WIDTH, height: menuHeight, radius: MENU_RADIUS, sigma: chatBlur.glassSigma}};
}

const ease = Easing.bezier(...chatMotion.drawerEase), fade = Easing.bezier(...chatMotion.fadeEase);
const animate = (easing: (t: number) => number) => (value: Animated.Value, toValue: number, duration: number) =>
  Animated.timing(value, {toValue, duration, easing, useNativeDriver: true});
/** What moves; what comes and goes with the menu; and the card and its ground, which must be seen to change all the way. */
const move = animate(ease), blend = animate(fade), dissolve = animate(Easing.linear);

export function SidebarTaskMenu({rowTop, place, items, language, selected, motion, exit, landing, children, onMenuHeight, onExit, onClosed}: {
  /** Where the Task's row sits in the sidebar (dp). */
  rowTop: number;
  place: MenuPlace;
  items: readonly MenuItem[];
  language: 'en' | 'zh';
  /** The Task is the open conversation: its row keeps the selection fill it goes back to. */
  selected: boolean;
  /** False under the system's reduced motion: the card and the menu only fade. */
  motion: boolean;
  /** Null while the menu is open. */
  exit: CardExit | null;
  /** Where the row is once it has a new place (dp), for `fly`. */
  landing: number;
  /** The row's own content. */
  children: ReactNode;
  onMenuHeight: (height: number) => void;
  /** The user leaves without choosing: a tap beside the menu, Back or Cancel. */
  onExit: () => void;
  /** The card is gone and the row shows again. */
  onClosed: () => void;
}) {
  const {card: {y: cardTop, height}, below} = place;
  const [scene] = useState(() => {
    const value = (start: number) => new Animated.Value(start);
    return {menu: value(0), menuScale: value(0.92), ground: value(0), card: value(1), cardScale: value(LIFT_SCALE), cardY: value(rowTop - cardTop)};
  });
  useEffect(() => {
    Animated.parallel([blend(scene.menu, 1, MENU_FADE_IN_MS), move(scene.menuScale, 1, MENU_OPEN_MS), dissolve(scene.ground, 1, GROUND_MS),
      move(scene.cardScale, 1, MENU_OPEN_MS), move(scene.cardY, 0, MENU_OPEN_MS)]).start();
  }, [scene]);
  const closed = useRef(onClosed);
  useEffect(() => { closed.current = onClosed; }, [onClosed]);
  useLayoutEffect(() => {
    if (!exit) return;
    const card = {
      back: () => Animated.parallel([move(scene.cardY, rowTop - cardTop, MENU_CLOSE_MS), dissolve(scene.ground, 0, MENU_CLOSE_MS)]),
      // It fades as the rows that go with it do (RowMotionView): the others close up once it is gone.
      leave: () => Animated.delay(MENU_CLOSE_MS),
      fly: () => Animated.sequence([move(scene.cardY, landing - cardTop, FLY_MS), dissolve(scene.ground, 0, SETTLE_MS)]),
      sink: () => blend(scene.card, 0, DIALOG_OPEN_MS),
    }[exit]();
    Animated.parallel([blend(scene.menu, 0, MENU_FADE_OUT_MS), move(scene.menuScale, 0.92, MENU_CLOSE_MS)]).start();
    card.start(({finished}) => { if (finished) closed.current(); });
    // The way out is chosen once, from the places of that moment.
  }, [exit]); // eslint-disable-line react-hooks/exhaustive-deps
  useEffect(() => {
    if (exit) return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => { onExit(); return true; });
    return () => back.remove();
  }, [exit, onExit]);

  return <View style={StyleSheet.absoluteFill} pointerEvents={exit ? 'none' : 'auto'} accessibilityViewIsModal={!exit}>
    <Pressable testID="task-menu-overlay" accessibilityRole="button" accessibilityLabel={chatText(language)('cancel')} onPress={onExit} style={StyleSheet.absoluteFill}/>
    <Animated.View style={[styles.menu, {top: place.menu.y, opacity: scene.menu},
      motion && {transformOrigin: below ? 'left top' : 'left bottom', transform: [{scale: scene.menuScale}]}]}
      onLayout={event => onMenuHeight(event.nativeEvent.layout.height)}>
      <GlassMenu testID="task-menu" items={items}/>
    </Animated.View>
    {/* Over the menu, which the card may cross on its way. */}
    <Animated.View pointerEvents="none" importantForAccessibility="no-hide-descendants"
      style={[styles.card, {top: cardTop, height, opacity: scene.card},
        motion && {transform: [{translateY: scene.cardY}, {scale: scene.cardScale}]}]}>
      <RowMotionView motion={exit === 'leave' ? leavingMotion(0) : undefined} style={styles.fill}><View style={[styles.fill, styles.content]}>
        {/* The row's own fill: the pressed one it lifts from, and the resting one it settles into. */}
        <Animated.View style={[styles.rowFill, {opacity: scene.ground.interpolate({inputRange: [0, 1], outputRange: [1, 0]})},
          !exit ? styles.pressed : selected && styles.selected]}/>
        <Animated.View style={[styles.ground, {opacity: scene.ground}]}/>
        {children}
      </View></RowMotionView>
    </Animated.View>
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  card: {position: 'absolute', left: chatMetrics.side - OUTSET, right: chatMetrics.side - OUTSET},
  fill: {flex: 1},
  content: {paddingHorizontal: OUTSET},
  rowFill: {...StyleSheet.absoluteFill, left: OUTSET, right: OUTSET, borderRadius: 8},
  pressed: {backgroundColor: chatColors.fillControl},
  selected: {backgroundColor: chatColors.selection},
  ground: {...StyleSheet.absoluteFill, borderRadius: CARD_RADIUS, backgroundColor: chatColors.surfaceRaisedSolid},
  menu: {position: 'absolute', left: chatMetrics.side - OUTSET},
}));
