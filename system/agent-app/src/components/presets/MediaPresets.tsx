/**
 * Presets built around a picture or a player (TAKU-555 05, 13, 14, 17 and the Feed's Slack, Tesla
 * and Instagram cards, Figma 1:1901): photo style, composition guide, translated video, music,
 * messages, a battery gauge and a stack of posts.
 */
import React, {type ReactNode} from 'react';
import {Pressable, ScrollView, StyleSheet, View} from 'react-native';
import Svg, {Path} from 'react-native-svg';
import {useBoundProp} from '@json-render/react-native';
import {accent, radii, surface} from '../../feed/feedTokens';
import {CardThemeContext, usePalette} from '../../feed/cardTheme';
import {FeedHeader, FeedProgress} from '../../feed/feedVisual';
import {defaultChoice, type CameraGuideData, type MediaDigestData, type MessageDigestData, type MusicData, type PhotoStyleData, type PresetName, type VehicleStatusData, type VideoTranslationData} from '../../model/presets';
import {ActionRow, Chip, Dots, Label, PresetFrame, PresetImage, PresetShell, mediaSource, useHalf} from './parts';

type Props<D> = {text?: string; data: D; children?: ReactNode};
type Choosable<D> = Props<D> & {selection?: string[] | null; binding?: string};

function useChoice(name: PresetName, data: unknown, selection: string[] | null | undefined, binding: string | undefined) {
  const [bound, setBound] = useBoundProp<string[] | null | undefined>(selection, binding);
  return {selected: bound?.[0] ?? defaultChoice(name, data), choose: binding ? (id: string) => setBound([id]) : undefined};
}

/** A label pill over a photo: the same light glass in both themes. */
function Over({text, dot}: {text: string; dot?: string}) {
  return <CardThemeContext.Provider value="light"><View style={styles.over}>
    {dot ? <View style={[styles.dot, {backgroundColor: dot}]}/> : null}<Label text={text} variant="body-sm" tone="secondary" lines={1}/>
  </View></CardThemeContext.Provider>;
}

function Segments({options, selected, onSelect}: {options: {id: string; label: string}[]; selected: string | null; onSelect?: (id: string) => void}) {
  const colors = usePalette();
  return <View accessibilityRole="radiogroup" style={[styles.segments, {backgroundColor: colors.control}]}>
    {options.map(option => {
      const on = option.id === selected;
      return <Pressable key={option.id} disabled={!onSelect} accessibilityRole="radio" accessibilityState={{selected: on}} accessibilityLabel={option.label}
        onPress={() => onSelect?.(option.id)} style={[styles.segment, on && {backgroundColor: colors.ink}]}>
        <Label text={option.label} variant="body-sm-medium" tone={on ? 'inverse' : 'secondary'} lines={1} style={on ? {color: colors.onInk} : null}/>
      </Pressable>;
    })}
  </View>;
}

