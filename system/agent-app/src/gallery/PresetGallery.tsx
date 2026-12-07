/**
 * `?presets=dark|light`: every preset card drawn through the real reply path (a sample request,
 * the shared preset layout, the chat registry) in one theme, for design review against Figma.
 */
import React, {useMemo} from 'react';
import {ScrollView, StyleSheet, Text, View} from 'react-native';
import {JSONUIProvider, Renderer, createStateStore} from '@json-render/react-native';
import {registry} from '../components/genuiRegistry';
import {CardLanguage} from '../components/genuiWidgets';
import {CardSurfaceContext, CardThemeContext, type CardTheme} from '../feed/cardTheme';
import {setFeedAssetBase} from '../feed/assets';
import {cardState, templateSpec, type UiAction, type UiBlock, type UiRequest} from '../model/genui';
import {PRESETS, choiceBlockId, type PresetName} from '../model/presets';
import {FEED_ASSETS} from './FeedGallery';

const empty = {type: 'text', value: null} as const;
const block = (id: string, patch: Partial<UiBlock>): UiBlock => ({id, kind: 'preset', title: '', text: '', value: empty, image: '', url: '', items: [], config: {}, ...patch});
const action = (id: string, label: string, style: UiAction['style']): UiAction => ({id, label, reply: label, style, actionRef: `sample-${id}`});

/** Sample content from the Figma frames (Conversation 300:862, Feed 1:1901, Panel 1:5821) and TAKU-555. */
const SAMPLES: {name: PresetName; text: string; data: Record<string, unknown>; actions: UiAction[]}[] = [
  {name: 'flight', text: 'Done. Flight is booked.', actions: [action('detail', 'View detail', 'secondary')], data: {
    airline: 'Air Canada', flightNo: 'EK 801', status: 'Flight booked', duration: '13h 48m', price: '$580', cabin: 'Premium Economic',
    from: {code: 'YHZ', time: '23:00', date: 'Nov 2', city: 'Halifax'}, to: {code: 'KIX', time: '09:12', date: 'Nov 3', city: 'Kyoto'}}},
  {name: 'hotel_list', text: 'Here are the hotels I found for you.', actions: [action('read', 'Mark as read', 'secondary'), action('book', 'Book', 'primary')], data: {
    label: 'Hotels', items: [
      {id: 'cozy', title: 'Cozy Cabin', image: 'asset:feed/presets/sample-hotel.jpg', address: '1234 Rd, Kyoto, Japan', rating: '4.9', tags: ['2 Bedrooms', 'No Pets', 'Smoking free', 'Wifi'], price: '$280', unit: 'night'},
      {id: 'machiya', title: 'Gion Machiya', address: 'Higashiyama, Kyoto', rating: '4.7', tags: ['1 Bedroom', 'Garden'], price: '$240', unit: 'night'},
      {id: 'station', title: 'Station Hotel', address: 'Shimogyo, Kyoto', rating: '4.5', tags: ['Breakfast'], price: '$190', unit: 'night'},
    ]}},
  {name: 'weather', text: 'Here is the weather in San Francisco.', actions: [], data: {
    city: 'San Francisco', temp: '18°', condition: 'Partly cloudy', icon: 'partly-cloudy', high: '20°', low: '13°', updatedAt: 'Updated 09:30',
    forecast: [{day: 'Tue', icon: 'sun', high: '21°', low: '13°'}, {day: 'Wed', icon: 'partly-cloudy', high: '19°', low: '12°'}, {day: 'Thu', icon: 'cloud', high: '17°', low: '12°'},
      {day: 'Fri', icon: 'rain', high: '16°', low: '11°'}, {day: 'Sat', icon: 'sun', high: '20°', low: '12°'}]}},
  {name: 'order_item', text: 'Your usual is ready to order.', actions: [action('customize', 'Customize', 'secondary'), action('order', 'Order now', 'primary')], data: {
    brand: 'Starbucks', brandIcon: 'asset:feed/starbucks/logo.svg', store: 'Spring Garden Rd 5244',
    item: {name: 'Iced Latte', image: 'asset:feed/starbucks/iced-latte.webp', tags: ['2% Milk', '2 Shots', 'Espresso']},
    options: [{id: 'tall', label: 'Tall'}, {id: 'grande', label: 'Grande'}, {id: 'venti', label: 'Venti'}], total: '$5.5'}},
  {name: 'smart_home', text: 'Your home is all set.', actions: [action('lights', 'Turn off lights', 'primary')], data: {
    home: 'My Home', status: '5 Devices connected', camera: {image: 'asset:feed/home/wallpaper.jpg', live: true}, devices: [
      {id: 'lamp', name: 'Smart Lamp', icon: 'lamp', state: 'On', on: true}, {id: 'temp', name: 'Temperature', icon: 'thermostat', state: '18°', level: {value: 18, min: 10, max: 30}},
      {id: 'door', name: 'Smart Door', icon: 'door', state: 'Locked', on: true}, {id: 'tv', name: 'Smart TV', icon: 'tv', state: 'Off', on: false},
      {id: 'speaker', name: 'Marshall Speaker', icon: 'speaker', state: 'On', on: true}]}},
  {name: 'list', text: 'Three ways home tonight.', actions: [action('choose', 'Book this ride', 'primary')], data: {
    app: 'Rides', heading: 'Home · 12 min', items: [
      {id: 'comfort', title: 'Comfort', subtitle: 'Roomier car · 4 min away', value: '$32–40', valueNote: 'Estimate'},
      {id: 'shared', title: 'Shared', subtitle: 'Up to 2 stops · 7 min away', value: '$18', valueNote: 'Estimate'},
      {id: 'black', title: 'Black', subtitle: 'Premium · 9 min away', detail: 'Leather seats, bottled water', value: '$61'}],
    recommended: 'comfort'}},
];

