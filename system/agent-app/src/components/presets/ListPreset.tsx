/**
 * The generic result card (after Poki's AnyAppList): the source app, then one row per item with
 * title, subtitle, detail and the value that decides the choice on the right. Rows without an
 * image show the item's initial in a tile, never a numbered circle. It is also what a preset with
 * invalid data falls back to, so a reply is never only text.
 */
import React, {type ReactNode} from 'react';
import {Pressable, StyleSheet, View} from 'react-native';
import {useBoundProp} from '@json-render/react-native';
import {radii} from '../../feed/feedTokens';
import {usePalette} from '../../feed/cardTheme';
import {FeedHeader} from '../../feed/feedVisual';
import {defaultChoice, type ListData} from '../../model/presets';
import {ActionRow, Label, PresetFrame, PresetImage, PresetShell, mediaSource} from './parts';

type Item = ListData['items'][number];

function Row({item, selected, onSelect}: {item: Item; selected: boolean; onSelect?: () => void}) {
  const colors = usePalette();
  const body = <>
    <PresetImage src={item.image} label={item.title} width={48} height={48} radius={radii.lg} fallback={item.title}/>
    <View style={styles.text}>
      <Label text={item.title} variant="body-md-medium" lines={2}/>
      {item.subtitle ? <Label text={item.subtitle} variant="body-sm" tone="secondary" lines={2}/> : null}
      {item.detail ? <Label text={item.detail} variant="body-sm" tone="tertiary" lines={3}/> : null}
    </View>
    {item.value || item.valueNote ? <View style={styles.value}>
      {item.value ? <Label text={item.value} variant="body-lg-medium" lines={1}/> : null}
      {item.valueNote ? <Label text={item.valueNote} variant="body-sm" tone="tertiary" lines={1}/> : null}
    </View> : null}
  </>;
  const style = [styles.row, selected && {backgroundColor: colors.inset}];
  return onSelect ? <Pressable accessibilityRole="radio" accessibilityState={{selected}} accessibilityLabel={item.title} onPress={onSelect}
    style={({pressed}) => [style, pressed && styles.pressed]}>{body}</Pressable> : <View style={style}>{body}</View>;
}

export function ListPreset({text, data, selection, binding, children}: {
  text?: string; data: ListData; selection?: string[] | null; binding?: string; children?: ReactNode;
}) {
  const [bound, setBound] = useBoundProp<string[] | null | undefined>(selection, binding);
  const choosable = !!binding && data.items.length > 1 && React.Children.count(children) > 0;
  const selected = choosable ? bound?.[0] ?? defaultChoice('list', data) : null;
  return <PresetShell text={text}><PresetFrame>
    {data.app ? <FeedHeader icon={mediaSource(data.icon)} title={data.app} trailing={data.items.length > 1 ? String(data.items.length) : undefined}/> : null}
    {data.heading || data.subheading ? <View style={styles.heading}>
      {data.heading ? <Label text={data.heading} variant="body-lg-medium" lines={2}/> : null}
      {data.subheading ? <Label text={data.subheading} tone="secondary" lines={3}/> : null}
    </View> : null}
    <View style={styles.rows}>
      {data.items.map(item => <Row key={item.id} item={item} selected={item.id === selected} onSelect={choosable ? () => setBound([item.id]) : undefined}/>)}
    </View>
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

const styles = StyleSheet.create({
  heading: {gap: 2},
  rows: {gap: 4},
  row: {flexDirection: 'row', alignItems: 'flex-start', gap: 12, padding: 8, borderRadius: radii.xl},
  pressed: {opacity: 0.6},
  text: {flex: 1, minWidth: 0, gap: 2},
  value: {alignItems: 'flex-end', flexShrink: 0, maxWidth: '35%'},
});
