/**
 * One product to order (Figma Feed Starbucks card, 1:1901): brand and store, the product tile,
 * tags, a choosable option such as size, price lines and total. The chosen option is the
 * selection its buttons send.
 */
import React, {type ReactNode} from 'react';
import {Pressable, StyleSheet, View} from 'react-native';
import {useBoundProp} from '@json-render/react-native';
import {radii, surface} from '../../feed/feedTokens';
import {useCardTheme, usePalette} from '../../feed/cardTheme';
import {FeedHeader, FeedTags, FeedText, FeedValue} from '../../feed/feedVisual';
import {defaultChoice, type OrderItemData} from '../../model/presets';
import {ActionRow, Label, PresetFrame, PresetImage, PresetShell, mediaSource} from './parts';

function Options({options, selected, onSelect}: {options: NonNullable<OrderItemData['options']>; selected: string | null; onSelect?: (id: string) => void}) {
  const colors = usePalette(), dark = useCardTheme() === 'dark';
  return <View accessibilityRole="radiogroup" style={[styles.segmented, {backgroundColor: colors.control}]}>
    {options.map(option => {
      const active = option.id === selected;
      return <Pressable key={option.id} accessibilityRole="radio" accessibilityState={{selected: active, disabled: !onSelect}} accessibilityLabel={option.label}
        disabled={!onSelect} onPress={() => onSelect?.(option.id)} style={[styles.segment, active && {backgroundColor: dark ? colors.strong : surface[800]}]}>
        <FeedText text={option.label} lines={1}/>
      </Pressable>;
    })}
  </View>;
}

export function OrderItemPreset({text, data, selection, binding, children}: {
  text?: string; data: OrderItemData; selection?: string[] | null; binding?: string; children?: ReactNode;
}) {
  const [bound, setBound] = useBoundProp<string[] | null | undefined>(selection, binding);
  const selected = bound?.[0] ?? defaultChoice('order_item', data);
  const lines = data.lines ?? [];
  const total = data.total ?? lines.at(-1)?.amount;
  return <PresetShell text={text}><PresetFrame>
    <FeedHeader icon={mediaSource(data.brandIcon)} title={data.brand} trailing={data.store ?? data.status} trailingIcon={data.store ? 'locate' : undefined}/>
    <View style={styles.body}>
      <View style={[styles.product, {backgroundColor: usePalette().inset}]}>
        <PresetImage src={data.item.image} label={data.item.name} width="100%" height="100%" fit="contain" fallback={data.item.name}/>
      </View>
      <View style={styles.details}>
        <View style={styles.title}>
          <Label text={data.item.name} variant="body-xl-medium" lines={2}/>
          {data.store && data.status ? <Label text={data.status} variant="body-sm" tone="tertiary" lines={1}/> : null}
          {data.item.tags?.length ? <FeedTags items={data.item.tags}/> : null}
        </View>
        {data.options?.length ? <Options options={data.options} selected={selected} onSelect={binding ? id => setBound([id]) : undefined}/> : null}
        {total ? <FeedValue text={total} size="xl"/> : null}
      </View>
    </View>
    {lines.length > 1 ? <View style={styles.lines}>
      {lines.map((line, i) => <View key={`${line.label}-${i}`} style={styles.line}>
        <Label text={line.label} tone="secondary" lines={1} style={styles.flex}/>
        <Label text={line.amount} tone="secondary" lines={1}/>
      </View>)}
    </View> : null}
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

const styles = StyleSheet.create({
  body: {flexDirection: 'row', gap: 8, alignItems: 'stretch'},
  product: {flex: 1, aspectRatio: 1, minWidth: 0, borderRadius: radii.xl, overflow: 'hidden', padding: 8},
  details: {flex: 1, minWidth: 0, gap: 8, justifyContent: 'space-between'},
  title: {gap: 4},
  segmented: {flexDirection: 'row', padding: 4, borderRadius: radii.full, alignSelf: 'stretch'},
  segment: {flex: 1, minWidth: 0, alignItems: 'center', justifyContent: 'center', paddingHorizontal: 2, paddingVertical: 4, borderRadius: radii.full},
  lines: {gap: 4},
  line: {flexDirection: 'row', alignItems: 'center', gap: 8},
  flex: {flex: 1, minWidth: 0},
});