function sampleRequest({name, text, data, actions}: typeof SAMPLES[number]): UiRequest {
  const id = name.replace(/_/g, '-'), choices = PRESETS[name].choices as {array: string; label: string} | null;
  const entries = choices ? (data[choices.array] as {id: string}[] | undefined) ?? [] : [];
  const blocks = [block(id, {text, data, config: {preset: name}})];
  if (choices && entries.length) blocks.push(block(choiceBlockId(id), {kind: 'choices', items: entries.map(entry => ({
    id: entry.id, label: String((entry as Record<string, unknown>)[choices.label]), value: empty, detail: '', url: '', image: '', icon: ''}))}));
  return {version: 2, key: `gallery-${id}`, mode: 'card', title: '', summary: '', blocks, actions};
}

function Sample({request}: {request: UiRequest}) {
  const spec = useMemo(() => templateSpec(request), [request]);
  const store = useMemo(() => createStateStore(cardState(request)), [request]);
  return <JSONUIProvider registry={registry} store={store} handlers={{reply: async () => {}, setState: async () => {}, openURL: async () => {}}}>
    <Renderer spec={spec} registry={registry} includeStandard={false}/>
  </JSONUIProvider>;
}

export function PresetShot({assetBase, theme, only}: {assetBase: string; theme: CardTheme; only?: string | null}) {
  setFeedAssetBase(new URL(FEED_ASSETS, assetBase).href);
  const requests = useMemo(() => SAMPLES.filter(sample => !only || sample.name === only).map(sampleRequest), [only]);
  return <ScrollView style={[styles.page, theme === 'dark' ? styles.dark : styles.light]} contentContainerStyle={styles.content}>
    <CardThemeContext.Provider value={theme}><CardSurfaceContext.Provider value="chat"><CardLanguage.Provider value="en">
      {requests.map(request => <View key={request.key} style={styles.sample}>
        <Text style={[styles.label, {color: theme === 'dark' ? '#FFFFFFA3' : '#000000A3'}]}>{request.blocks[0].config.preset}</Text>
        <Sample request={request}/>
      </View>)}
    </CardLanguage.Provider></CardSurfaceContext.Provider></CardThemeContext.Provider>
  </ScrollView>;
}

const styles = StyleSheet.create({
  page: {flex: 1},
  // The dark chat backdrop (Content/900 over the wallpaper) and the light Panel canvas.
  dark: {backgroundColor: '#141414'},
  light: {backgroundColor: '#E3E3E3'},
  content: {width: 412, alignSelf: 'center', padding: 16, gap: 24},
  sample: {gap: 8},
  label: {fontSize: 12, fontFamily: 'monospace'},
});
