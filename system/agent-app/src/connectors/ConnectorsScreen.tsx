/**
 * Connector page (Figma 4-1, node 1725:4288, titled Connector): the connected apps first, then the
 * remaining apps by category, and the search field pinned at the bottom. Two or more connected
 * apps stand as the design's strip of logos, each opening its app's sheet; a single one, and the
 * matches of a search, are rows. Each row ends in its connection state instead of the plugin
 * list's + and More: Connect, Authorize (the user started signing in but has not finished, or
 * must sign in again) or Connected.
 */
import React, {useEffect, useRef, useState} from 'react';
import {ActivityIndicator, BackHandler, Linking, Pressable, ScrollView, StyleSheet, Text, TextInput, View, type StyleProp, type ViewStyle} from 'react-native';
import {useLocalSearchParams, useRouter} from 'expo-router';
import {useLocales} from 'expo-localization';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {GlassBackdropHost} from '../chat/GlassBackdrop';
import {GlassRim} from '../chat/ChatSurfaces';
import {ChromeIcon} from '../chat/ChromeIcon';
import {DeleteDialog, PageHeader} from '../chat/ChatOverlays';
import {chatBlur, chatColors, chatType, themedStyles, useChatAppearance} from '../chat/chatTheme';
import {chatText} from '../chat/chatText';
import {useChatBackdrop} from '../chat/useChatBackdrop';
import {useImeBottom} from '../chat/useImeBottom';
import {languageFor} from '../i18n';
import {containsChinese} from '../theme';
import {AgentGatewayError} from '../native/agent';
import {useTakuFonts} from '../theme/useTakuFonts';
import {installedStrip} from '../plugins/marketModel';
import {SectionTitle} from '../plugins/PluginUi';
import {ConnectorLogo} from './ConnectorLogo';
import {ConnectorSheet} from './ConnectorSheet';
import {Spinner} from './Spinner';
import {connectedApps, connectorButton, connectorDescription, connectorErrorKey, connectorSections, connectorServiceKey, connectorTileColor, type ConnectorApp} from './model';
import {connectorErrorCode, connectorGateway, useConnectors, type ConnectorGateway} from './repository';

type Language = 'en' | 'zh';

/**
 * [gateway] is the device's connectors; the component catalog passes a fixture, [authorizing] to
 * show one app's button as it is while its sign-in is being opened, and [sheet] to show the page
 * with one app's sheet open.
 */