export function PhotoStylePreset({text, data, selection, binding, children}: Choosable<PhotoStyleData>) {
  const colors = usePalette(), {selected, choose} = useChoice('photo_style', data, selection, binding);
  return <PresetShell text={text}><PresetFrame>
    <View style={styles.pair}>
      <View style={styles.flex}><PresetImage src={data.source} aspectRatio={3 / 4} label="Original"/></View>
      {data.preview ? <View style={styles.flex}><PresetImage src={data.preview} aspectRatio={3 / 4} label="Preview"/></View> : null}
    </View>
    <View style={styles.wrap}>
      {data.styles.map(style => {
        const on = style.id === selected;
        return <Pressable key={style.id} disabled={!choose} accessibilityRole="radio" accessibilityState={{selected: on}} accessibilityLabel={style.name}
          onPress={() => choose?.(style.id)} style={[styles.style, {backgroundColor: on ? colors.ink : colors.subtle}]}>
          {style.image ? <PresetImage src={style.image} width={24} height={24} radius={radii.base}/> : null}
          <Label text={style.name} variant="body-sm-medium" lines={1} style={on ? {color: colors.onInk} : null}/>
        </Pressable>;
      })}
      {data.strength ? <Chip text={data.strength}/> : null}
    </View>
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

/** The rule-of-thirds grid over the frame (TAKU-555 14). */
function Thirds() {
  return <View pointerEvents="none" style={StyleSheet.absoluteFill}>
    {[1, 2].map(i => <View key={`v${i}`} style={[styles.gridV, {left: `${(100 * i) / 3}%`}]}/>)}
    {[1, 2].map(i => <View key={`h${i}`} style={[styles.gridH, {top: `${(100 * i) / 3}%`}]}/>)}
  </View>;
}

export function CameraGuidePreset({text, data, selection, binding, children}: Choosable<CameraGuideData>) {
  const {selected, choose} = useChoice('camera_guide', data, selection, binding);
  const image = mediaSource(data.image);
  return <PresetShell text={text}><PresetFrame style={styles.dark}>
    <CardThemeContext.Provider value="dark">
      <View style={styles.viewfinder}>
        {image ? <PresetImage src={data.image} width="100%" height="100%" radius={radii.xl}/> : null}
        <Thirds/>
        <View style={styles.overTop}><Over text={data.hint}/>{data.status ? <Over text={data.status} dot={accent.brand}/> : null}</View>
      </View>
      {data.framings?.length ? <Segments options={data.framings} selected={selected} onSelect={choose}/> : null}
      <ActionRow>{children}</ActionRow>
    </CardThemeContext.Provider>
  </PresetFrame></PresetShell>;
}

export function VideoTranslationPreset({text, data, children}: Props<VideoTranslationData>) {
  const colors = usePalette();
  return <PresetShell text={text}><PresetFrame>
    <View style={styles.player}>
      {data.poster ? <PresetImage src={data.poster} width="100%" height="100%" radius={radii.xl}/> : <View style={[StyleSheet.absoluteFill, styles.posterless]}/>}
      <View style={styles.overTop}><Over text={data.duration ? `${data.title} · ${data.duration}` : data.title}/>{data.status ? <Over text={data.position ? `${data.position} · ${data.status}` : data.status}/> : null}</View>
      {data.current ? <View style={styles.caption}>
        <Label text={data.current.source} variant="body-md-medium" tone="inverse" align="center" lines={2}/>
        <Label text={data.current.translated} variant="body-md" tone="inverseSoft" align="center" lines={2}/>
      </View> : null}
    </View>
    <View style={styles.rows}>
      {data.subtitles.map((line, i) => <View key={`${line.time}-${i}`} style={[styles.subtitle, line.active && {backgroundColor: colors.inset, borderLeftColor: '#3B82F6'}]}>
        <Label text={line.time} variant="body-sm" tone="tertiary" style={styles.time}/>
        <View style={styles.flex}>
          <Label text={line.source} variant="body-md" lines={3}/>
          <Label text={line.translated} variant="body-sm" tone="secondary" lines={3}/>
        </View>
      </View>)}
    </View>
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

export function MusicPreset({text, data, children}: Props<MusicData>) {
  const colors = usePalette(), half = useHalf();
  // The play state is shown, not a control: playback changes go through the card's actions.
  const state = <View accessible accessibilityLabel={data.state} style={[styles.play, {backgroundColor: colors.ink}]}>
    <Svg width={14} height={14} viewBox="0 0 14 14">
      <Path d={data.state === 'playing' ? 'M3.5 2h2.5v10H3.5zM8 2h2.5v10H8z' : 'M4 2l8 5-8 5z'} fill={colors.onInk}/>
    </Svg>
  </View>;
  return <PresetShell text={text}><PresetFrame>
    {data.app ? <FeedHeader title={data.app}/> : null}
    {half ? <View style={styles.rows}>
      <View style={styles.between}>
        <PresetImage src={data.artwork} label={data.title} width={56} height={56} radius={radii.lg} fallback={data.title}/>
        {state}
      </View>
      <View>
        <Label text={data.title} variant="body-md-medium" lines={2}/>
        <Label text={data.artist} variant="body-sm" tone="secondary" lines={1}/>
      </View>
    </View> : <View style={styles.track}>
      <PresetImage src={data.artwork} label={data.title} width={88} height={88} radius={radii.xl} fallback={data.title}/>
      <View style={styles.flex}>
        <Label text={data.title} variant="body-lg-medium" lines={1}/>
        <Label text={data.artist} tone="secondary" lines={1}/>
        <View style={styles.inline}>{state}</View>
      </View>
    </View>}
    {data.progress !== undefined ? <View style={styles.rows}>
      <FeedProgress value={data.progress} tone="foreground"/>
      <View style={styles.between}>
        <Label text={data.elapsed ?? ''} variant="body-sm" tone="tertiary"/><Label text={data.remaining ?? ''} variant="body-sm" tone="tertiary"/>
      </View>
    </View> : null}
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

/** The Feed's Slack card (1:1901): one message per page in an inset, with "Message n/N". */
export function MessageDigestPreset({text, data, selection, binding, children}: Choosable<MessageDigestData>) {
  const colors = usePalette(), {selected, choose} = useChoice('message_digest', data, selection, binding);
  const index = Math.max(0, data.items.findIndex(item => item.id === selected));
  const [width, setWidth] = React.useState(0);
  return <PresetShell text={text}><PresetFrame>
    <FeedHeader icon={mediaSource(data.icon)} title={data.app} trailing={data.items.length > 1 ? `${index + 1}/${data.items.length}` : undefined}/>
    <View onLayout={event => setWidth(event.nativeEvent.layout.width)}>
      {width ? <ScrollView horizontal pagingEnabled showsHorizontalScrollIndicator={false} contentOffset={{x: index * width, y: 0}}
        onMomentumScrollEnd={event => { const next = data.items[Math.round(event.nativeEvent.contentOffset.x / width)]; if (next) choose?.(next.id); }}>
        {data.items.map(item => <View key={item.id} style={{width}}>
          <View style={[styles.quote, {backgroundColor: colors.inset}]}>
            {item.tag ? <View style={styles.tag}><Label text={item.tag} variant="body-sm" tone="secondary"/></View> : null}
            <View style={styles.quoteBody}>
              <PresetImage src={item.avatar} label={item.author} width={32} height={32} radius={radii.md} fallback={item.author}/>
              <View style={styles.flex}>
                <View style={styles.between}>
                  <Label text={[item.author, item.time].filter(Boolean).join('  ')} variant="body-md-medium" lines={1} style={styles.flex}/>
                  {item.channel ? <Label text={item.channel} variant="body-sm" tone="tertiary" lines={1}/> : null}
                </View>
                <Label text={item.text} tone="secondary" lines={6}/>
              </View>
            </View>
          </View>
        </View>)}
      </ScrollView> : null}
    </View>
    <ActionRow>{children}</ActionRow>
    <Dots count={data.items.length} index={index}/>
  </PresetFrame></PresetShell>;
}

/** The Feed's Tesla card (1:1901): the charge as a 180° gauge with its value and range under it. */
export function VehicleStatusPreset({text, data, children}: Props<VehicleStatusData>) {
  const colors = usePalette(), r = 70, cx = 76, cy = 76, v = Math.max(0, Math.min(1, data.level)), angle = Math.PI * (1 - v);
  const end = {x: cx + r * Math.cos(angle), y: cy - r * Math.sin(angle)};
  return <PresetShell text={text}><PresetFrame>
    <FeedHeader icon={mediaSource(data.icon)} title={data.name} trailing={data.status}/>
    {data.image ? <PresetImage src={data.image} aspectRatio={2} fit="contain"/> : null}
    <View style={styles.gauge}>
      <Svg width={152} height={82}>
        <Path d={`M ${cx - r} ${cy} A ${r} ${r} 0 0 1 ${cx + r} ${cy}`} stroke={colors.control} strokeWidth={12} strokeLinecap="round" fill="none"/>
        {v > 0 ? <Path d={`M ${cx - r} ${cy} A ${r} ${r} 0 0 1 ${end.x.toFixed(2)} ${end.y.toFixed(2)}`} stroke={v < 0.2 ? accent.brand : accent.green} strokeWidth={12} strokeLinecap="round" fill="none"/> : null}
      </Svg>
      <View style={styles.gaugeText}>
        <Label text={data.levelText} variant="heading-xl" lines={1}/>
        {data.range ? <Label text={data.range} variant="body-sm" tone="tertiary" lines={1}/> : null}
      </View>
    </View>
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

/** The Feed's Instagram card (1:1901): up to three photos fanned behind each other, and a summary. */
export function MediaDigestPreset({text, data, children}: Props<MediaDigestData>) {
  const images = data.images.map(mediaSource).filter((uri): uri is string => !!uri);
  return <PresetShell text={text}><PresetFrame>
    <FeedHeader icon={mediaSource(data.icon)} title={data.app} trailing={data.authors?.join(', ')}/>
    {images.length ? <View style={styles.stack}>
      {images.slice(1).map((uri, i) => <View key={uri} style={[styles.post, styles.back, {transform: [{translateX: (i ? 1 : -1) * 56}, {rotate: `${(i ? 1 : -1) * 8}deg`}]}]}>
        <PresetImage src={uri} width="100%" height="100%" radius={radii.lg}/>
      </View>)}
      <View style={styles.post}><PresetImage src={images[0]} width="100%" height="100%" radius={radii.lg}/></View>
    </View> : null}
    <Label text={data.summary} tone="secondary" lines={3}/>
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

const styles = StyleSheet.create({
  flex: {flex: 1, minWidth: 0},
  pair: {flexDirection: 'row', gap: 8},
  wrap: {flexDirection: 'row', flexWrap: 'wrap', gap: 6, alignItems: 'center'},
  inline: {flexDirection: 'row', alignItems: 'center', gap: 8, marginTop: 6},
  between: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', gap: 8},
  rows: {gap: 6},
  style: {flexDirection: 'row', alignItems: 'center', gap: 6, paddingHorizontal: 10, paddingVertical: 6, borderRadius: radii.full},
  over: {flexDirection: 'row', alignItems: 'center', gap: 4, paddingHorizontal: 10, paddingVertical: 4, borderRadius: radii.full, backgroundColor: surface[800], flexShrink: 1},
  dot: {width: 6, height: 6, borderRadius: 3},
  dark: {backgroundColor: '#1B1B1B'},
  viewfinder: {width: '100%', aspectRatio: 3 / 4, borderRadius: radii.xl, overflow: 'hidden', backgroundColor: '#2A2A2A'},
  gridV: {position: 'absolute', top: 0, bottom: 0, width: 1, backgroundColor: 'rgba(255,255,255,0.48)'},
  gridH: {position: 'absolute', left: 0, right: 0, height: 1, backgroundColor: 'rgba(255,255,255,0.48)'},
  overTop: {position: 'absolute', top: 8, left: 8, right: 8, flexDirection: 'row', justifyContent: 'space-between', gap: 8},
  segments: {flexDirection: 'row', padding: 4, borderRadius: radii.full},
  segment: {flex: 1, alignItems: 'center', paddingVertical: 6, borderRadius: radii.full},
  player: {width: '100%', aspectRatio: 16 / 9, borderRadius: radii.xl, overflow: 'hidden', justifyContent: 'flex-end'},
  posterless: {backgroundColor: '#2A2A2A'},
  caption: {padding: 12, gap: 2, backgroundColor: 'rgba(0,0,0,0.48)'},
  subtitle: {flexDirection: 'row', gap: 10, padding: 8, borderRadius: radii.lg, borderLeftWidth: 2, borderLeftColor: 'transparent'},
  time: {width: 44},
  track: {flexDirection: 'row', alignItems: 'center', gap: 12},
  play: {width: 32, height: 32, borderRadius: 16, alignItems: 'center', justifyContent: 'center'},
  quote: {borderRadius: radii.xl, overflow: 'hidden'},
  tag: {alignSelf: 'flex-start', paddingHorizontal: 6, paddingVertical: 2, borderBottomRightRadius: radii.lg, backgroundColor: 'rgba(255,113,62,0.24)'},
  quoteBody: {flexDirection: 'row', gap: 11, padding: 8, paddingBottom: 12},
  gauge: {alignItems: 'center', height: 96},
  gaugeText: {position: 'absolute', top: 40, alignItems: 'center'},
  stack: {height: 220, alignItems: 'center', justifyContent: 'center'},
  post: {position: 'absolute', width: 150, height: 200, borderRadius: radii.lg, overflow: 'hidden', borderWidth: 2, borderColor: '#FFFFFF'},
  back: {opacity: 0.9},
});
