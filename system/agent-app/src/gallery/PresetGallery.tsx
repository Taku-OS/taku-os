/**
 * `?presets=dark|light`: every preset card drawn through the real reply path (a sample request,
 * the shared preset layout, the chat registry) in one theme, for design review against Figma.
 */
import React, {useMemo} from 'react';
import {ImageBackground, ScrollView, StyleSheet, Text, View} from 'react-native';
import {JSONUIProvider, Renderer, createStateStore} from '@json-render/react-native';
import {registry} from '../components/genuiRegistry';
import {CardLanguage} from '../components/genuiWidgets';
import {CardSurfaceContext, CardThemeContext, type CardTheme} from '../feed/cardTheme';
import {imageUri, setFeedAssetBase} from '../feed/assets';
import {cardState, templateSpec, type UiRequest} from '../model/genui';
import {SAMPLES, samplePanel, sampleRequest} from './presetSamples';
import {FEED_ASSETS} from './FeedGallery';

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

/** `?panel=1`: a Kyoto-style Panel page of modules, light, over the home wallpaper as the desktop shows it. */
export function PanelShot({assetBase}: {assetBase: string}) {
  setFeedAssetBase(new URL(FEED_ASSETS, assetBase).href);
  const request = useMemo(() => samplePanel([{name: 'app_group'}, {name: 'checklist', span: 'half'}, {name: 'vehicle_status', span: 'half'},
    {name: 'itinerary'}, {name: 'flight'}]), []);
  return <ImageBackground source={{uri: imageUri('asset:feed/home/wallpaper.jpg') ?? ''}} style={styles.page}>
    <ScrollView contentContainerStyle={styles.content}>
      <CardThemeContext.Provider value="light"><CardSurfaceContext.Provider value="panel"><CardLanguage.Provider value="en">
        <Sample request={request}/>
      </CardLanguage.Provider></CardSurfaceContext.Provider></CardThemeContext.Provider>
    </ScrollView>
  </ImageBackground>;
}
