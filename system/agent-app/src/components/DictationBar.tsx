/**
 * Figma 1-5 "voice text", inside the chat's composer pill while dictating: the running
 * transcript fading out at the edge when it overflows, the "Voice waveform · Gap 2" strip and the
 * stop button (a solid disc with a 12 dp rounded square: white with a dark square on the dark
 * chat, inverted on the light one). The same geometry as the home's
 * Compose composer (modules/taku-home …/ui/assistant/Composer.kt, DictationLine/DictationMeter).
 */
import React, {useEffect, useRef, useState} from 'react';
import {ActivityIndicator, Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import {chatColors, chatType, themedStyles} from '../chat/chatTheme';
import {containsChinese} from '../theme';
import {barHeights, dictationFadingEdge} from '../chat/dictationText';

type Props = {
  transcript: string;
  placeholder: string;
  levels: number[];
  finishing: boolean;
  stopLabel: string;
  onStop: () => void;
};

const DOTS = 22, BARS = 6, UNIT = 3, PITCH = 5, FADE = 64;
export function DictationBar({transcript, placeholder, levels, finishing, stopLabel, onStop}: Props) {
  const scroll = useRef<React.ComponentRef<typeof ScrollView>>(null);
  const [viewportWidth, setViewportWidth] = useState(0);
  const [contentWidth, setContentWidth] = useState(0);
  const heights = barHeights(levels);
  const empty = !transcript;
  const fadingEdgeLength = dictationFadingEdge(contentWidth, viewportWidth, FADE);
  const overflows = fadingEdgeLength !== 0;

  useEffect(() => {
    if (overflows) scroll.current?.scrollToEnd({animated: false});
    else scroll.current?.scrollTo({x: 0, animated: false});
  }, [overflows, contentWidth, viewportWidth]);

  return <>
    <View style={styles.textBox}>
      {/* One line; native alpha fadingEdgeLength blends cleanly over light and dark translucent glass only on the clipped leading edge. */}
      <ScrollView ref={scroll} horizontal scrollEnabled={false} fadingEdgeLength={fadingEdgeLength} showsHorizontalScrollIndicator={false}
        onLayout={event => setViewportWidth(event.nativeEvent.layout.width)}
        contentContainerStyle={styles.textContent}
        onContentSizeChange={width => setContentWidth(width)}>
        <Text testID="dictation-transcript" numberOfLines={1} accessibilityLiveRegion="polite"
          style={[chatType.bodyLg(containsChinese(transcript || placeholder)), empty ? styles.placeholder : styles.transcript]}>
          {transcript || placeholder}
        </Text>
      </ScrollView>
    </View>
    <View testID="dictation-waveform" style={styles.wave} accessibilityElementsHidden importantForAccessibility="no-hide-descendants">
      {Array.from({length: DOTS}, (_, i) => <View key={`d${i}`} style={styles.dot}/>)}
      {heights.map((height, i) => <View key={`b${i}`} style={[styles.bar, {height, opacity: i === BARS - 1 ? 0.38 : 0.55}]}/>)}
    </View>
    <Pressable testID="dictation-stop" accessibilityRole="button" accessibilityLabel={stopLabel} accessibilityState={{busy: finishing}}
      disabled={finishing} onPress={onStop} style={({pressed}) => [styles.stop, pressed && {opacity: 0.8}]}>
      {finishing ? <ActivityIndicator size="small" color={chatColors.iconOnInverse}/> : <View style={styles.stopGlyph}/>}
    </Pressable>
  </>;
}

const styles = themedStyles(() => StyleSheet.create({
  textBox: {flex: 1, minWidth: 0, height: 40, justifyContent: 'center', overflow: 'hidden'},
  textContent: {alignItems: 'center', minHeight: '100%', paddingRight: 12},
  transcript: {color: chatColors.textSecondary},
  placeholder: {color: chatColors.placeholder},
  wave: {height: 32, flexDirection: 'row', alignItems: 'center', gap: PITCH - UNIT, flexShrink: 0},
  dot: {width: UNIT, height: UNIT, borderRadius: UNIT / 2, backgroundColor: chatColors.icon, opacity: 0.2},
  bar: {width: UNIT, borderRadius: UNIT / 2, backgroundColor: chatColors.icon},
  stop: {width: 40, height: 40, borderRadius: 20, backgroundColor: chatColors.stopFill, alignItems: 'center', justifyContent: 'center', flexShrink: 0},
  stopGlyph: {width: 12, height: 12, borderRadius: 4, backgroundColor: chatColors.stopGlyph},
}));
