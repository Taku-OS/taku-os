/**
 * Presets for one decision (TAKU-555 references; no Figma frame, built on the Figma tokens):
 * a food order from one store, a price comparison with its alert, one recommendation, and a group
 * poll. The chosen dish or option is the selection the buttons send.
 */
import React, {type ReactNode} from 'react';
import {Pressable, StyleSheet, View} from 'react-native';
import {useBoundProp} from '@json-render/react-native';
import {accent, radii} from '../../feed/feedTokens';
import {usePalette} from '../../feed/cardTheme';
import {FeedIcon, FeedTags} from '../../feed/feedVisual';
import {defaultChoice, type FoodOrderData, type PollData, type PriceWatchData, type RecommendationData} from '../../model/presets';
import {ActionRow, Chip, Label, PresetFrame, PresetImage, PresetShell} from './parts';

type Choosable = {text?: string; selection?: string[] | null; binding?: string; children?: ReactNode};
const join = (...parts: (string | undefined)[]) => parts.filter(Boolean).join(' · ');

function useChoice(name: 'food_order' | 'poll', data: unknown, selection: string[] | null | undefined, binding: string | undefined, count: number, children: ReactNode) {
  const [bound, setBound] = useBoundProp<string[] | null | undefined>(selection, binding);
  const choosable = !!binding && count > 1 && React.Children.count(children) > 0;
  return {selected: bound?.[0] ?? defaultChoice(name, data), choose: choosable ? (id: string) => setBound([id]) : undefined};
}

function Status({text}: {text: string}) {
  return <View style={styles.status}><Label text={text} variant="body-sm-medium" tone="inverse" lines={1}/></View>;
}

function Lines({lines, total, note}: {lines?: {label: string; amount: string}[]; total?: string; note?: ReactNode}) {
  if (!lines?.length && !total) return null;
  return <View style={styles.lines}>
    {lines?.map((line, i) => <View key={`${line.label}-${i}`} style={styles.line}>
      <Label text={line.label} tone="secondary" lines={1} style={styles.flex}/><Label text={line.amount} tone="secondary" lines={1}/>
    </View>)}
    {total ? <View style={styles.line}><View style={[styles.flex, styles.inline]}>{note}</View><Label text={total} variant="heading-lg" lines={1}/></View> : null}
  </View>;
}