export function ConnectorsScreen({gateway = connectorGateway, authorizing = '', sheet = ''}: {gateway?: ConnectorGateway; authorizing?: string; sheet?: string}) {
  useChatAppearance();
  useChatBackdrop();
  const router = useRouter();
  const language = languageFor(useLocales()[0]?.languageTag), t = chatText(language);
  const insets = useSafeAreaInsets();
  const imeBottom = useImeBottom();
  const [fonts, fontError] = useTakuFonts();
  const connectors = useConnectors(gateway);
  const [query, setQuery] = useState('');
  const searching = query.trim() !== '';
  const [height, setHeight] = useState(0);
  const [busyId, setBusyId] = useState(authorizing);
  // The app whose sheet is open: a row opens it, and so does the row's button, which also starts the sign-in.
  const [sheetId, setSheetId] = useState(sheet);
  // See all: the connected strip opened into rows.
  const [allConnected, setAllConnected] = useState(false);
  // `taku-agent://connectors?status=failed`: the browser came back from a sign-in that did not finish.
  const returned = useLocalSearchParams<{status?: string}>().status === 'failed';
  const [notice, setNotice] = useState('');
  // A connect that failed while its app's sheet was open: the sheet shows it, next to the button that tries again.
  const [connectError, setConnectError] = useState<{id: string; text: string} | null>(null);
  const openSheet = useRef(sheetId);
  useEffect(() => { openSheet.current = sheetId; });
  const [dismissedReturn, setDismissedReturn] = useState(false);
  const [disconnecting, setDisconnecting] = useState<ConnectorApp | null>(null);
  const [dialogBusy, setDialogBusy] = useState(false);
  const [dialogError, setDialogError] = useState('');
  useEffect(() => {
    if (!searching) return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => { setQuery(''); return true; });
    return () => back.remove();
  }, [searching]);
  if (!fonts && !fontError) return <View style={styles.root}/>;
  const back = () => { if (router.canGoBack()) router.back(); else router.replace({pathname: '/', params: {sidebar: '1'}}); };
  // Straight to the Taku account's sign-in; a completed sign-in comes back here.
  const openAccount = () => router.push({pathname: '/system-ai', params: {section: 'taku', from: 'connectors'}});
  /** Connect and Authorize: start (or resume) the sign-in and open its page in the browser. */
  const connect = async (app: ConnectorApp) => {
    if (busyId) return;
    if (!connectors.signedIn) { openAccount(); return; }
    setBusyId(app.id); setNotice(''); setConnectError(null); setDismissedReturn(true);
    try {
      const result = await gateway.connect(app.id);
      if (result.authorizeUrl) {
        await Linking.openURL(result.authorizeUrl);
        // Leave the overview behind the browser so returning from authorization never restores
        // the app's detail sheet. Keep the sheet open if launching the browser fails, for retry.
        openSheet.current = '';
        setSheetId('');
        setConnectError(null);
      }
    } catch (error) {
      // Anything that is not a gateway failure is the page failing to open: no browser.
      const text = error instanceof AgentGatewayError ? t(connectorErrorKey(error.code)) : t('connectorBrowser');
      // The failure is shown where the user is: in the app's sheet, or on the page once that sheet has been closed.
      if (openSheet.current === app.id) setConnectError({id: app.id, text}); else setNotice(text);
    } finally {
      // Authorizing lasts until the list has been read again, so the button never flashes back to Connect.
      await connectors.refresh();
      setBusyId('');
    }
  };
  const disconnect = async (app: ConnectorApp) => {
    setDialogBusy(true); setDialogError('');
    try {
      await gateway.disconnect(app.id);
      setDisconnecting(null);
      setSheetId('');
    } catch (error) {
      setDialogError(t(connectorErrorKey(connectorErrorCode(error))));
    } finally {
      setDialogBusy(false);
      void connectors.refresh();
    }
  };
  // What the service banner says, when the list came back with a service failure.
  const service = !connectors.loading && connectors.serviceCode ? t(connectorServiceKey(connectors.serviceCode, connectors.statesKnown)) : '';
  // A failed action, or a sign-in that came back unfinished; it sits above the list, in the page's flow,
  // unless the service banner below it already says the same.
  const said = notice || (returned && !dismissedReturn ? t('connectorAuthorizeFailed') : '');
  const message = said === service ? '' : said;
  const connected = connectedApps(connectors.apps, query, language);
  // Figma 4-1 Installed: seven cells, the last a "+N" when there are more. Logos carry no names, so a search lists rows.
  const strip = installedStrip(connected);
  const asStrip = !searching && connected.length >= 2;
  const sections = connectorSections(connectors.apps, query, language);
  const headerBottom = insets.top + 64;
  // Figma 4-1 Bottom: the 48 dp search field 16 dp above the gesture bar (or the keyboard).
  const searchBottom = Math.max(insets.bottom, imeBottom) + 16;
  const searchTop = height - searchBottom - 48;
  const row = (app: ConnectorApp) => <ConnectorRow key={app.id} app={app} language={language} busy={busyId === app.id}
    onOpen={() => setSheetId(app.id)} onPress={() => { setSheetId(app.id); if (app.state !== 'connected') void connect(app); }}/>;
  const sheetApp = sheetId ? connectors.apps.find(app => app.id === sheetId) : undefined;
  const empty = !connected.length && !sections.length;
  const status = connectors.loading && !connectors.apps.length ? <ActivityIndicator color={chatColors.textTertiary} style={styles.status}/>
    : connectors.error && !connectors.apps.length ? <Pressable accessibilityRole="button" onPress={() => { void connectors.refresh(); }} style={styles.status}>
      <Text style={[chatType.bodyMd(language === 'zh'), styles.error, styles.center]}>{t(connectorErrorKey(connectors.error))}</Text>
    </Pressable>
    : empty ? <Text style={[chatType.bodyMd(language === 'zh'), styles.tertiary, styles.status]}>{t('noMatchingConnectors')}</Text> : null;
  return <View style={styles.root} onLayout={event => setHeight(event.nativeEvent.layout.height)}>
    <GlassBackdropHost style={StyleSheet.absoluteFill} topSharp={headerBottom + 8} topFull={0}
      bottomSharp={height > 0 ? searchTop - 32 : -1} bottomFull={height > 0 ? searchTop + 16 : 0} sigma={chatBlur.edgeSigma} fade uniformSigma={0}>
      <ScrollView testID="connectors-overview" keyboardShouldPersistTaps="handled"
        contentContainerStyle={[styles.content, {paddingTop: headerBottom + 8, paddingBottom: searchBottom + 48 + 32}]}>
        {!!message && <Pressable testID="connectors-notice" accessibilityRole="button" onPress={() => { setNotice(''); setDismissedReturn(true); }}
          style={({pressed}) => [styles.signIn, pressed && styles.pressed]}>
          <Text accessibilityLiveRegion="polite" style={[chatType.bodyMd(language === 'zh'), styles.error, styles.grow]}>{message}</Text>
        </Pressable>}
        {!connectors.loading && !connectors.signedIn && <Pressable testID="connectors-sign-in" accessibilityRole="button" onPress={openAccount}
          style={({pressed}) => [styles.signIn, pressed && styles.pressed]}>
          <Text style={[chatType.bodyMd(language === 'zh'), styles.secondary, styles.grow]}>
            {t(connectors.accountCode === 'ACCOUNT_SETUP_REQUIRED' ? 'connectorAccountSetup' : 'connectorSignIn')}
          </Text>
          <View style={[styles.button, styles.buttonPrimary]}>
            <Text style={[chatType.bodyMdMedium(language === 'zh'), styles.onStrong]}>{t('connectorSignInAction')}</Text>
          </View>
        </Pressable>}
        {!!service && <Pressable testID="connectors-unavailable" accessibilityRole="button"
          onPress={() => { void connectors.refresh(); }} style={({pressed}) => [styles.signIn, pressed && styles.pressed]}>
          <Text accessibilityLiveRegion="polite" style={[chatType.bodyMd(language === 'zh'), styles.secondary, styles.grow]}>
            {service}
          </Text>
          <View style={[styles.button, styles.buttonSecondary]}>
            <Text style={[chatType.bodyMdMedium(language === 'zh'), styles.primary]}>{t('connectorRetry')}</Text>
          </View>
        </Pressable>}
        {connected.length > 0 && <View style={styles.section}>
          <SectionTitle title={t('connectedCountTitle').replace('{n}', String(connected.length))} language={language}
            action={asStrip && strip.more ? {label: t(allConnected ? 'showLess' : 'seeAll'), onPress: () => setAllConnected(open => !open)} : undefined}/>
          {asStrip && !allConnected
            ? <View testID="connectors-strip" style={styles.strip}>
              {strip.shown.map(app => <Pressable key={app.id} testID={`connector-tile-${app.id}`} accessibilityRole="button" accessibilityLabel={app.name}
                onPress={() => setSheetId(app.id)} style={({pressed}) => [styles.stripCell, pressed && styles.pressed]}>
                <ConnectorTile app={app} style={styles.fill}/>
              </Pressable>)}
              {strip.more > 0 && <Pressable testID="connectors-strip-more" accessibilityRole="button" accessibilityLabel={t('seeAll')} onPress={() => setAllConnected(true)}
                style={({pressed}) => [styles.stripCell, styles.moreTile, pressed && styles.pressed]}>
                <Text style={[chatType.bodyLgMedium(), styles.secondary]}>+{strip.more}</Text>
              </Pressable>}
              {Array.from({length: Math.max(0, 7 - strip.shown.length - (strip.more ? 1 : 0))}, (_, index) => <View key={`gap-${index}`} style={styles.stripCell}/>)}
            </View>
            : <View style={styles.rows}>{connected.map(row)}</View>}
        </View>}
        {sections.map(section => <View key={section.key} style={styles.section}>
          <SectionTitle title={section.title} language={language}/>
          <View style={styles.rows}>{section.items.map(row)}</View>
        </View>)}
        {status}
      </ScrollView>
    </GlassBackdropHost>
    <PageHeader top={insets.top} title={t('connectorsTitle')} left={{icon: 'chevron', label: t('back'), onPress: back, testID: 'connectors-back'}}/>
    <View style={[styles.searchField, {bottom: searchBottom}]}>
      <GlassRim radius={24}/>
      <View style={styles.searchGlyph}><ChromeIcon name="searchField" size={18}/></View>
      <TextInput testID="connectors-search-input" value={query} onChangeText={setQuery} placeholder={`${t('searchConnectors')}…`}
        placeholderTextColor={chatColors.placeholder} accessibilityLabel={t('searchConnectors')} returnKeyType="search"
        style={[chatType.bodyLg(containsChinese(query)), styles.primary, styles.searchInput]}/>
    </View>
    {sheetApp && height > 0 && <ConnectorSheet key={sheetApp.id} app={sheetApp} gateway={gateway} language={language} busy={busyId === sheetApp.id}
      height={height} topInset={insets.top} bottomInset={insets.bottom} still={sheet === sheetApp.id}
      connectError={connectError?.id === sheetApp.id ? connectError.text : ''} onClose={() => { setSheetId(''); setConnectError(null); }}
      onConnect={() => { void connect(sheetApp); }} onDisconnect={() => { setDialogError(''); setDisconnecting(sheetApp); }}/>}
    {disconnecting && <DeleteDialog title={t('disconnectTitle')} name={disconnecting.name} body={t('disconnectBody')} language={language}
      busy={dialogBusy} error={dialogError} confirmLabel={t('disconnect')} onCancel={() => setDisconnecting(null)}
      onConfirm={() => { void disconnect(disconnecting); }}/>}
  </View>;
}

