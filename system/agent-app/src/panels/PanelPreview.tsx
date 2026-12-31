/**
 * A pinned Panel drawn from its current matter, as the desktop draws it: the same GenUiCard over the
 * native snapshot. `PanelScene` is the Panel's Home page in miniature — the Home wallpaper, the page
 * title and the card where Home puts them — scaled into a tile (Figma 3-1, node 1725:4058) or the
 * detail frame (3-2-1 / 3-2-2, node 1725:4194).
 */
import React, {useEffect, useState} from 'react';
import {ActivityIndicator, Image, ScrollView, StyleSheet, Text, View, useWindowDimensions, type StyleProp, type ViewStyle} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {GenUiCard} from '../components/GenUiCard';
import {NshGenUiSurface} from '../components/NshGenUiSurface';
import {genuiGetView, type NshProjectRef} from '../model/nshGenUi';
import {chatColors, chatType, themedStyles} from '../chat/chatTheme';
import {imageUri} from '../feed/assets';
import {containsChinese} from '../theme';
import {callAgent} from '../native/agent';
import {record} from '../model/session';
import {applyMatterSnapshot, ensureCard, parseMatterPresentation} from '../model/genuiStore';
import type {CardPresentation} from '../model/genui';
import type {PanelRecord} from '../model/panel';

/** The card width when no Home page frames it (Figma 3-2-1's 314 dp panel). */
export const PANEL_WIDTH = 314;

/** Home's wallpaper: the bundled image `taku-home` draws behind every page (Backdrop.kt). */
const WALLPAPER = {uri: imageUri('asset:feed/home/wallpaper.jpg') ?? ''};

/**
 * Where Home puts a Panel page's parts, in dp on a [width] × [height] screen: HomeScreen.kt's insets
 * (status bar or 52 dp, plus 13 dp; 150 dp over the navigation bar) and PanelPageUi.kt's 16 dp side
 * margins, Heading/xl title 12 dp below the inset and 28 dp from title to content.
 */
export function homePanelLayout(width: number, height: number, insets: {top: number; bottom: number}) {
  const top = Math.max(insets.top, 52) + 13;
  return {width, height, top, bottom: 150 + insets.bottom, side: 16, cardWidth: width - 32};
}

type Card =
  | {state: 'loading' | 'missing' | 'failed'}
  | {state: 'ready'; presentation: CardPresentation}
  | {state: 'nsh'; nshProject: NshProjectRef};

