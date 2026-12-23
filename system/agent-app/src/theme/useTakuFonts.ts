import {useFonts} from 'expo-font';

/** The shared design-system fonts (system/design-system/res/font), the same files every platform bundles. */
export function useTakuFonts() {
  return useFonts({
    TakuCode: require('../../../design-system/res/font/jetbrains_mono_regular.ttf'),
    TakuBody: require('../../../design-system/res/font/hanken_grotesk_regular.ttf'),
    TakuBodyMedium: require('../../../design-system/res/font/hanken_grotesk_medium.ttf'),
    TakuBodySemiBold: require('../../../design-system/res/font/hanken_grotesk_semibold.ttf'),
    TakuDisplay: require('../../../design-system/res/font/space_grotesk_regular.ttf'),
    TakuChinese: require('../../../design-system/res/font/noto_sans_sc_regular.ttf'),
    TakuChineseMedium: require('../../../design-system/res/font/noto_sans_sc_medium.ttf'),
  });
}
