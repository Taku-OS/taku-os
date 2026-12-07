/**
 * A native chart over a collection's typed values (docs/gui-card-refactor-proposal.md §4, "图表"):
 * bars for comparisons, a line for a trend, a ring for shares of a whole. Labels and values come
 * from the bound items; unknown values are left out, never drawn as zero.
 */
import React, {useContext, useState} from 'react';
import {StyleSheet, View} from 'react-native';
import Svg, {Circle, Path, Polyline} from 'react-native-svg';
import {accent, radii} from '../feed/feedTokens';
import {usePalette} from '../feed/cardTheme';
import {FeedText} from '../feed/feedVisual';
import type {UiItem, UiValue} from '../model/genui';
import {formatUiValue} from './genuiFormat';
import {CardLanguage} from './genuiWidgets';

/** The plotted number of a typed value: money in major units, durations in milliseconds. */
export function chartNumber(value: UiValue | undefined): number | null {
  if (!value || value.value === null) return null;
  if (value.type === 'number' || value.type === 'duration') return typeof value.value === 'number' && Number.isFinite(value.value) ? value.value : null;
  if (value.type === 'money' && typeof value.value === 'string') return Number(value.value) / 10 ** (value.scale ?? 0);
  return null;
}

const SERIES = ['#3B82F6', accent.green, accent.brand, '#A855F7', '#14B8A6', '#F59E0B'];

export function Chart({title, items, kind = 'bar'}: {title?: string; items: UiItem[]; kind?: 'bar' | 'line' | 'ring'}) {
  const colors = usePalette(), language = useContext(CardLanguage), [width, setWidth] = useState(0);
  const points = items.map(item => ({item, value: chartNumber(item.value)})).filter((point): point is {item: UiItem; value: number} => point.value !== null);
  const max = Math.max(0, ...points.map(point => point.value)), total = points.reduce((sum, point) => sum + Math.max(0, point.value), 0);
  return <View accessible accessibilityLabel={[title, ...points.map(point => `${point.item.label} ${formatUiValue(point.item.value, language)}`)].filter(Boolean).join(', ')}
    style={styles.chart} onLayout={event => setWidth(event.nativeEvent.layout.width)}>
    {title ? <FeedText text={title} variant="body-md-medium"/> : null}
    {kind === 'bar' ? points.map(point => <View key={point.item.id} style={styles.bar}>
      <FeedText text={point.item.label} variant="body-sm" tone="secondary" lines={1} flex={2}/>
      <View style={[styles.track, {backgroundColor: colors.control}]}>
        <View style={[styles.fill, {width: `${max > 0 ? Math.max(2, (Math.max(0, point.value) / max) * 100) : 0}%`}]}/>
      </View>
      <FeedText text={formatUiValue(point.item.value, language)} variant="body-sm-medium" lines={1}/>
    </View>) : null}
    {kind === 'line' && width > 0 && points.length > 1 ? (() => {
      const min = Math.min(...points.map(point => point.value)), span = max - min || 1, height = 96;
      const xy = points.map((point, i) => `${((i / (points.length - 1)) * (width - 8) + 4).toFixed(1)},${(height - 4 - ((point.value - min) / span) * (height - 8)).toFixed(1)}`);
      return <View style={styles.line}>
        <Svg width={width} height={height}><Polyline points={xy.join(' ')} fill="none" stroke={SERIES[0]} strokeWidth={2} strokeLinejoin="round" strokeLinecap="round"/></Svg>
        <View style={styles.axis}>
          <FeedText text={points[0].item.label} variant="body-sm" tone="tertiary" lines={1}/>
          <FeedText text={points[points.length - 1].item.label} variant="body-sm" tone="tertiary" lines={1}/>
        </View>
      </View>;
    })() : null}
    {kind === 'ring' && total > 0 ? <View style={styles.ring}>
      <Svg width={96} height={96} viewBox="0 0 96 96">
        <Circle cx={48} cy={48} r={38} stroke={colors.control} strokeWidth={14} fill="none"/>
        {points.reduce<{start: number; arcs: React.ReactElement[]}>((acc, point, i) => {
          const share = Math.max(0, point.value) / total, end = acc.start + share * 2 * Math.PI;
          const at = (a: number) => `${(48 + 38 * Math.sin(a)).toFixed(2)} ${(48 - 38 * Math.cos(a)).toFixed(2)}`;
          if (share > 0) acc.arcs.push(share >= 0.999
            ? <Circle key={point.item.id} cx={48} cy={48} r={38} stroke={SERIES[i % SERIES.length]} strokeWidth={14} fill="none"/>
            : <Path key={point.item.id} d={`M ${at(acc.start)} A 38 38 0 ${share > 0.5 ? 1 : 0} 1 ${at(end)}`} stroke={SERIES[i % SERIES.length]} strokeWidth={14} fill="none"/>);
          return {start: end, arcs: acc.arcs};
        }, {start: 0, arcs: []}).arcs}
      </Svg>
      <View style={styles.legend}>{points.map((point, i) => <View key={point.item.id} style={styles.legendRow}>
        <View style={[styles.swatch, {backgroundColor: SERIES[i % SERIES.length]}]}/>
        <FeedText text={point.item.label} variant="body-sm" tone="secondary" lines={1} flex={1}/>
        <FeedText text={formatUiValue(point.item.value, language)} variant="body-sm-medium" lines={1}/>
      </View>)}</View>
    </View> : null}
  </View>;
}

const styles = StyleSheet.create({
  chart: {gap: 8},
  bar: {flexDirection: 'row', alignItems: 'center', gap: 8},
  track: {flex: 3, height: 8, borderRadius: radii.full, overflow: 'hidden'},
  fill: {height: 8, borderRadius: radii.full, backgroundColor: SERIES[0]},
  line: {gap: 4},
  axis: {flexDirection: 'row', justifyContent: 'space-between'},
  ring: {flexDirection: 'row', alignItems: 'center', gap: 16},
  legend: {flex: 1, gap: 6},
  legendRow: {flexDirection: 'row', alignItems: 'center', gap: 6},
  swatch: {width: 8, height: 8, borderRadius: 2},
});