/** Reads the panel's current NSH GenUI binding or matter once per source version. */
export function usePanelCard(panel: Pick<PanelRecord, 'panelId' | 'matterId' | 'originThreadId' | 'sourceVersion'> | null): Card {
  const [card, setCard] = useState<{key: string; card: Card} | null>(null);
  const key = panel ? `${panel.panelId}/${panel.matterId}/${panel.sourceVersion}` : '';
  useEffect(() => {
    if (!panel) return;
    let current = true;
    const load = async () => {
      const nshView = await genuiGetView(`panel:${panel.panelId}`).catch(() => null);
      if (nshView && nshView.projectId && nshView.artifactKey && nshView.projectRevision > 0) {
        if (current) {
          setCard({
            key,
            card: {
              state: 'nsh',
              nshProject: {
                schema: 'taku.nsh-genui/1',
                presentationRef: nshView.presentationRef,
                projectId: nshView.projectId,
                projectRevision: nshView.projectRevision,
                artifactKey: nshView.artifactKey,
                ...(nshView.params ? {params: nshView.params} : {}),
                fallbackText: nshView.fallbackText,
              },
            },
          });
        }
        return;
      }
      if (panel.matterId.startsWith('nsh:')) {
        if (current) setCard({key, card: {state: 'missing'}});
        return;
      }
      const result = await callAgent<{snapshot: unknown}>('readMatter', {matterId: panel.matterId});
      const raw = record(record(result).snapshot);
      const presentation = parseMatterPresentation(raw.presentation, panel.originThreadId);
      if (presentation) {
        ensureCard(panel.originThreadId, presentation);
        applyMatterSnapshot(raw);
      }
      if (current) setCard({key, card: presentation ? {state: 'ready', presentation} : {state: 'missing'}});
    };
    void load().catch(() => { if (current) setCard({key, card: {state: 'failed'}}); });
    return () => { current = false; };
    // The key covers the panel, matter, and source version; the rest of the record is not read here.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [key]);
  return card?.key === key ? card.card : {state: 'loading'};
}

/** The live panel, or its loading / unavailable state, at [width]. */
export function PanelCardView({panel, card, language, active, preload, width = PANEL_WIDTH, bare}: {
  panel: Pick<PanelRecord, 'originThreadId'>; card: Card; language: 'en' | 'zh'; active: boolean; preload?: boolean; width?: number;
  /** Inside a tile, which already draws the placeholder surface. */
  bare?: boolean;
}) {
  if (card.state === 'nsh') return <View style={{width}}>
    <NshGenUiSurface project={card.nshProject} surface="panels" height={420}/>
  </View>;
  if (card.state === 'ready') return <View style={{width}}>
    <GenUiCard threadId={panel.originThreadId} presentation={card.presentation} language={language} active={active} preload={preload} surface="panel"/>
  </View>;
  return <View style={[styles.placeholder, bare && styles.bare, {width}]}>
    {card.state === 'loading' ? <ActivityIndicator color={chatColors.textTertiary}/>
      : <Text style={[chatType.bodyMd(language === 'zh'), styles.tertiary]}>{language === 'zh' ? '面板暂时无法加载' : 'Panel unavailable'}</Text>}
  </View>;
}

/**
 * The Panel's Home page at full screen size: the wallpaper, the title and the card in Home's
 * places. [interactive] lets the card scroll and take touches (detail page); tiles are pictures.
 */
function PanelScene({panel, card, language, interactive}: {
  panel: Pick<PanelRecord, 'originThreadId' | 'title'>; card: Card; language: 'en' | 'zh'; interactive: boolean;
}) {
  const screen = useWindowDimensions();
  const home = homePanelLayout(screen.width, screen.height, useSafeAreaInsets());
  return <View style={{width: home.width, height: home.height}} pointerEvents={interactive ? 'box-none' : 'none'}>
    <Image source={WALLPAPER} resizeMode="cover" style={StyleSheet.absoluteFill}/>
    {/* As on Home (PanelPageUi.kt): the whole page scrolls, title included, between the insets. */}
    <ScrollView scrollEnabled={interactive} showsVerticalScrollIndicator={false} style={styles.homeBody}
      contentContainerStyle={[styles.homeScroll, {paddingTop: home.top, paddingBottom: home.bottom + 16, paddingHorizontal: home.side}]}>
      <Text numberOfLines={1} style={[chatType.headingXl(containsChinese(panel.title)), styles.homeTitle]}>{panel.title || 'Panel'}</Text>
      <PanelCardView panel={panel} card={card} language={language} active={interactive} preload={!interactive} width={home.cardWidth}/>
    </ScrollView>
  </View>;
}

/**
 * The Panel's Home page scaled to this view's width, top-aligned and clipped to its height, with
 * [radius] corners: the 3-1 tile (24 dp) or the 3-2 detail frame (32 dp).
 */
export function PanelPreview({panel, language, height, radius = 24, interactive = false, card: given, style}: {
  panel: Pick<PanelRecord, 'panelId' | 'matterId' | 'originThreadId' | 'sourceVersion' | 'title'>; language: 'en' | 'zh'; height: number; radius?: number; interactive?: boolean; card?: Card; style?: StyleProp<ViewStyle>;
}) {
  const own = usePanelCard(given ? null : panel);
  const screen = useWindowDimensions();
  const [width, setWidth] = useState(0);
  const scale = width > 0 ? width / screen.width : 0;
  return <View style={[styles.tile, {height, borderRadius: radius}, style]} pointerEvents={interactive ? 'box-none' : 'none'}
    accessibilityElementsHidden={!interactive} importantForAccessibility={interactive ? 'auto' : 'no-hide-descendants'}
    onLayout={event => setWidth(event.nativeEvent.layout.width)}>
    {scale > 0 && <View style={{width: screen.width, height: screen.height, transform: [{scale}], transformOrigin: 'top left'}}>
      <PanelScene panel={panel} card={given ?? own} language={language} interactive={interactive}/>
    </View>}
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  tile: {overflow: 'hidden', backgroundColor: chatColors.fillControl},
  homeTitle: {paddingTop: 12, paddingBottom: 16},
  homeBody: {flex: 1},
  homeScroll: {gap: 12},
  placeholder: {minHeight: 240, alignItems: 'center', justifyContent: 'center', borderRadius: 32, backgroundColor: chatColors.fillControl, padding: 16},
  bare: {backgroundColor: 'transparent'},
  tertiary: {color: chatColors.textTertiary},
}));
