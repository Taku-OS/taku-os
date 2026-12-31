/**
 * A pinned Panel as Home shows it. `PanelScene` is the Panel's Home page at the size of the screen: what Home stands
 * on, the page title and the card where Home puts them. `PanelPreview` scales it into a tile (Figma 3-1, node
 * 1725:4058), the detail frame (3-2-1 / 3-2-2, node 1725:4194) or the card a reply leads to its panel with.
 *
 * Everything of the scene is drawn inside this window, so the frame around it scales it and cuts it off. An NSH card
 * is another process's layer below the window, which no frame here reaches, and is shown as its picture (`still`).
 * The scene looks as Home does whatever the chat's appearance is. Home follows the system, so the ground, the ink of
 * the title and the card's theme do too, and the card stands on that ground as it does on Home.
 */
import React, {useEffect, useState} from 'react';
import {ActivityIndicator, AppState, Image, ScrollView, StyleSheet, Text, View, useColorScheme, useWindowDimensions, type StyleProp, type ViewStyle} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import Svg, {Defs, LinearGradient, Rect, Stop} from 'react-native-svg';
import {GenUiCard} from '../components/GenUiCard';
import {NshGenUiSurface} from '../components/NshGenUiSurface';
import {chatColors, chatType, homeColors, themedStyles} from '../chat/chatTheme';
import {chatText} from '../chat/chatText';
import {imageUri} from '../feed/assets';
import {containsChinese} from '../theme';
import type {PanelRecord} from '../model/panel';
import {READ_AGAIN_MS, readPanelCard, type PanelCard, type PanelSource} from './panelCard';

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

/**
 * What Home stands on (Backdrop.kt): by day the bundled wallpaper, by night a gradient from black to #323236 that
 * rises almost straight down the screen and 15 % to the right. The end point puts that rise in the units of the box.
 */
const NIGHT = {x: 0.15 / (0.15 * 0.15 + 0.85 * 0.85), y: 0.85 / (0.15 * 0.15 + 0.85 * 0.85)};
function HomeGround({dark}: {dark: boolean}) {
  if (!dark) return <Image source={WALLPAPER} resizeMode="cover" style={StyleSheet.absoluteFill}/>;
  return <Svg style={StyleSheet.absoluteFill} width="100%" height="100%">
    <Defs><LinearGradient id="home-night" x1="0" y1="0" x2={NIGHT.x} y2={NIGHT.y}>
      <Stop offset="0" stopColor="#000000"/>
      <Stop offset="1" stopColor="#323236"/>
    </LinearGradient></Defs>
    <Rect width="100%" height="100%" fill="url(#home-night)"/>
  </Svg>;
}

/** Home's ink and fills on that ground (Tokens.kt): the chat's own colors are for its appearance, not Home's. */
const homeInk = (dark: boolean) => dark
  ? {primary: 'rgba(255,255,255,0.92)', tertiary: 'rgba(255,255,255,0.64)', fill: 'rgba(255,255,255,0.08)'}
  : {primary: homeColors.textPrimary, tertiary: homeColors.textTertiary, fill: homeColors.fillControl};

/**
 * The panel's current NSH project or matter, read once per source version. A read that fails is made again, and the
 * panel is unavailable only after the last of them; coming back to the app asks once more. Until a new version is
 * read, the panel shows the one before it.
 */