/** The app's logo on the logo's own ground (connectorTileColor), with the glass edge of Glass/Compact Surfaces: 44 dp in a row, its cell's size in the strip. */
function ConnectorTile({app, style}: {app: ConnectorApp; style?: StyleProp<ViewStyle>}) {
  const ground = connectorTileColor(app);
  return <View style={[styles.tile, {backgroundColor: ground}, style]}>
    <ConnectorLogo app={app} size={28}/>
    <GlassRim radius={12} ink={ground === '#FFFFFF' ? '#000000' : '#FFFFFF'}/>
  </View>;
}

/**
 * Figma 4-1 row: the app's 44 dp tile, a Body/lg name over a Body/sm line saying what Taku can do
 * with the app (the same line connected or not; the account is in the app's sheet), and the state
 * button at the end.
 */
function ConnectorRow({app, language, busy, onOpen, onPress}: {app: ConnectorApp; language: Language; busy: boolean; onOpen: () => void; onPress: () => void}) {
  const t = chatText(language);
  const caption = app.needsAttention ? t('connectorReconnect') : connectorDescription(app, language);
  const button = connectorButton(app, busy);
  const label = t(button === 'connected' ? 'connectorConnected' : button === 'authorizing' ? 'connectorAuthorizing'
    : button === 'authorize' ? 'connectorAuthorize' : 'connectorConnect');
  const attention = button === 'authorize' || button === 'authorizing';
  return <View style={styles.row}>
    <Pressable testID={`connector-row-${app.id}`} accessibilityRole="button" accessibilityLabel={app.name} onPress={onOpen}
      style={({pressed}) => [styles.rowMain, pressed && styles.pressed]}>
      <ConnectorTile app={app} style={styles.rowTile}/>
      <View style={styles.rowText}>
        <Text numberOfLines={1} style={[chatType.bodyLg(containsChinese(app.name)), styles.primary]}>{app.name}</Text>
        <Text numberOfLines={1} style={[chatType.bodySm(containsChinese(caption)), styles.tertiary]}>{caption}</Text>
      </View>
    </Pressable>
    {/* The button opens the app's sheet and, for an app that is not connected, starts its sign-in at once. */}
    <Pressable testID={`connector-${button}-${app.id}`} accessibilityRole="button"
      accessibilityLabel={`${label} ${app.name}`}
      accessibilityState={{busy}} disabled={busy} onPress={onPress} hitSlop={8}
      style={({pressed}) => [styles.button, attention ? styles.buttonAttention : button === 'connected' ? styles.buttonDisabled : styles.buttonSecondary,
        pressed && styles.pressed]}>
      {button === 'authorizing' && <Spinner color={ATTENTION_INK}/>}
      <Text numberOfLines={1} style={[chatType.bodyMdMedium(language === 'zh'),
        attention ? styles.onAttention : button === 'connected' ? styles.placeholder : styles.primary]}>{label}</Text>
    </Pressable>
  </View>;
}