export function FoodOrderPreset({text, data, selection, binding, children}: Choosable & {data: FoodOrderData}) {
  const colors = usePalette(), {selected, choose} = useChoice('food_order', data, selection, binding, data.items.length, children);
  return <PresetShell text={text}><PresetFrame>
    <View style={styles.store}>
      <PresetImage src={data.store.image} label={data.store.name} width={48} height={48} radius={radii.lg} fallback={data.store.name}/>
      <View style={styles.flex}>
        <Label text={data.store.name} variant="body-lg-medium" lines={1}/>
        {data.store.eta || data.store.rating ? <Label text={join(data.store.eta, data.store.rating)} variant="body-sm" tone="tertiary" lines={1}/> : null}
      </View>
      {data.status ? <Status text={data.status}/> : null}
    </View>
    {data.constraints?.length ? <FeedTags items={data.constraints}/> : null}
    <View style={styles.tiles}>
      {data.items.map(item => {
        const on = !!choose && item.id === selected;
        return <Pressable key={item.id} disabled={!choose} accessibilityRole="radio" accessibilityState={{selected: on}} accessibilityLabel={item.title}
          onPress={() => choose?.(item.id)} style={[styles.tile, {backgroundColor: colors.subtle, borderColor: on ? accent.brand : 'transparent'}]}>
          {item.image ? <PresetImage src={item.image} label={item.title} aspectRatio={4 / 3} radius={radii.lg}/> : null}
          <Label text={item.title} variant="body-md-medium" lines={1}/>
          {item.note ? <Label text={item.note} variant="body-sm" tone="tertiary" lines={1}/> : null}
          <Label text={item.price} variant="body-lg-medium" lines={1}/>
        </Pressable>;
      })}
    </View>
    <Lines lines={data.lines} total={data.total} note={data.withinBudget ? <FeedIcon name="check_circle" tone="green"/> : null}/>
    {data.address ? <View style={styles.inline}><FeedIcon name="locate" tone="tertiary"/><Label text={data.address} tone="secondary" lines={1} style={styles.flex}/></View> : null}
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

export function PriceWatchPreset({text, data, children}: {text?: string; data: PriceWatchData; children?: ReactNode}) {
  const colors = usePalette();
  return <PresetShell text={text}><PresetFrame>
    <View style={styles.store}>
      <PresetImage src={data.product.image} label={data.product.title} width={56} height={56} radius={radii.lg} fallback={data.product.title}/>
      <Label text={data.product.title} variant="body-lg-medium" lines={2} style={styles.flex}/>
      {data.checked ? <Label text={data.checked} variant="body-md-medium" tone="secondary"/> : null}
    </View>
    <View style={styles.rowsTight}>
      {data.offers.map(offer => <View key={offer.id} style={[styles.offer, offer.lowest && {backgroundColor: 'rgba(100,206,116,0.16)'}]}>
        <PresetImage src={offer.icon} label={offer.merchant} width={32} height={32} radius={radii.lg} fallback={offer.merchant}/>
        <View style={styles.flex}>
          <Label text={offer.merchant} variant="body-md-medium" lines={1}/>
          {offer.kind ? <Label text={offer.kind} variant="body-sm" tone="tertiary" lines={1}/> : null}
        </View>
        <View style={styles.price}>
          <Label text={offer.pending ? '…' : offer.price ?? '—'} variant="body-lg-medium" tone={offer.lowest ? 'green' : 'primary'} lines={1}/>
          {offer.note ? <Label text={offer.note} variant="body-sm" tone="tertiary" lines={1}/> : null}
        </View>
      </View>)}
    </View>
    {data.alert ? <View style={[styles.offer, {backgroundColor: colors.subtle}]}>
      <View style={styles.flex}>
        <Label text={data.alert.threshold} variant="body-md-medium" lines={1}/>
        {data.alert.note ? <Label text={data.alert.note} variant="body-sm" tone="tertiary" lines={2}/> : null}
      </View>
      <View accessible accessibilityRole="switch" accessibilityState={{checked: data.alert.enabled, disabled: true}}
        style={[styles.switch, {backgroundColor: data.alert.enabled ? colors.ink : colors.strong}]}>
        <View style={[styles.knob, {backgroundColor: data.alert.enabled ? colors.onInk : '#FFFFFF'}, data.alert.enabled && styles.knobOn]}/>
      </View>
    </View> : null}
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

export function RecommendationPreset({text, data, children}: {text?: string; data: RecommendationData; children?: ReactNode}) {
  const colors = usePalette();
  return <PresetShell text={text}><PresetFrame>
    {data.label ? <View style={styles.inline}><FeedIcon name="lightbulb" tone="brand"/><Label text={data.label} variant="body-sm-medium" tone="brand"/></View> : null}
    <Label text={data.headline} variant="body-xl-medium" lines={2}/>
    {data.tags?.length ? <FeedTags items={data.tags}/> : null}
    {data.pick.image ? <PresetImage src={data.pick.image} label={data.pick.title} aspectRatio={16 / 9}/> : null}
    <View style={[styles.reason, {backgroundColor: colors.subtle}]}>
      <Label text={data.pick.title} variant="body-lg-medium" lines={2}/>
      {data.pick.reason ? <Label text={data.pick.reason} tone="secondary" lines={3}/> : null}
    </View>
    {data.alternatives?.length ? <View style={styles.alternatives}>
      {data.alternatives.map(item => <View key={item.id} style={[styles.alternative, {backgroundColor: colors.subtle}]}>
        <PresetImage src={item.image} label={item.title} width={40} height={40} radius={radii.lg} fallback={item.title}/>
        <Label text={item.title} variant="body-sm" lines={2} style={styles.flex}/>
      </View>)}
    </View> : null}
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

export function PollPreset({text, data, selection, binding, children}: Choosable & {data: PollData}) {
  const colors = usePalette(), {selected, choose} = useChoice('poll', data, selection, binding, data.options.length, children);
  return <PresetShell text={text}><PresetFrame>
    {data.status || data.deadline ? <View style={styles.between}>
      {data.status ? <Status text={data.status}/> : <View/>}
      {data.deadline ? <View style={styles.inline}><FeedIcon name="clock" tone="tertiary"/><Label text={data.deadline} variant="body-sm" tone="tertiary"/></View> : null}
    </View> : null}
    <View>
      <Label text={data.title} variant="body-xl-medium" lines={2}/>
      {data.meta ? <Label text={data.meta} tone="secondary" lines={1}/> : null}
    </View>
    {data.members?.length ? <View style={styles.members}>
      {data.members.map((member, i) => <View key={`${member.name}-${i}`} style={styles.member}>
        <PresetImage src={member.avatar} label={member.name} width={36} height={36} radius={18} fallback={member.name}/>
        <Label text={member.name} variant="body-sm-medium" lines={1}/>
        {member.availability ? <Label text={member.availability} variant="body-sm" tone="tertiary" lines={1}/> : null}
        {member.pref ? <Chip text={member.pref}/> : null}
      </View>)}
    </View> : null}
    <View style={styles.rowsTight}>
      {data.options.map(option => {
        const on = !!choose && option.id === selected;
        return <Pressable key={option.id} disabled={!choose} accessibilityRole="radio" accessibilityState={{selected: on}} accessibilityLabel={option.title}
          onPress={() => choose?.(option.id)} style={[styles.offer, on && {backgroundColor: colors.inset}]}>
          <PresetImage src={option.image} label={option.title} width={48} height={48} radius={radii.lg} fallback={option.title}/>
          <View style={styles.flex}>
            <Label text={option.title} variant="body-md-medium" lines={1}/>
            {option.meta ? <Label text={option.meta} variant="body-sm" tone="tertiary" lines={1}/> : null}
          </View>
          {option.time ? <Chip text={option.time}/> : null}
        </Pressable>;
      })}
    </View>
    {data.confirmed ? <Label text={data.confirmed} variant="body-sm" tone="secondary"/> : null}
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

const styles = StyleSheet.create({
  flex: {flex: 1, minWidth: 0},
  inline: {flexDirection: 'row', alignItems: 'center', gap: 4},
  between: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', gap: 8},
  store: {flexDirection: 'row', alignItems: 'center', gap: 12},
  status: {paddingHorizontal: 8, paddingVertical: 2, borderRadius: radii.full, backgroundColor: accent.brand},
  tiles: {flexDirection: 'row', flexWrap: 'wrap', gap: 8},
  tile: {flexGrow: 1, flexBasis: '45%', minWidth: 0, gap: 4, padding: 6, borderRadius: radii.xl, borderWidth: 1.5},
  lines: {gap: 4},
  line: {flexDirection: 'row', alignItems: 'center', gap: 8},
  rowsTight: {gap: 4},
  offer: {flexDirection: 'row', alignItems: 'center', gap: 12, padding: 8, borderRadius: radii.xl},
  price: {alignItems: 'flex-end', flexShrink: 0, maxWidth: '40%'},
  switch: {width: 40, height: 24, borderRadius: 12, padding: 4},
  knob: {width: 16, height: 16, borderRadius: 8},
  knobOn: {marginLeft: 16},
  reason: {padding: 12, borderRadius: radii.xl, gap: 4},
  alternatives: {flexDirection: 'row', gap: 8},
  alternative: {flex: 1, minWidth: 0, flexDirection: 'row', alignItems: 'center', gap: 8, padding: 6, borderRadius: radii.xl},
  members: {flexDirection: 'row', flexWrap: 'wrap', gap: 8},
  member: {width: '22%', minWidth: 72, alignItems: 'center', gap: 2},
});
