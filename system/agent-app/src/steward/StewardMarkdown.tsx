/**
 * Agent replies on the session page, through the same native `react-native-enriched-markdown`
 * renderer the chat uses (GitHub flavour, highlighted code), with Direction A's type.
 */
import React, {memo, useMemo} from 'react';
import {Linking, StyleSheet} from 'react-native';
import {EnrichedMarkdownText, type MarkdownStyle} from 'react-native-enriched-markdown';
import {isWebUrl} from '../native/MarkdownLinks';
import {pick, stewardStyles, useStewardPalette, type StewardPalette} from './palette.ts';

const syntax = stewardStyles(() => pick({
  keyword: ['#CF222E', '#FF8A84'], string: ['#0A3069', '#A5D6FF'], value: ['#0550AE', '#79C0FF'], comment: ['#6E7781', '#9BA4AE'],
  function: ['#8250DF', '#D2A8FF'], type: ['#953800', '#FFB077'], tag: ['#116329', '#7EE787'], oddRow: ['#F6F7F9', '#2E3035'],
}));
function markdownStyle(ink: StewardPalette): MarkdownStyle {
  const body = {fontFamily: 'TakuBody', fontSize: 15.5, lineHeight: 23, color: ink.primary, marginTop: 0, marginBottom: 10};
  const heading = {...body, fontFamily: 'TakuBodyMedium', fontWeight: 'normal' as const};
  return {
    paragraph: body,
    h1: {...heading, fontSize: 21, lineHeight: 28, marginTop: 10},
    h2: {...heading, fontSize: 18.5, lineHeight: 26, marginTop: 8},
    h3: {...heading, fontSize: 16.5, lineHeight: 24, marginTop: 6},
    h4: heading, h5: heading, h6: heading,
    list: {...body, marginLeft: 22, gapWidth: 8, bulletColor: ink.secondary, markerColor: ink.secondary},
    strong: {fontFamily: 'TakuBodyMedium', fontWeight: 'normal', color: ink.primary},
    link: {fontFamily: 'TakuBody', color: ink.link, underline: true},
    blockquote: {...body, color: ink.secondary, borderColor: ink.quoteEdge, borderWidth: 3, gapWidth: 8, padding: 8, borderRadius: 8, backgroundColor: ink.quote},
    code: {fontFamily: 'TakuCode', fontSize: 13.5, color: ink.codeText, backgroundColor: ink.wash},
    codeBlock: {...body, fontFamily: 'TakuCode', fontSize: 12.5, lineHeight: 19, color: ink.codeText, backgroundColor: ink.code,
      borderColor: ink.edge, borderWidth: 1, borderRadius: 14, padding: 12,
      syntaxColors: {keyword: syntax.keyword, string: syntax.string, number: syntax.value, constant: syntax.value, comment: syntax.comment, function: syntax.function,
        type: syntax.type, property: syntax.value, tag: syntax.tag, attribute: syntax.value, operator: ink.codeText, punctuation: ink.codeText, variable: ink.codeText, embedded: ink.codeText}},
    table: {...body, fontSize: 13.5, lineHeight: 20, headerFontFamily: 'TakuBodyMedium', headerBackgroundColor: ink.wash, headerTextColor: ink.primary,
      rowEvenBackgroundColor: ink.tile, rowOddBackgroundColor: syntax.oddRow, borderColor: ink.edge, borderWidth: 1, borderRadius: 8,
      cellPaddingHorizontal: 10, cellPaddingVertical: 6},
    thematicBreak: {color: ink.edge, height: 1, marginTop: 10, marginBottom: 10},
  };
}
const flags = {latexMath: false};
const openLink = ({url}: {url: string}) => { if (isWebUrl(url)) void Linking.openURL(url.trim()).catch(() => {}); };

export const StewardMarkdown = memo(function StewardMarkdown({text}: {text: string}) {
  const ink = useStewardPalette();
  const style = useMemo(() => markdownStyle(ink), [ink]);
  return <EnrichedMarkdownText markdown={text} markdownStyle={style} flavor="github" selectable allowFontScaling allowTrailingMargin={false}
    textBreakStrategy="simple" md4cFlags={flags} enableTaskListItemToggle={false} onLinkPress={openLink} containerStyle={styles.width}/>;
});

const styles = StyleSheet.create({width: {alignSelf: 'stretch'}});
