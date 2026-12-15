/**
 * Agent replies on the light session page, through the same native `react-native-enriched-markdown`
 * renderer the chat uses (GitHub flavour, highlighted code), with Direction A's light type.
 */
import React, {memo} from 'react';
import {Linking, StyleSheet} from 'react-native';
import {EnrichedMarkdownText, type MarkdownStyle} from 'react-native-enriched-markdown';
import {isWebUrl} from '../native/MarkdownLinks';

const ink = '#1B1B1B', secondary = 'rgba(0,0,0,0.64)', hairline = 'rgba(0,0,0,0.08)';
const body = {fontFamily: 'TakuBody', fontSize: 15.5, lineHeight: 23, color: ink, marginTop: 0, marginBottom: 10};
const heading = {...body, fontFamily: 'TakuBodyMedium', fontWeight: 'normal' as const};
const style: MarkdownStyle = {
  paragraph: body,
  h1: {...heading, fontSize: 21, lineHeight: 28, marginTop: 10},
  h2: {...heading, fontSize: 18.5, lineHeight: 26, marginTop: 8},
  h3: {...heading, fontSize: 16.5, lineHeight: 24, marginTop: 6},
  h4: heading, h5: heading, h6: heading,
  list: {...body, marginLeft: 22, gapWidth: 8, bulletColor: secondary, markerColor: secondary},
  strong: {fontFamily: 'TakuBodyMedium', fontWeight: 'normal', color: ink},
  link: {fontFamily: 'TakuBody', color: '#0066A8', underline: true},
  blockquote: {...body, color: secondary, borderColor: 'rgba(0,0,0,0.2)', borderWidth: 3, gapWidth: 8, padding: 8, borderRadius: 8, backgroundColor: 'rgba(0,0,0,0.03)'},
  code: {fontFamily: 'TakuCode', fontSize: 13.5, color: '#2C3440', backgroundColor: 'rgba(0,0,0,0.05)'},
  codeBlock: {...body, fontFamily: 'TakuCode', fontSize: 12.5, lineHeight: 19, color: '#2C3440', backgroundColor: '#EEF1F5',
    borderColor: hairline, borderWidth: 1, borderRadius: 14, padding: 12,
    syntaxColors: {keyword: '#CF222E', string: '#0A3069', number: '#0550AE', constant: '#0550AE', comment: '#6E7781', function: '#8250DF',
      type: '#953800', property: '#0550AE', tag: '#116329', attribute: '#0550AE', operator: '#2C3440', punctuation: '#2C3440', variable: '#2C3440', embedded: '#2C3440'}},
  table: {...body, fontSize: 13.5, lineHeight: 20, headerFontFamily: 'TakuBodyMedium', headerBackgroundColor: 'rgba(0,0,0,0.05)', headerTextColor: ink,
    rowEvenBackgroundColor: '#FFFFFF', rowOddBackgroundColor: '#F6F7F9', borderColor: hairline, borderWidth: 1, borderRadius: 8,
    cellPaddingHorizontal: 10, cellPaddingVertical: 6},
  thematicBreak: {color: hairline, height: 1, marginTop: 10, marginBottom: 10},
};
const flags = {latexMath: false};
const openLink = ({url}: {url: string}) => { if (isWebUrl(url)) void Linking.openURL(url.trim()).catch(() => {}); };

export const StewardMarkdown = memo(function StewardMarkdown({text}: {text: string}) {
  return <EnrichedMarkdownText markdown={text} markdownStyle={style} flavor="github" selectable allowFontScaling allowTrailingMargin={false}
    textBreakStrategy="simple" md4cFlags={flags} enableTaskListItemToggle={false} onLinkPress={openLink} containerStyle={styles.width}/>;
});

const styles = StyleSheet.create({width: {alignSelf: 'stretch'}});
