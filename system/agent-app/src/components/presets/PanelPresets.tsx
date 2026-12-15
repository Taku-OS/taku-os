/**
 * Presets made for Panel pages (Figma Panel Kyoto 1:5124 and My Device 338:4118): a trip
 * itinerary with day tabs and a photo timeline, one device page with a large name over its photo,
 * and the row of related apps at the top of a page.
 */
import React, {type ReactNode} from 'react';
import {Pressable, StyleSheet, View} from 'react-native';
import {useBoundProp} from '@json-render/react-native';
import {accent, radii, surface} from '../../feed/feedTokens';
import {CardThemeContext, usePalette} from '../../feed/cardTheme';
import {FeedIcon} from '../../feed/feedVisual';
import {defaultChoice, type AppGroupData, type DeviceData, type ItineraryData} from '../../model/presets';
import {ActionRow, Chip, Label, PresetFrame, PresetImage, PresetShell, mediaSource} from './parts';

type Props<D> = {text?: string; data: D; children?: ReactNode};

/** The Feed timeline (1:1901, Panel Kyoto): a marker rail, then a tinted row with photo, time, title and note. */
function Timeline({stops}: {stops: ItineraryData['days'][number]['stops']}) {
  const colors = usePalette();
  return <View>
    {stops.map((stop, i) => <View key={`${stop.time}-${i}`} style={styles.stopRow}>
      <View style={styles.rail}>
        <View style={[styles.railLine, {backgroundColor: i ? colors.hairline : 'transparent'}]}/>
        <View style={[styles.marker, {backgroundColor: colors.inset}]}><Label text={String(i + 1)} variant="body-sm-medium" tone="muted"/></View>
        <View style={[styles.railLine, {backgroundColor: i < stops.length - 1 ? colors.hairline : 'transparent'}]}/>
      </View>
      <View style={[styles.stop, {backgroundColor: colors.inset}, i < stops.length - 1 && styles.gap]}>
        {stop.image ? <PresetImage src={stop.image} label={stop.title} width={72} height={72} radius={radii.base}/> : null}
        <View style={styles.stopText}>
          <View style={[styles.badge, {backgroundColor: colors.subtle}]}><Label text={stop.time} variant="body-sm" tone="tertiary"/></View>
          <Label text={stop.title} variant="body-lg-medium" tone="secondary" lines={1}/>
          {stop.note ? <Label text={stop.note} tone="tertiary" lines={2}/> : null}
          {stop.warning ? <Label text={stop.warning} variant="body-sm-medium" tone="brand" lines={2}/> : null}
        </View>
      </View>
    </View>)}
  </View>;
}

