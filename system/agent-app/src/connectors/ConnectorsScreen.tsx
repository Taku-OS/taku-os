/**
 * Connector page (Figma 4-1, node 1725:4288, titled Connector): the connected apps first, then the
 * remaining apps by category, and the search field pinned at the bottom. Each row ends in its
 * connection state instead of the plugin list's + and More: Connect, Authorize (the user started
 * signing in but has not finished, or must sign in again) or Connected (tap to disconnect).
 */
import React, {useEffect, useState} from 'react';
import {ActivityIndicator, BackHandler, Linking, Pressable, ScrollView, StyleSheet, Text, TextInput, View} from 'react-native';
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
import {SectionTitle} from '../plugins/PluginUi';
import {ConnectorLogo} from './ConnectorLogo';
import {connectedApps, connectorDescription, connectorErrorKey, connectorSections, connectorServiceKey, type ConnectorApp} from './model';
import {connectorErrorCode, connectorGateway, useConnectors, type ConnectorGateway} from './repository';

type Language = 'en' | 'zh';

/** [gateway] is the device's connectors; the component catalog passes a fixture. */
export function ConnectorsScreen({gateway = connectorGateway}: {gateway?: ConnectorGateway}) {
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
  const [busyId, setBusyId] = useState('');
  // `taku-agent://connectors?status=failed`: the browser came back from a sign-in that did not finish.
  const returned = useLocalSearchParams<{status?: string}>().status === 'failed';
  const [notice, setNotice] = useState('');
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
  const openAccount = () => router.push('/system-ai');
  /** Connect and Authorize: start (or resume) the sign-in and open its page in the browser. */
  const connect = async (app: ConnectorApp) => {
    if (busyId) return;
    if (!connectors.signedIn) { openAccount(); return; }
    setBusyId(app.id); setNotice(''); setDismissedReturn(true);
    try {
      const result = await gateway.connect(app.id);
      if (result.authorizeUrl) await Linking.openURL(result.authorizeUrl);
    } catch (error) {
      // Anything that is not a gateway failure is the page failing to open: no browser.
      setNotice(error instanceof AgentGatewayError ? t(connectorErrorKey(error.code)) : t('connectorBrowser'));
    } finally {
      setBusyId('');
      void connectors.refresh();
    }
  };
  const disconnect = async (app: ConnectorApp) => {
    setDialogBusy(true); setDialogError('');
    try {
      await gateway.disconnect(app.id);
      setDisconnecting(null);
    } catch (error) {
      setDialogError(t(connectorErrorKey(connectorErrorCode(error))));
    } finally {
      setDialogBusy(false);
      void connectors.refresh();
    }
  };
  // A failed action, or a sign-in that came back unfinished; it sits above the list, in the page's flow.
  const message = notice || (returned && !dismissedReturn ? t('connectorAuthorizeFailed') : '');
  const connected = connectedApps(connectors.apps, query, language);
  const sections = connectorSections(connectors.apps, query, language);
  const headerBottom = insets.top + 64;
  // Figma 4-1 Bottom: the 48 dp search field 16 dp above the gesture bar (or the keyboard).
  const searchBottom = Math.max(insets.bottom, imeBottom) + 16;
  const searchTop = height - searchBottom - 48;
  const row = (app: ConnectorApp) => <ConnectorRow key={app.id} app={app} language={language} busy={busyId === app.id}
    onPress={() => { if (app.state === 'connected') { setDialogError(''); setDisconnecting(app); } else void connect(app); }}/>;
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
          <View style={[styles.button, styles.buttonStrong]}>
            <Text style={[chatType.bodyMdMedium(language === 'zh'), styles.onStrong]}>{t('connectorSignInAction')}</Text>
          </View>
        </Pressable>}
        {!connectors.loading && !!connectors.serviceCode && <Pressable testID="connectors-unavailable" accessibilityRole="button"
          onPress={() => { void connectors.refresh(); }} style={({pressed}) => [styles.signIn, pressed && styles.pressed]}>
          <Text accessibilityLiveRegion="polite" style={[chatType.bodyMd(language === 'zh'), styles.secondary, styles.grow]}>
            {t(connectorServiceKey(connectors.serviceCode, connectors.statesKnown))}
          </Text>
          <View style={[styles.button, styles.buttonPlain]}>
            <Text style={[chatType.bodyMdMedium(language === 'zh'), styles.primary]}>{t('connectorRetry')}</Text>
          </View>
        </Pressable>}
        {connected.length > 0 && <View style={styles.section}>
          <SectionTitle title={t('connectedCountTitle').replace('{n}', String(connected.length))} language={language}/>
          <View style={styles.rows}>{connected.map(row)}</View>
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
    {disconnecting && <DeleteDialog title={t('disconnectTitle')} name={disconnecting.name} body={t('disconnectBody')} language={language}
      busy={dialogBusy} error={dialogError} confirmLabel={t('disconnect')} onCancel={() => setDisconnecting(null)}
      onConfirm={() => { void disconnect(disconnecting); }}/>}
  </View>;
}

