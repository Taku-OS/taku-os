/**
 * Flight (Figma Conversation 300:889). A scene card: the sky photo and its dark labels are the
 * same in both themes, so the card draws in the light theme wherever it is shown.
 */
import React, {type ReactNode} from 'react';
import {StyleSheet, View} from 'react-native';
import Svg, {Defs, LinearGradient, Rect, Stop} from 'react-native-svg';
import {radii, surface} from '../../feed/feedTokens';
import {CardThemeContext} from '../../feed/cardTheme';
import {FeedImage} from '../../feed/feedVisual';
import type {FlightData} from '../../model/presets';
import {Label, PresetImage, PresetShell} from './parts';

function End({end}: {end: FlightData['from']}) {
  return <View style={styles.end}>
    <Label text={end.code} variant="body-lg" tone="tertiary" align="center"/>
    <Label text={end.time} variant="heading-2xl" tone="secondary" lines={1} style={styles.time}/>
    {end.date || end.city ? <Label text={[end.date, end.city].filter(Boolean).join(' · ')} variant="body-sm" tone="muted" align="center" lines={1}/> : null}
  </View>;
}

export function FlightPreset({text, data, children}: {text?: string; data: FlightData; children?: ReactNode}) {
  const footer = !!data.price || !!data.cabin || React.Children.count(children) > 0;
  return <PresetShell text={text}><CardThemeContext.Provider value="light">
    <View style={styles.card}>
      <View style={StyleSheet.absoluteFill}>
        <FeedImage src="asset:feed/presets/flight-sky.jpg" width="100%" height="100%" radius={radii['3xl']}/>
        <Svg width="100%" height="100%" style={StyleSheet.absoluteFill}>
          <Defs><LinearGradient id="flightSheen" x1="0" y1="0" x2="0" y2="1"><Stop offset="0" stopColor="#fff" stopOpacity={0.16}/><Stop offset="1" stopColor="#fff" stopOpacity={0}/></LinearGradient></Defs>
          <Rect width="100%" height="100%" fill="url(#flightSheen)"/>
        </Svg>
      </View>
      <View style={styles.header}>
        <View style={styles.row4}>
          {data.airlineIcon ? <PresetImage src={data.airlineIcon} width={16} height={16} radius={8} label={data.airline}/> : null}
          <Label text={data.airline} tone="secondary" lines={1}/>
        </View>
        {data.status ? <View style={[styles.row4, styles.shrink]}>
          <FeedImage src="asset:feed/presets/check.svg" width={16} height={16}/>
          <Label text={data.status} tone="secondary" lines={1}/>
        </View> : null}
      </View>
      <View style={styles.frame}>
        <View style={styles.route}>
          <End end={data.from}/>
          <View style={styles.trajectory}>
            {data.flightNo ? <Label text={data.flightNo} tone="tertiary" lines={1} style={styles.number}/> : null}
            <View style={styles.arcBox}>
              <View style={styles.arc}><FeedImage src="asset:feed/presets/flight-arc.svg" width={106.167} height={13.5}/></View>
              <View style={styles.departure}><FeedImage src="asset:feed/presets/flight-departure.svg" width={4} height={4}/></View>
              <View style={styles.arrival}><FeedImage src="asset:feed/presets/flight-arrival.svg" width={4} height={4}/></View>
            </View>
            {data.duration ? <Label text={data.duration} variant="body-sm" tone="muted" lines={1} style={styles.duration}/> : null}
          </View>
          <End end={data.to}/>
        </View>
        {footer ? <View style={styles.footer}>
          <View style={styles.price}>
            {data.price ? <Label text={data.price} variant="heading-xl" lines={1}/> : null}
            {data.cabin ? <Label text={data.cabin} tone="tertiary" lines={1}/> : null}
          </View>
          <View style={styles.buttons}>{children}</View>
        </View> : null}
      </View>
    </View>
  </CardThemeContext.Provider></PresetShell>;
}

const styles = StyleSheet.create({
  card: {borderRadius: radii['3xl'], padding: 4, gap: 4, overflow: 'hidden'},
  header: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', gap: 8, padding: 8},
  row4: {flexDirection: 'row', alignItems: 'center', gap: 4},
  shrink: {flexShrink: 1},
  frame: {backgroundColor: surface[200], borderWidth: 1, borderColor: '#FFFFFF', borderRadius: 20, padding: 4, gap: 4, overflow: 'hidden'},
  route: {flexDirection: 'row', alignItems: 'stretch', padding: 8},
  end: {flex: 1, minWidth: 0, alignItems: 'center', gap: 4},
  // Space Grotesk/Emphasis/32: line height 1.2, no tracking.
  time: {lineHeight: 38.4, letterSpacing: 0},
  trajectory: {flex: 1, minWidth: 0, minHeight: 86},
  number: {position: 'absolute', top: 2, left: 0, right: 0, textAlign: 'center'},
  duration: {position: 'absolute', top: 66, left: 0, right: 0, textAlign: 'center'},
  arcBox: {position: 'absolute', top: 37, alignSelf: 'center', width: 110, height: 16},
  arc: {position: 'absolute', left: 2, top: 1},
  departure: {position: 'absolute', left: 0.75, top: 11.75},
  arrival: {position: 'absolute', left: 105.4, top: 11.75},
  footer: {flexDirection: 'row', alignItems: 'center', gap: 12, padding: 12, borderRadius: 16, backgroundColor: surface[800]},
  price: {flex: 1, minWidth: 0},
  buttons: {flexDirection: 'row', gap: 8, flexShrink: 0, maxWidth: '60%'},
});