export function ItineraryPreset({text, data, selection, binding, children}: Props<ItineraryData> & {selection?: string[] | null; binding?: string}) {
  const colors = usePalette();
  const [bound, setBound] = useBoundProp<string[] | null | undefined>(selection, binding);
  const selected = bound?.[0] ?? defaultChoice('itinerary', data);
  const day = data.days.find(item => item.id === selected) ?? data.days[0];
  const cover = mediaSource(data.cover);
  return <PresetShell text={text}><PresetFrame>
    {cover ? <View style={styles.cover}>
      <View style={StyleSheet.absoluteFill}><PresetImage src={data.cover} width="100%" height="100%" radius={radii.xl}/></View>
      <View style={styles.coverText}>
        <Label text={data.title} variant="heading-xl" tone="inverse" lines={1}/>
        {data.dateRange ? <Label text={data.dateRange} tone="inverseSoft" lines={1}/> : null}
      </View>
    </View> : <View>
      <Label text={data.title} variant="heading-xl" lines={1}/>
      {data.dateRange ? <Label text={data.dateRange} tone="secondary" lines={1}/> : null}
    </View>}
    {data.days.length > 1 ? <View accessibilityRole="tablist" style={styles.tabs}>
      {data.days.map(item => {
        const on = item.id === day?.id;
        return <Pressable key={item.id} accessibilityRole="tab" accessibilityState={{selected: on}} accessibilityLabel={item.label}
          disabled={!binding} onPress={() => setBound([item.id])} style={[styles.tab, {backgroundColor: on ? colors.ink : colors.subtle}]}>
          <Label text={item.label} variant="body-sm-medium" lines={1} style={on ? {color: colors.onInk} : null}/>
          {item.date ? <Label text={item.date} variant="body-sm" tone="tertiary" lines={1} style={on ? {color: colors.onInk, opacity: 0.7} : null}/> : null}
        </Pressable>;
      })}
    </View> : null}
    {day ? <Timeline stops={day.stops}/> : null}
    {data.bookings?.length ? <View style={styles.bookings}>
      {data.bookings.map((booking, i) => <View key={`${booking.kind}-${i}`} style={[styles.booking, {backgroundColor: colors.subtle}]}>
        <Label text={booking.kind} variant="body-sm" tone="tertiary" lines={1}/>
        <Label text={booking.title} variant="body-md-medium" lines={2}/>
        {booking.status ? <Chip text={booking.status}/> : null}
      </View>)}
    </View> : null}
    {data.notice ? <View style={[styles.notice, {backgroundColor: 'rgba(255,113,62,0.14)'}]}><Label text={data.notice} variant="body-sm" tone="secondary" lines={3}/></View> : null}
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

/** My Device (338:4118): the device name set large over its photo, with status pills and tiles below. */
export function DevicePreset({text, data, children}: Props<DeviceData>) {
  const colors = usePalette(), image = mediaSource(data.image);
  const dots = {green: '#34C759', brand: accent.brand, info: '#3B82F6'};
  return <PresetShell text={text}><View style={styles.device}>
    <View style={[styles.hero, {backgroundColor: colors.inset}, !image && styles.heroPlain]}>
      {image ? <View style={StyleSheet.absoluteFill}><PresetImage src={data.image} width="100%" height="100%" radius={radii['3xl']} fit="contain"/></View> : null}
      <View style={styles.heroText}>
        <Label text={data.name.toUpperCase()} variant="heading-2xl" lines={2} style={styles.heroName}/>
        {data.subtitle ? <Label text={data.subtitle} tone="secondary" lines={1}/> : null}
      </View>
      {data.status?.length ? <CardThemeContext.Provider value="light"><View style={styles.pills}>
        {data.status.map((pill, i) => <View key={`${pill.label}-${i}`} style={styles.pill}>
          {pill.tone ? <View style={[styles.dot, {backgroundColor: dots[pill.tone]}]}/> : null}
          <Label text={pill.label} variant="body-sm" tone="secondary" lines={1}/>
        </View>)}
      </View></CardThemeContext.Provider> : null}
    </View>
    {data.tiles?.length ? <View style={styles.tiles}>
      {data.tiles.map(tile => <View key={tile.id} style={[styles.tile, {backgroundColor: colors.card}]}>
        <View style={[styles.tileIcon, {backgroundColor: colors.inset}]}><FeedIcon name={!tile.icon || tile.icon === 'other' ? 'lightbulb' : tile.icon} tone="secondary" pixels={20}/></View>
        <Label text={tile.name} tone="secondary" lines={1}/>
        <Label text={tile.state} variant="heading-lg" tone="secondary" lines={1}/>
      </View>)}
    </View> : null}
    <ActionRow>{children}</ActionRow>
  </View></PresetShell>;
}

/** The app folder row at the top of the Kyoto page: round app icons with their names. */
export function AppGroupPreset({text, data, children}: Props<AppGroupData>) {
  const colors = usePalette();
  return <PresetShell text={text}><View style={styles.group}>
    {data.title ? <Label text={data.title} variant="heading-xl" lines={1}/> : null}
    <View style={styles.apps}>
      {data.apps.map((app, i) => <View key={`${app.name}-${i}`} style={styles.app}>
        <View style={[styles.appIcon, {backgroundColor: colors.card}]}>
          <PresetImage src={app.icon} label={app.name} width={40} height={40} radius={20} fallback={app.name}/>
        </View>
        <Label text={app.name} variant="body-sm" tone="secondary" lines={1} align="center"/>
      </View>)}
    </View>
    <ActionRow>{children}</ActionRow>
  </View></PresetShell>;
}

const styles = StyleSheet.create({
  cover: {height: 132, borderRadius: radii.xl, overflow: 'hidden', justifyContent: 'flex-end'},
  coverText: {padding: 12, backgroundColor: 'rgba(0,0,0,0.24)'},
  tabs: {flexDirection: 'row', gap: 6},
  tab: {flex: 1, minWidth: 0, alignItems: 'center', paddingVertical: 6, borderRadius: radii.lg},
  stopRow: {flexDirection: 'row', gap: 8},
  rail: {width: 18, alignItems: 'center'},
  railLine: {flex: 1, width: 1},
  marker: {width: 18, height: 18, borderRadius: 9, alignItems: 'center', justifyContent: 'center'},
  stop: {flex: 1, minWidth: 0, flexDirection: 'row', gap: 4, borderRadius: radii.lg, padding: 4},
  gap: {marginBottom: 8},
  stopText: {flex: 1, minWidth: 0, gap: 4, padding: 4, justifyContent: 'center'},
  badge: {alignSelf: 'flex-start', borderRadius: radii.base, paddingHorizontal: 4, paddingVertical: 2},
  bookings: {flexDirection: 'row', gap: 8},
  booking: {flex: 1, minWidth: 0, padding: 10, borderRadius: radii.xl, gap: 4, alignItems: 'flex-start'},
  notice: {padding: 12, borderRadius: radii.xl},
  device: {gap: 12},
  hero: {height: 260, borderRadius: radii['3xl'], overflow: 'hidden', justifyContent: 'space-between'},
  // Without a photo the name and pills need only their own height.
  heroPlain: {height: 150},
  heroText: {position: 'absolute', left: 16, right: 16, top: 16, gap: 4},
  heroName: {fontSize: 44, lineHeight: 46, letterSpacing: -0.88},
  pills: {position: 'absolute', left: 12, right: 12, bottom: 12, flexDirection: 'row', flexWrap: 'wrap', gap: 6},
  pill: {flexDirection: 'row', alignItems: 'center', gap: 4, paddingHorizontal: 12, paddingVertical: 6, borderRadius: 16, backgroundColor: surface[800]},
  dot: {width: 6, height: 6, borderRadius: 3},
  tiles: {flexDirection: 'row', flexWrap: 'wrap', gap: 12},
  tile: {flexGrow: 1, flexBasis: '40%', minWidth: 0, padding: 12, borderRadius: radii['3xl'], gap: 6},
  tileIcon: {width: 40, height: 40, borderRadius: 20, alignItems: 'center', justifyContent: 'center', marginBottom: 12},
  group: {gap: 12},
  apps: {flexDirection: 'row', flexWrap: 'wrap', gap: 12},
  app: {width: 64, alignItems: 'center', gap: 4},
  appIcon: {width: 56, height: 56, borderRadius: 28, alignItems: 'center', justifyContent: 'center'},
});
