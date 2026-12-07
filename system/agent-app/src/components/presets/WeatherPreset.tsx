/**
 * Weather for one place (TAKU-555 01; no Figma frame, built on the Figma feed tokens): a sky
 * gradient scene with the temperature as the hero and the forecast days below. The scene and its
 * white labels are the same in both themes. A half-width Panel module stacks a compact version.
 */
import React, {useState, type ReactNode} from 'react';
import {StyleSheet, View} from 'react-native';
import Svg, {Defs, LinearGradient, Rect, Stop} from 'react-native-svg';
import {radii} from '../../feed/feedTokens';
import {CardThemeContext} from '../../feed/cardTheme';
import {FeedIcon} from '../../feed/feedVisual';
import type {WeatherData} from '../../model/presets';
import {ActionRow, Label, PresetShell, useHalf} from './parts';

/** The weather line glyph for a condition. */
const glyph = (icon: WeatherData['icon']) => icon === 'sun' ? 'weather-sun' : icon;

/** Clear skies are a brighter blue than overcast or wet ones. */
const SKIES: Record<WeatherData['icon'], [string, string]> = {
  sun: ['#2F80ED', '#8CC4FA'], 'partly-cloudy': ['#3A86E6', '#9CC7F2'], cloud: ['#5F7F9F', '#A9BCD0'],
  rain: ['#46607E', '#8EA3BA'], storm: ['#33425A', '#6F7F96'], snow: ['#7C9DC2', '#C9D8E8'], fog: ['#7D8C9C', '#BAC4CE'],
};

/** The gradient is drawn at the card's measured size; until then (or if SVG lags a relayout) the top colour fills it. */
function Sky({icon, size}: {icon: WeatherData['icon']; size: {width: number; height: number}}) {
  const [top, bottom] = SKIES[icon];
  if (!size.width || !size.height) return null;
  return <Svg pointerEvents="none" width={size.width} height={size.height} style={styles.sky}>
    <Defs><LinearGradient id="weatherSky" x1="0" y1="0" x2="0" y2="1"><Stop offset="0" stopColor={top}/><Stop offset="1" stopColor={bottom}/></LinearGradient></Defs>
    <Rect x={0} y={0} width={size.width} height={size.height} fill="url(#weatherSky)"/>
  </Svg>;
}

export function WeatherPreset({text, data, children}: {text?: string; data: WeatherData; children?: ReactNode}) {
  const half = useHalf(), [size, setSize] = useState({width: 0, height: 0});
  const range = [data.high && `H ${data.high}`, data.low && `L ${data.low}`].filter(Boolean).join(' · ');
  const forecast = (data.forecast ?? []).slice(0, half ? 3 : undefined);
  return <PresetShell text={text}><CardThemeContext.Provider value="light">
    <View style={[styles.card, half && styles.cardHalf, {backgroundColor: SKIES[data.icon][0]}]}
      onLayout={event => { const {width, height} = event.nativeEvent.layout; setSize(old => old.width === width && old.height === height ? old : {width, height}); }}>
      <Sky icon={data.icon} size={size}/>
      <View style={styles.header}>
        <View style={styles.place}><FeedIcon name="locate" tone="inverse"/><Label text={data.city} tone="inverse" lines={1} style={styles.shrink}/></View>
        {data.updatedAt && !half ? <Label text={data.updatedAt} variant="body-sm" tone="inverseMuted" lines={1}/> : null}
      </View>
      {half ? <View style={styles.nowHalf}>
        <View style={styles.tempRow}>
          <Label text={data.temp} variant="heading-2xl" tone="inverse" lines={1} style={[styles.tempHalf, styles.shrink]}/>
          <FeedIcon name={glyph(data.icon)} tone="inverse" pixels={36}/>
        </View>
        <Label text={data.condition} variant="body-md-medium" tone="inverse" lines={1}/>
        {range ? <Label text={range} variant="body-sm" tone="inverseSoft" lines={1}/> : null}
      </View> : <View style={styles.hero}>
        <View style={styles.now}>
          <Label text={data.temp} variant="heading-2xl" tone="inverse" lines={1} style={styles.temp}/>
          <Label text={data.condition} variant="body-lg-medium" tone="inverse" lines={1}/>
          {range ? <Label text={range} tone="inverseSoft" lines={1}/> : null}
        </View>
        <FeedIcon name={glyph(data.icon)} tone="inverse" pixels={72}/>
      </View>}
      {forecast.length ? <View style={styles.forecast}>
        {forecast.map((day, i) => <View key={`${day.day}-${i}`} style={[styles.day, i > 0 && styles.dayRule]}>
          <Label text={day.day} variant="body-sm" tone="inverseSoft" lines={1}/>
          <FeedIcon name={glyph(day.icon)} tone="inverse" pixels={half ? 20 : 24}/>
          {half ? <>
            <Label text={day.high} variant="body-sm-medium" tone="inverse" lines={1}/>
            <Label text={day.low} variant="body-sm" tone="inverseSoft" lines={1}/>
          </> : <Label text={`${day.high} / ${day.low}`} variant="body-sm-medium" tone="inverse" lines={1}/>}
        </View>)}
      </View> : null}
      {data.updatedAt && half ? <Label text={data.updatedAt} variant="body-sm" tone="inverseMuted" lines={1}/> : null}
      <ActionRow>{children}</ActionRow>
    </View>
  </CardThemeContext.Provider></PresetShell>;
}

const styles = StyleSheet.create({
  card: {borderRadius: radii['3xl'], padding: 16, gap: 16, overflow: 'hidden'},
  cardHalf: {padding: 12, gap: 10},
  sky: {position: 'absolute', left: 0, top: 0},
  header: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', gap: 8},
  place: {flexDirection: 'row', alignItems: 'center', gap: 4, flexShrink: 1, minWidth: 0},
  shrink: {flexShrink: 1, minWidth: 0},
  hero: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', gap: 12},
  now: {flex: 1, minWidth: 0, gap: 4},
  temp: {fontSize: 64, lineHeight: 68, letterSpacing: -1.28},
  nowHalf: {gap: 2},
  tempRow: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', gap: 4},
  tempHalf: {fontSize: 40, lineHeight: 44, letterSpacing: -0.8},
  forecast: {flexDirection: 'row', borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: 'rgba(255,255,255,0.32)', paddingTop: 12},
  day: {flex: 1, minWidth: 0, alignItems: 'center', gap: 6},
  dayRule: {borderLeftWidth: StyleSheet.hairlineWidth, borderLeftColor: 'rgba(255,255,255,0.24)'},
});
