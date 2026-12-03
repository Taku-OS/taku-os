import React, {useState, type ReactNode} from 'react';
import {Pressable, StyleSheet, Text, View, useWindowDimensions} from 'react-native';
import Svg, {Defs, LinearGradient, Rect, Stop} from 'react-native-svg';
import {chatColors, chatMetrics, chatType, getChatAppearance, themedStyles} from './chatTheme';
import {chatText, type ChatTextKey} from './chatText';

/** Figma 300:677 / 300:686: hug the reply, leaving 48dp at the opposite edge. */
export function AssistantBubble({children}: {children: ReactNode}) {
  const {width} = useWindowDimensions();
  return <View style={[styles.bubble, {maxWidth: Math.max(0, width - chatMetrics.side * 2 - chatMetrics.bubbleMinInset)}]}>{children}</View>;
}

const quickStarts: readonly (readonly [label: ChatTextKey, prompt: ChatTextKey])[] = [
  ['quickTicket', 'quickTicketPrompt'], ['quickWeek', 'quickWeekPrompt'],
  ['quickMessage', 'quickMessagePrompt'], ['quickResearch', 'quickResearchPrompt'],
];

/**
 * The quick starts under TAKU's greeting in an empty conversation (Zile's wireframe): quiet
 * capsules in the reply's own tone. One hands the composer an opening line to finish.
 */
export function QuickStarts({language, onStart}: {language: 'en' | 'zh'; onStart: (prompt: string) => void}) {
  const t = chatText(language);
  return <View testID="quick-starts" style={styles.quickStarts}>
    {quickStarts.map(([label, prompt]) => <Pressable key={label} testID={`quick-start-${label}`} accessibilityRole="button" accessibilityLabel={t(label)}
      onPress={() => onStart(t(prompt))} style={({pressed}) => [styles.quickStart, pressed && styles.quickStartPressed]}>
      <Text numberOfLines={1} style={[chatType.bodyMdMedium(language === 'zh'), styles.quickStartText]}>{t(label)}</Text>
    </Pressable>)}
  </View>;
}

/**
 * White opacity of the rim along the light's diagonal: the lit corner, the two sides, the far
 * corner. The Figma GLASS (light −45°, intensity 0.8, refraction 0.96, depth 32; side task
 * 1725:5528 / 1725:5685) renders an even hairline about 20 levels above the #202020 / 64 % fill,
 * a little brighter along that diagonal, never a bright corner flare.
 */
const GLASS_RIM = {lit: 0.14, side: 0.06, far: 0.11} as const;

/**
 * The Figma GLASS edge: a thin, even rim over the translucent fill. Composer, title-row buttons,
 * menus, dialogs and fields share it; [radius] follows their corners.
 */
export function GlassRim({radius, fine = false}: {radius: number; fine?: boolean}) {
  const [size, setSize] = useState({width: 0, height: 0});
  // Chat GLASS has a sub-dp edge, not a conventional outlined button. Keep the
  // existing weight elsewhere until those surfaces' frames are reviewed.
  const stroke = fine ? 0.5 : 1;
  const inset = stroke / 2;
  return <View pointerEvents="none" style={StyleSheet.absoluteFill} onLayout={e => setSize(e.nativeEvent.layout)}>
    {size.width > 0 && <Svg width={size.width} height={size.height}>
      <Defs><LinearGradient id="glass-rim" x1="0%" y1="0%" x2="100%" y2="100%">
        <Stop offset="0" stopColor="#FFFFFF" stopOpacity={GLASS_RIM.lit}/>
        <Stop offset="0.5" stopColor="#FFFFFF" stopOpacity={GLASS_RIM.side}/>
        <Stop offset="1" stopColor="#FFFFFF" stopOpacity={GLASS_RIM.far}/>
      </LinearGradient></Defs>
      <Rect x={inset} y={inset} width={Math.max(0, size.width - stroke)} height={Math.max(0, size.height - stroke)}
        rx={Math.max(0, Math.min(radius, size.height / 2, size.width / 2) - inset)} fill="none" stroke="url(#glass-rim)" strokeWidth={stroke}/>
    </Svg>}
  </View>;
}

/** The composer's rim: the one-line pill, or Rounded/3xl once it holds several lines. */
export function ComposerGlassRim({multiline}: {multiline: boolean}) {
  return <GlassRim radius={multiline ? 24 : 32} fine={getChatAppearance() === 'dark'}/>;
}

const styles = themedStyles(() => StyleSheet.create({
  bubble: {alignSelf: 'flex-start', backgroundColor: chatColors.assistantBubble, borderRadius: 16,
    borderBottomLeftRadius: 4, padding: 8, gap: 8},
  quickStarts: {flexDirection: 'row', flexWrap: 'wrap', gap: 8},
  quickStart: {height: 38, borderRadius: 19, paddingHorizontal: 14, alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.assistantBubble},
  quickStartPressed: {opacity: 0.7},
  quickStartText: {color: chatColors.textPrimary, fontSize: 13, lineHeight: 18},
}));