/**
 * Figma 4-1 row: 44 dp tile with the app's logo, Body/lg name over a Body/sm line (the connected
 * account when there is one), and the connection-state button at the end.
 */
function ConnectorRow({app, language, busy, onPress}: {app: ConnectorApp; language: Language; busy: boolean; onPress: () => void}) {
  const t = chatText(language);
  const caption = app.state === 'connected' && app.accountLabel ? app.accountLabel
    : app.needsAttention ? t('connectorReconnect') : connectorDescription(app, language);
  const label = t(app.state === 'connected' ? 'connectorConnected' : app.state === 'authorizing' ? 'connectorAuthorize' : 'connectorConnect');
  return <View style={styles.row}>
    <View style={styles.rowMain}>
      <View style={styles.tile}><ConnectorLogo app={app}/></View>
      <View style={styles.rowText}>
        <Text numberOfLines={1} style={[chatType.bodyLg(containsChinese(app.name)), styles.primary]}>{app.name}</Text>
        <Text numberOfLines={1} style={[chatType.bodySm(containsChinese(caption)), styles.tertiary]}>{caption}</Text>
      </View>
    </View>
    <Pressable testID={`connector-${app.state}-${app.id}`} accessibilityRole="button" accessibilityLabel={`${label} ${app.name}`}
      accessibilityState={{busy}} disabled={busy} onPress={onPress} hitSlop={8}
      style={({pressed}) => [styles.button, app.state === 'authorizing' ? styles.buttonStrong : app.state === 'connected' ? styles.buttonQuiet : styles.buttonPlain,
        pressed && styles.pressed]}>
      {busy ? <ActivityIndicator size="small" color={app.state === 'authorizing' ? chatColors.pillText : chatColors.textSecondary}/>
        : <Text numberOfLines={1} style={[chatType.bodyMdMedium(language === 'zh'),
          app.state === 'authorizing' ? styles.onStrong : app.state === 'connected' ? styles.tertiary : styles.primary]}>{label}</Text>}
    </Pressable>
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  root: {flex: 1},
  content: {paddingHorizontal: 16, gap: 32},
  section: {gap: 16},
  rows: {gap: 16},
  row: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', gap: 12},
  rowMain: {flex: 1, minWidth: 0, flexDirection: 'row', alignItems: 'center', gap: 12},
  rowText: {flex: 1, minWidth: 0, height: 44, justifyContent: 'space-between'},
  // Figma 1725:4378: 44 dp Surface/opacity-08 tile, 12 dp corners, a 24 dp logo.
  tile: {width: 44, height: 44, borderRadius: 12, alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.fillControl, overflow: 'hidden'},
  // The state button: a 32 dp pill wide enough for the longest label, so rows line up.
  button: {minWidth: 92, height: 32, paddingHorizontal: 14, borderRadius: 9999, alignItems: 'center', justifyContent: 'center'},
  buttonPlain: {backgroundColor: chatColors.fillControl},
  buttonStrong: {backgroundColor: chatColors.pill},
  buttonQuiet: {borderWidth: 1, borderColor: chatColors.hairline},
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
  error: {color: chatColors.textError},
}));
