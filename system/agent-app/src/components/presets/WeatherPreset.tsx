/**
 * Weather for one place (TAKU-555 01; no Figma frame, built on the Figma feed tokens): a sky
 * gradient scene with the temperature as the hero and the forecast days below. The scene and its
 * white labels are the same in both themes.
 */
import React, {type ReactNode} from 'react';
import {StyleSheet, View} from 'react-native';
import Svg, {Defs, LinearGradient, Rect, Stop} from 'react-native-svg';
import {radii} from '../../feed/feedTokens';
import {CardThemeContext} from '../../feed/cardTheme';
import {FeedIcon} from '../../feed/feedVisual';
import type {WeatherData} from '../../model/presets';
import {ActionRow, Label, PresetShell} from './parts';

/** The weather line glyph for a condition. */
const glyph = (icon: WeatherData['icon']) => icon === 'sun' ? 'weather-sun' : icon;

/** Clear skies are a brighter blue than overcast or wet ones. */
const SKIES: Record<WeatherData['icon'], [string, string]> = {
  sun: ['#2F80ED', '#8CC4FA'], 'partly-cloudy': ['#3A86E6', '#9CC7F2'], cloud: ['#5F7F9F', '#A9BCD0'],
  rain: ['#46607E', '#8EA3BA'], storm: ['#33425A', '#6F7F96'], snow: ['#7C9DC2', '#C9D8E8'], fog: ['#7D8C9C', '#BAC4CE'],
};

export function WeatherPreset({text, data, children}: {text?: string; data: WeatherData; children?: ReactNode}) {
  const [top, bottom] = SKIES[data.icon];
  const range = [data.high && `H ${data.high}`, data.low && `L ${data.low}`].filter(Boolean).join(' · ');
  return <PresetShell text={text}><CardThemeContext.Provider value="light">
    <View style={styles.card}>
      <Svg width="100%" height="100%" style={StyleSheet.absoluteFill}>
        <Defs><LinearGradient id="weatherSky" x1="0" y1="0" x2="0" y2="1"><Stop offset="0" stopColor={top}/><Stop offset="1" stopColor={bottom}/></LinearGradient></Defs>
        <Rect width="100%" height="100%" rx={radii['3xl']} fill="url(#weatherSky)"/>
      </Svg>
      <View style={styles.header}>
        <View style={styles.place}><FeedIcon name="locate" tone="inverse"/><Label text={data.city} tone="inverse" lines={1}/></View>
        {data.updatedAt ? <Label text={data.updatedAt} variant="body-sm" tone="inverseMuted" lines={1}/> : null}
      </View>
      <View style={styles.hero}>
        <View style={styles.now}>
          <Label text={data.temp} variant="heading-2xl" tone="inverse" lines={1} style={styles.temp}/>
          <Label text={data.condition} variant="body-lg-medium" tone="inverse" lines={1}/>
          {range ? <Label text={range} tone="inverseSoft" lines={1}/> : null}
        </View>
        <FeedIcon name={glyph(data.icon)} tone="inverse" pixels={72}/>
      </View>
      {data.forecast?.length ? <View style={styles.forecast}>
        {data.forecast.map((day, i) => <View key={`${day.day}-${i}`} style={[styles.day, i > 0 && styles.dayRule]}>
          <Label text={day.day} variant="body-sm" tone="inverseSoft" lines={1}/>
          <FeedIcon name={glyph(day.icon)} tone="inverse" pixels={24}/>
          <Label text={`${day.high} / ${day.low}`} variant="body-sm-medium" tone="inverse" lines={1}/>
        </View>)}
      </View> : null}
      <ActionRow>{children}</ActionRow>
    </View>
  </CardThemeContext.Provider></PresetShell>;
}

const styles = StyleSheet.create({
  card: {borderRadius: radii['3xl'], padding: 16, gap: 16, overflow: 'hidden'},
  header: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', gap: 8},
  place: {flexDirection: 'row', alignItems: 'center', gap: 4, flexShrink: 1},
  hero: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', gap: 12},
  now: {flex: 1, minWidth: 0, gap: 4},
  temp: {fontSize: 64, lineHeight: 68, letterSpacing: -1.28},
  forecast: {flexDirection: 'row', borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: 'rgba(255,255,255,0.32)', paddingTop: 12},
  day: {flex: 1, minWidth: 0, alignItems: 'center', gap: 6},
  dayRule: {borderLeftWidth: StyleSheet.hairlineWidth, borderLeftColor: 'rgba(255,255,255,0.24)'},
});
