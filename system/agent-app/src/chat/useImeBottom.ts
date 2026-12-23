import {useEffect, useState} from 'react';
import {Keyboard, Platform, useWindowDimensions} from 'react-native';
import {onImeInsets} from '../native/agent';
import {keyboardTop, sheetSpace, type ImeGeometry} from '../model/sheetGeometry';

/** The native IME geometry the chat composer follows (Android 11+), or the keyboard frame on older systems. */
function useImeGeometry(): ImeGeometry | null {
  const {height} = useWindowDimensions();
  const nativeIme = Platform.OS === 'android' && Number(Platform.Version) >= 30;
  const [geometry, setGeometry] = useState<ImeGeometry | null>(null);
  const [legacy, setLegacy] = useState(0);
  useEffect(() => {
    if (nativeIme) {
      const subscription = onImeInsets(setGeometry);
      return () => subscription.remove();
    }
    const show = Keyboard.addListener('keyboardDidShow', event => setLegacy(event.endCoordinates.height));
    const hide = Keyboard.addListener('keyboardDidHide', () => setLegacy(0));
    return () => { show.remove(); hide.remove(); };
  }, [nativeIme]);
  return nativeIme ? geometry : {windowHeight: height, rootTop: 0, rootHeight: height, imeBottom: legacy, visible: legacy > 0};
}

/** How many dp of this edge-to-edge window the keyboard covers; 0 while it is hidden. */
export function useImeBottom(): number {
  const {height} = useWindowDimensions();
  return sheetSpace(useImeGeometry(), height, 0).bottom;
}

/** Where the keyboard starts in this window, for a view that measures its own height; null while it is hidden. */
export const useKeyboardTop = (): number | null => keyboardTop(useImeGeometry());