export function usePanelCard(panel: PanelSource | null): PanelCard {
  const [card, setCard] = useState<{key: string; panelId: string; card: PanelCard} | null>(null);
  const key = panel ? `${panel.panelId}/${panel.matterId}/${panel.sourceVersion}` : '';
  useEffect(() => {
    if (!panel) return;
    let current = true, failed = false, timer: ReturnType<typeof setTimeout> | undefined;
    const read = (attempt: number) => {
      failed = false;
      readPanelCard(panel).then(next => { if (current) setCard({key, panelId: panel.panelId, card: next}); }, () => {
        if (!current) return;
        const again = READ_AGAIN_MS[attempt];
        if (again !== undefined) { timer = setTimeout(() => read(attempt + 1), again); return; }
        failed = true;
        setCard({key, panelId: panel.panelId, card: {state: 'failed'}});
      });
    };
    read(0);
    const lifecycle = AppState.addEventListener('change', status => { if (status === 'active' && failed) read(0); });
    return () => { current = false; clearTimeout(timer); lifecycle.remove(); };
    // The key covers the panel, matter, and source version; the rest of the record is not read here.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [key]);
  const shows = card?.card.state === 'nsh' || card?.card.state === 'ready';
  return card && panel && (card.key === key || shows && card.panelId === panel.panelId) ? card.card : {state: 'loading'};
}

/** The panel's card at [width], or its loading / unavailable state. An NSH card is its picture, see the file's note. */
export function PanelCardView({panel, card, language, active, preload, width = PANEL_WIDTH, dark}: {
  panel: Pick<PanelRecord, 'originThreadId'>; card: PanelCard; language: 'en' | 'zh'; active: boolean; preload?: boolean; width?: number;
  /** Home's appearance, for what stands in for the card. */
  dark: boolean;
}) {
  if (card.state === 'nsh') return <View style={{width}}>
    <NshGenUiSurface project={card.nshProject} surface="panels" height={420} still/>
  </View>;
  if (card.state === 'ready') return <View style={{width}}>
    <GenUiCard threadId={panel.originThreadId} presentation={card.presentation} language={language} active={active} preload={preload} surface="panel"/>
  </View>;
  const ink = homeInk(dark);
  return <View style={[styles.placeholder, {width, backgroundColor: ink.fill}]}>
    {card.state === 'loading' ? <ActivityIndicator color={ink.tertiary}/>
      : <Text style={[chatType.bodyMd(language === 'zh'), styles.unavailable, {color: ink.tertiary}]}>{chatText(language)(card.state === 'missing' ? 'panelMissing' : 'panelUnavailable')}</Text>}
  </View>;
}

/** Which of the Panel's Home page is shown: all of it from the top of the screen, or the card alone on Home's ground. */
type ScenePart = 'page' | 'card';

/**
 * The Panel's Home page at full screen size: Home's ground, the title and the card in Home's places.
 * [interactive] lets the page scroll and be read (detail page); tiles are pictures.
 */
function PanelScene({panel, card, language, interactive, part}: {
  panel: Pick<PanelRecord, 'originThreadId' | 'title'>; card: PanelCard; language: 'en' | 'zh'; interactive: boolean; part: ScenePart;
}) {
  const screen = useWindowDimensions();
  const home = homePanelLayout(screen.width, screen.height, useSafeAreaInsets());
  const dark = useColorScheme() === 'dark';
  return <View style={{width: home.width, height: home.height}} pointerEvents={interactive ? 'box-none' : 'none'}>
    <HomeGround dark={dark}/>
    {/* As on Home (PanelPageUi.kt): the whole page scrolls, title included, between the insets. */}
    <ScrollView scrollEnabled={interactive} showsVerticalScrollIndicator={false} style={styles.homeBody}
      contentContainerStyle={[styles.homeScroll, {paddingTop: part === 'card' ? home.side : home.top, paddingBottom: home.bottom + 16, paddingHorizontal: home.side}]}>
      {part === 'page' && <Text numberOfLines={1} style={[chatType.headingXl(containsChinese(panel.title)), styles.homeTitle, {color: homeInk(dark).primary}]}>
        {panel.title || chatText(language)('panelPreview')}</Text>}
      <PanelCardView panel={panel} card={card} language={language} active={interactive} preload={!interactive} width={home.cardWidth} dark={dark}/>
    </ScrollView>
  </View>;
}

/**
 * The Panel's Home page scaled to this view's width, top-aligned and clipped to its height, with
 * [radius] corners: the 3-1 tile (24 dp) or the 3-2 detail frame (32 dp).
 */
export function PanelPreview({panel, language, height, radius = 24, interactive = false, part = 'page', card: given, style}: {
  panel: PanelSource & Pick<PanelRecord, 'title'>; language: 'en' | 'zh'; height: number; radius?: number; interactive?: boolean; part?: ScenePart;
  card?: PanelCard; style?: StyleProp<ViewStyle>;
}) {
  const own = usePanelCard(given ? null : panel);
  const screen = useWindowDimensions();
  const [width, setWidth] = useState(0);
  const scale = width > 0 ? width / screen.width : 0;
  return <View style={[styles.tile, {height, borderRadius: radius}, style]} pointerEvents={interactive ? 'box-none' : 'none'}
    accessibilityElementsHidden={!interactive} importantForAccessibility={interactive ? 'auto' : 'no-hide-descendants'}
    onLayout={event => setWidth(event.nativeEvent.layout.width)}>
    {scale > 0 && <View style={{width: screen.width, height: screen.height, transform: [{scale}], transformOrigin: 'top left'}}>
      <PanelScene panel={panel} card={given ?? own} language={language} interactive={interactive} part={part}/>
    </View>}
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  tile: {overflow: 'hidden', backgroundColor: chatColors.fillControl},
  homeTitle: {paddingTop: 12, paddingBottom: 16},
  homeBody: {flex: 1},
  homeScroll: {gap: 12},
  placeholder: {minHeight: 240, alignItems: 'center', justifyContent: 'center', borderRadius: 32, padding: 16},
  unavailable: {textAlign: 'center'},
}));
