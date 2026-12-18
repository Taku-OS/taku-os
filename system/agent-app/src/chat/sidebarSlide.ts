import {Animated, Easing, Keyboard} from 'react-native';
import {chatMotion} from './chatTheme';

/** Slides the sidebar in from the left (0 closed, 1 open) on the native driver. */
export function slideSidebarIn(drawer: Animated.Value) {
  Animated.timing(drawer, {toValue: 1, duration: chatMotion.drawerMs, easing: Easing.bezier(...chatMotion.drawerEase), useNativeDriver: true}).start();
}

/** Slides the sidebar out to the left and the conversation back, then calls [done]. */
export function slideSidebarOut(drawer: Animated.Value, done: () => void) {
  Keyboard.dismiss();
  Animated.timing(drawer, {toValue: 0, duration: chatMotion.drawerCloseMs, easing: Easing.bezier(...chatMotion.drawerEase), useNativeDriver: true})
    .start(({finished}) => { if (finished) done(); });
}