/** Actions/Attention: the brand orange with a dark foreground in both themes. */
const ATTENTION_INK = '#1B1B1B';

const styles = themedStyles(() => StyleSheet.create({
  root: {flex: 1},
  content: {paddingHorizontal: 16, gap: 32},
  section: {gap: 16},
  rows: {gap: 16},
  row: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', gap: 12},
  rowMain: {flex: 1, minWidth: 0, flexDirection: 'row', alignItems: 'center', gap: 12},
  rowText: {flex: 1, minWidth: 0, height: 44, justifyContent: 'space-between'},
  // Figma 1725:4378: a tile with 12 dp corners, 44 dp in a row; its ground is the logo's own (connectorTileColor).
  tile: {borderRadius: 12, alignItems: 'center', justifyContent: 'center', overflow: 'hidden'},
  rowTile: {width: 44, height: 44},
  // Figma 1725:4321: seven square cells 12 dp apart across the page; the "+N" cell is Surface/200.
  strip: {flexDirection: 'row', gap: 12},
  stripCell: {flex: 1, aspectRatio: 1},
  fill: {flex: 1},
  moreTile: {alignItems: 'center', justifyContent: 'center', borderRadius: 12, backgroundColor: chatColors.fillControl},
  // Mobile Button 32 (design system 4090:291): 32 dp pill, 12 dp sides, 4 dp between icon and label.
  button: {height: 32, paddingHorizontal: 12, borderRadius: 9999, flexDirection: 'row', gap: 4, alignItems: 'center', justifyContent: 'center'},
  // Secondary: Fills/Control background. Attention: Actions/Attention. Disabled: Fills/Tag background.
  buttonPrimary: {backgroundColor: chatColors.pill},
  buttonSecondary: {backgroundColor: chatColors.fillControl},
  buttonAttention: {backgroundColor: chatColors.brand},
  buttonDisabled: {backgroundColor: chatColors.tagFill},
  signIn: {flexDirection: 'row', alignItems: 'center', gap: 12, padding: 12, borderRadius: 24, backgroundColor: chatColors.reactionFill},
  status: {paddingVertical: 24, textAlign: 'center', alignSelf: 'center'},
  center: {textAlign: 'center'},
  // Figma 1725:4571: 364 dp of the 412 dp frame, #202020 / 64 % glass pill.
  searchField: {position: 'absolute', left: 24, right: 24, height: 48, flexDirection: 'row', alignItems: 'center', gap: 4, paddingHorizontal: 12, paddingVertical: 8,
    borderRadius: 9999, backgroundColor: chatColors.glass},
  searchGlyph: {width: 32, height: 32, alignItems: 'center', justifyContent: 'center'},
  searchInput: {flex: 1, paddingVertical: 0},
  pressed: {opacity: 0.7},
  grow: {flex: 1},
  primary: {color: chatColors.textPrimary},
  secondary: {color: chatColors.textSecondary},
  tertiary: {color: chatColors.textTertiary},
  onStrong: {color: chatColors.pillText},
  onAttention: {color: ATTENTION_INK},
  placeholder: {color: chatColors.placeholder},
  error: {color: chatColors.textError},
}));
