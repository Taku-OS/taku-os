/**
 * Smart-home devices (Figma Panel "My Home", 1:5821): an optional live camera image with status
 * chips, then two-column device tiles, each with its icon, on/off switch or vertical level, name
 * and state. Tiles show state; changes go through the card's actions and TaskBroker confirmation.
 */
import React, {type ReactNode} from 'react';
import {StyleSheet, View} from 'react-native';
import Svg, {Path} from 'react-native-svg';
import {radii, surface} from '../../feed/feedTokens';
import {CardThemeContext, usePalette} from '../../feed/cardTheme';
import {FeedIcon, FeedImage} from '../../feed/feedVisual';
import type {SmartHomeData} from '../../model/presets';
import {ActionRow, Label, PresetShell, mediaSource} from './parts';

type Device = SmartHomeData['devices'][number];

function Switch({on}: {on: boolean}) {
  const colors = usePalette();
  return <View accessible accessibilityRole="switch" accessibilityState={{checked: on, disabled: true}} style={styles.switch}>
    <Svg width={40} height={24} viewBox="0 0 40 24">
      <Path d="M0 12C0 5.37 5.37 0 12 0H28C34.63 0 40 5.37 40 12C40 18.63 34.63 24 28 24H12C5.37 24 0 18.63 0 12Z" fill={on ? colors.ink : colors.strong}/>
      <Path d={`M${on ? 20 : 4} 12a8 8 0 1 0 16 0a8 8 0 1 0 -16 0`} fill={on ? colors.onInk : '#FFFFFF'}/>
    </Svg>
  </View>;
}

/** The Figma level track: a dark fill from the bottom with a light handle, read-only here. */
function Level({level, name}: {level: NonNullable<Device['level']>; name: string}) {
  const colors = usePalette(), span = level.max - level.min;
  const share = span > 0 ? Math.min(1, Math.max(0, (level.value - level.min) / span)) : 0;
  return <View accessible accessibilityRole="adjustable" accessibilityLabel={name} accessibilityValue={{min: level.min, max: level.max, now: level.value}}
    style={[styles.level, {backgroundColor: colors.control}]}>
    <View style={[styles.levelFill, {height: `${Math.max(12, share * 100)}%`, backgroundColor: colors.ink}]}><View style={[styles.levelHandle, {backgroundColor: colors.onInk}]}/></View>
  </View>;
}

function Tile({device}: {device: Device}) {
  const colors = usePalette();
  return <View style={[styles.tile, {backgroundColor: colors.card}]}>
    <View style={styles.tileMain}>
      <View style={styles.tileTop}>
        <View style={[styles.icon, {backgroundColor: colors.inset}]}>
          <FeedIcon name={device.icon === 'other' ? 'lightbulb' : device.icon} tone="secondary" pixels={20}/>
        </View>
        {device.on !== undefined && !device.level ? <Switch on={device.on}/> : null}
      </View>
      <View style={styles.tileText}>
        <Label text={device.name} tone="secondary" lines={1}/>
        <Label text={device.state} variant="heading-xl" tone="secondary" lines={1}/>
      </View>
    </View>
    {device.level ? <Level level={device.level} name={device.name}/> : null}
  </View>;
}

export function SmartHomePreset({text, data, children}: {text?: string; data: SmartHomeData; children?: ReactNode}) {
  const rows: Device[][] = [];
  for (let i = 0; i < data.devices.length; i += 2) rows.push(data.devices.slice(i, i + 2));
  const camera = mediaSource(data.camera?.image);
  return <PresetShell text={text}><View style={styles.stack}>
    <View style={styles.title}>
      <Label text={data.home} variant="heading-xl" lines={1} style={styles.flex}/>
      {data.status && !camera ? <Label text={data.status} tone="secondary" lines={1}/> : null}
    </View>
    {camera ? <View style={styles.camera}>
      <FeedImage src={camera} width="100%" height="100%" radius={radii['3xl']}/>
      <CardThemeContext.Provider value="light"><View style={styles.chips}>
        {data.camera?.live ? <View style={styles.chip}><View style={styles.liveDot}/><Label text="Live" tone="secondary"/></View> : <View/>}
        {data.status ? <View style={styles.chip}><Label text={data.status} tone="secondary" lines={1}/></View> : null}
      </View></CardThemeContext.Provider>
    </View> : null}
    {rows.map((row, i) => <View key={i} style={styles.row}>
      {row.map(device => <Tile key={device.id} device={device}/>)}
      {row.length === 1 ? <View style={styles.flex}/> : null}
    </View>)}
    <ActionRow>{children}</ActionRow>
  </View></PresetShell>;
}

const styles = StyleSheet.create({
  stack: {gap: 12},
  title: {flexDirection: 'row', alignItems: 'center', gap: 8, paddingHorizontal: 4},
  flex: {flex: 1, minWidth: 0},
  camera: {width: '100%', aspectRatio: 380 / 213.75, borderRadius: radii['3xl'], overflow: 'hidden'},
  chips: {position: 'absolute', top: 0, left: 0, right: 0, flexDirection: 'row', justifyContent: 'space-between', padding: 8, gap: 8},
  chip: {flexDirection: 'row', alignItems: 'center', gap: 4, paddingHorizontal: 12, paddingVertical: 6, borderRadius: 16, backgroundColor: surface[800], flexShrink: 1},
  liveDot: {width: 6, height: 6, borderRadius: 3, backgroundColor: '#34C759'},
  row: {flexDirection: 'row', gap: 12},
  tile: {flex: 1, minWidth: 0, height: 149, borderRadius: radii['3xl'], padding: 12, gap: 12, flexDirection: 'row', overflow: 'hidden'},
  tileMain: {flex: 1, minWidth: 0, justifyContent: 'space-between', gap: 4},
  tileTop: {flexDirection: 'row', alignItems: 'flex-start', justifyContent: 'space-between'},
  icon: {width: 48, height: 48, borderRadius: 24, alignItems: 'center', justifyContent: 'center'},
  switch: {width: 40, height: 40, alignItems: 'center', justifyContent: 'center'},
  tileText: {gap: 4},
  level: {width: 40, alignSelf: 'stretch', borderRadius: 20, overflow: 'hidden', justifyContent: 'flex-end'},
  levelFill: {width: 40, borderBottomLeftRadius: 20, borderBottomRightRadius: 20, borderTopLeftRadius: 4, borderTopRightRadius: 4, alignItems: 'center'},
  levelHandle: {width: 12, height: 4, borderRadius: 2, marginTop: 4},
});
