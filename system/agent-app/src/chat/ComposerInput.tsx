import React from 'react';
import {StyleSheet, Text, TextInput, View} from 'react-native';

type Props = React.ComponentPropsWithRef<typeof TextInput> & {
  value: string;
  stacked: boolean;
  availableHeight: number;
};

/**
 * A controlled draft can change before Android reports the input's new content size.
 * Let native text layout size the field in the same pass, at the actual width and font.
 * The editable view fills that space and keeps its own selection and overflow scrolling.
 */
export function ComposerInput({value, stacked, availableHeight, style, onLayout, ...props}: Props) {
  const textStyle = [style, styles.text, stacked && styles.inset];
  // Give a final empty line a glyph to measure without changing the draft or caret.
  const measureText = !value || value.endsWith('\n') ? value + '\u200b' : value;
  const bounds = {minHeight: 40, maxHeight: availableHeight < 500 ? 96 : 144};
  return <View onLayout={onLayout} style={[stacked ? styles.stacked : styles.inline, bounds]}>
    <Text aria-hidden accessible={false} pointerEvents="none" textBreakStrategy="simple" style={[textStyle, styles.measure]}>
      {measureText}
    </Text>
    <TextInput {...props} value={value} multiline textBreakStrategy="simple" style={[textStyle, StyleSheet.absoluteFill]}/>
  </View>;
}

const styles = StyleSheet.create({
  inline: {flex: 1, minWidth: 0},
  stacked: {alignSelf: 'stretch'},
  text: {paddingHorizontal: 0, paddingVertical: 8, margin: 0},
  inset: {paddingHorizontal: 8},
  measure: {opacity: 0},
});
