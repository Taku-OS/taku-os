/**
 * Hotels to choose from (Figma Conversation 300:926), one per page. The page shown is the
 * selection a button sends, so "Book" books the hotel on screen.
 */
import React, {useEffect, useRef, useState, type ReactNode} from 'react';
import {ScrollView, StyleSheet, View, type ScrollViewInstance} from 'react-native';
import {useBoundProp} from '@json-render/react-native';
import {radii} from '../../feed/feedTokens';
import {FeedIcon} from '../../feed/feedVisual';
import {defaultChoice, type HotelListData} from '../../model/presets';
import {ActionRow, Chip, Dots, Label, PresetFrame, PresetImage, PresetShell, usePresetWords} from './parts';

type Hotel = HotelListData['items'][number];

/** "/night" after the price: a unit already written as "per night", "/晚" or "每晚" is kept as written. */
export function priceUnit(unit: string): string {
  const trimmed = unit.trim();
  if (/^(\/|per\s|每)/i.test(trimmed)) return trimmed.startsWith('/') ? trimmed : ` ${trimmed}`;
  return `/${trimmed}`;
}

function HotelPage({hotel}: {hotel: Hotel}) {
  return <View style={styles.page}>
    <View style={styles.photo}><PresetImage src={hotel.image} label={hotel.title} height={174} fallback={hotel.title}/></View>
    <View style={styles.details}>
      <View style={styles.top}>
        {hotel.address ? <View style={styles.address}><FeedIcon name="locate" tone="tertiary"/><Label text={hotel.address} variant="body-sm" tone="tertiary" lines={2} style={styles.flex}/></View> : null}
        <Label text={hotel.title} variant="body-xl-medium" lines={2}/>
        {hotel.tags?.length || hotel.rating ? <View style={styles.tags}>
          {hotel.tags?.map(tag => <Chip key={tag} text={tag} icon={/wi-?fi/i.test(tag) ? <FeedIcon name="wifi" pixels={12}/> : undefined}/>)}
          {hotel.rating ? <Chip text={hotel.rating} icon={<FeedIcon name="star" pixels={12}/>}/> : null}
        </View> : null}
      </View>
      {hotel.price ? <View style={styles.price}>
        <Label text={hotel.price} variant="heading-xl" lines={1}/>
        {hotel.unit ? <Label text={priceUnit(hotel.unit)} variant="body-lg" tone="secondary" lines={1}/> : null}
      </View> : null}
    </View>
  </View>;
}

export function HotelListPreset({text, data, selection, binding, children}: {
  text?: string; data: HotelListData; selection?: string[] | null; binding?: string; children?: ReactNode;
}) {
  const [bound, setBound] = useBoundProp<string[] | null | undefined>(selection, binding);
  const first = defaultChoice('hotel_list', data);
  const selectedId = bound?.[0] ?? first;
  const index = Math.max(0, data.items.findIndex(hotel => hotel.id === selectedId));
  const [width, setWidth] = useState(0);
  const scroll = useRef<ScrollViewInstance>(null);
  useEffect(() => { if (width) scroll.current?.scrollTo({x: index * width, animated: false}); }, [index, width]);
  const settle = (offset: number) => {
    const next = data.items[Math.round(offset / Math.max(1, width))];
    if (next && next.id !== selectedId && binding) setBound([next.id]);
  };
  const words = usePresetWords(), label = data.label ?? words.hotels;
  return <PresetShell text={text}><PresetFrame>
    <View style={styles.header}>
      {data.sourceIcons?.length ? <View style={styles.source}>
        <Label text={words.source} tone="secondary"/>
        <View style={{width: 16 + (data.sourceIcons.length - 1) * 8, height: 16}}>
          {[...data.sourceIcons].reverse().map((icon, i, all) => <View key={icon} style={[styles.sourceIcon, {left: (all.length - 1 - i) * 8}]}>
            <PresetImage src={icon} width={14} height={14} radius={7}/>
          </View>)}
        </View>
      </View> : <View/>}
      {data.items.length ? <Label text={`${label} ${index + 1}/${data.items.length}`} tone="secondary"/> : null}
    </View>
    <View onLayout={event => setWidth(event.nativeEvent.layout.width)}>
      {width ? <ScrollView ref={scroll} horizontal pagingEnabled showsHorizontalScrollIndicator={false} contentOffset={{x: index * width, y: 0}}
        onMomentumScrollEnd={event => settle(event.nativeEvent.contentOffset.x)}>
        {data.items.map(hotel => <View key={hotel.id} style={{width}}><HotelPage hotel={hotel}/></View>)}
      </ScrollView> : data.items[0] ? <HotelPage hotel={data.items[0]}/> : null}
    </View>
    <ActionRow>{children}</ActionRow>
    <Dots count={data.items.length} index={index}/>
  </PresetFrame></PresetShell>;
}

const styles = StyleSheet.create({
  header: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', gap: 8},
  source: {flexDirection: 'row', alignItems: 'center', gap: 4},
  sourceIcon: {position: 'absolute', top: 0, width: 16, height: 16, borderRadius: 8, borderWidth: 1, borderColor: '#81C0F9', overflow: 'hidden'},
  page: {flexDirection: 'row', gap: 8, alignItems: 'stretch'},
  photo: {flex: 1, minWidth: 0, borderRadius: radii.xl, overflow: 'hidden'},
  details: {flex: 1, minWidth: 0, gap: 12, justifyContent: 'space-between'},
  top: {gap: 4},
  address: {flexDirection: 'row', alignItems: 'flex-start', gap: 2},
  flex: {flex: 1, minWidth: 0},
  tags: {flexDirection: 'row', flexWrap: 'wrap', gap: 4},
  price: {flexDirection: 'row', alignItems: 'baseline'},
});
