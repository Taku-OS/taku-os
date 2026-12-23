import React, {lazy, Suspense, useEffect, useState} from 'react';
import {ActivityIndicator, Platform, StyleSheet, Text, View} from 'react-native';
import {Redirect, useLocalSearchParams} from 'expo-router';
import ComponentGallery from '../gallery/ComponentGallery';
import {FeedShot} from '../gallery/FeedGallery';
import {PanelShot, PresetShot} from '../gallery/PresetGallery';
import {isPermissionMode} from '../model/appPermissions';
import {createFixturePermissionsRepository} from '../model/appPermissionsFixture';
import {ProactiveChatShot, ProactivePanelShot} from '../gallery/ProactiveShots';
import {DesignSystemShot} from '../gallery/DesignSystemGallery';
import {SettingsApp} from '../settings/SettingsApp';
import {createDeviceFixture, createSettingsFixture} from '../settings/fixture';
import type {PageName, PageRef} from '../settings/kit';
import {ConnectorsScreen} from '../connectors/ConnectorsScreen';
import {createFixtureConnectorGateway, type FixtureConnectorVariant} from '../connectors/fixtureGateway';
import {AgentGatewayError} from '../native/agent';
import {languageFor} from '../i18n';
import {colors, typography} from '../theme';
import {useTakuFonts} from '../theme/useTakuFonts';

/**
 * The touch probe's shot (tests/confirm-touch-device) is in development builds only: Metro folds
 * __DEV__ to false in a release bundle and drops this import with the branch.
 */
const ConfirmTouchShot = __DEV__ ? lazy(() => import('../gallery/ConfirmTouchShot')) : null;

export default function ComponentsPage() {
  const nativeParams = useLocalSearchParams<{presets?: string; only?: string; panel?: string; design?: string; confirm?: string}>();
  const [fonts, fontError] = useTakuFonts();
  const [assetBase] = useState(() => Platform.OS === 'web' ? window.location.origin : '');
  useEffect(() => {
    if (Platform.OS === 'web') document.title = 'Taku · Component catalog';
  }, []);
  // On a device only the preset, panel and design-system shots open, and in a development build the
  // touch probe's; anything else goes back to the chat.
  if (Platform.OS !== 'web' && nativeParams.presets === undefined && nativeParams.panel === undefined && nativeParams.design === undefined
    && !(ConfirmTouchShot && nativeParams.confirm !== undefined)) {
    return <Redirect href="/"/>;
  }
  if (fontError) return <View style={styles.loading}><Text style={typography('body', true)}>Component fonts failed to load: {fontError.message}</Text></View>;
  if (!fonts || (Platform.OS === 'web' && !assetBase)) return <View style={styles.loading}><ActivityIndicator color={colors.ink}/><Text style={typography('body', true)}>Loading component catalog…</Text></View>;
  const params = Platform.OS === 'web' ? new URLSearchParams(window.location.search) : new URLSearchParams(
    Object.entries(nativeParams).filter((entry): entry is [string, string] => typeof entry[1] === 'string'),
  );
  // `?design=light|dark`: the shared design system's components in one appearance.
  const design = params.get('design');
  if (design !== null) return <DesignSystemShot appearance={design === 'dark' ? 'dark' : 'light'}/>;
  // `?confirm=bill|batch` (development builds): a broker card in a real list, for the touch probe.
  const confirm = params.get('confirm');
  if (ConfirmTouchShot && confirm !== null) {
    const variant = confirm === 'batch' ? 'batch' : 'bill';
    return <Suspense fallback={<View style={styles.loading}><ActivityIndicator color={colors.ink}/></View>}>
      <ConfirmTouchShot key={variant} variant={variant}/>
    </Suspense>;
  }
  const feedShot = params.get('feed');
  if (feedShot) return <FeedShot assetBase={assetBase} cardId={feedShot}/>;
  // `?presets=dark|light` (`&only=<preset>`): every preset card in one theme.
  if (params.get('panel') !== null) return <PanelShot assetBase={assetBase} variant={params.get('panel') ?? 'kyoto'}/>;
  const presets = params.get('presets');
  if (presets !== null) return <PresetShot assetBase={assetBase} theme={presets === 'light' ? 'light' : 'dark'} only={params.get('only')}/>;
  const permissions = params.get('permissions');
  if (permissions !== null) return <PermissionsShot mode={permissions}/>;
  // `?proactive=panel|empty|error|<source>|chat` (`&sample=zh` for Chinese sample content): Proactivity on its sample bus.
  const proactive = params.get('proactive');
  if (proactive !== null) {
    const sample = params.get('sample') === 'zh' ? 'zh' : 'en';
    return proactive === 'chat' ? <ProactiveChatShot language={sample} interface={languageFor(navigator.language)}/>
      : <ProactivePanelShot variant={/^[a-z][a-z0-9_.-]{1,63}$/.test(proactive) ? proactive : 'panel'} language={sample}/>;
  }
  // `?settings=<page>[&id=<runtime or group>][&variant=signed-out|taku-off|claude|empty][&theme=light]`: Settings on its fixture.
  const settings = params.get('settings');
  if (settings !== null) return <SettingsShot page={settings} id={params.get('id') ?? ''} variant={params.get('variant') ?? ''}
    theme={params.get('theme') === 'light' ? 'light' : 'dark'}/>;
  const connectors = params.get('connectors');
  if (connectors !== null) return <ConnectorsShot variant={connectors} sheet={params.get('sheet') ?? ''} fail={params.get('fail') ?? ''}/>;
  return <ComponentGallery assetBase={assetBase}/>;
}

/**
 * `?connectors=connected|single|many|signed-out|new|unavailable[&sheet=<app id>][&fail=connect|permit|reminders]`: the Connector page on a deterministic
 * fixture (never on-device), optionally with one app's sheet open, and with connecting, saving a permission or the reminders switch failing as it does offline.
 */
function ConnectorsShot({variant, sheet, fail}: {variant: string; sheet: string; fail: string}) {
  const [gateway] = useState(() => {
    const offline = () => new AgentGatewayError('offline', 'OFFLINE');
    const known: readonly FixtureConnectorVariant[] = ['single', 'many', 'signed-out', 'new', 'unavailable'];
    return createFixtureConnectorGateway(known.find(name => name === variant) ?? 'connected',
      fail === 'connect' ? {connect: offline} : fail === 'permit' ? {permit: offline} : fail === 'reminders' ? {reminders: offline} : {});
  });
  // On a device the page sits on the chat's blurred window; the catalog stands in its dark fallback.
  // `connected` also shows Discord as it is while its sign-in is being opened, so all four buttons are on one page.
  return <View style={styles.dark}><ConnectorsScreen gateway={gateway} authorizing={variant === 'connected' ? 'discord' : ''} sheet={sheet}/></View>;
}

function SettingsShot({page, id, variant, theme}: {page: string; id: string; variant: string; theme: 'dark' | 'light'}) {
  const [call] = useState(() => createSettingsFixture(variant));
  const [device] = useState(createDeviceFixture);
  const name = (['home', 'account', 'runtime', 'gemini', 'agent', 'model', 'usage', 'calls', 'developer', 'routing', 'group', 'bridge',
    'voice', 'voiceInput', 'translation', 'reading', 'audioStatus', 'keyboard', 'appAccess', 'appDetail', 'workspaces', 'workspace'] as const).find(item => item === page) as PageName | undefined;
  const initial: PageRef[] = name && name !== 'home' ? [{name: 'home'}, {name, params: id ? {id, page: id, package: id} : {}}] : [{name: 'home'}];
  return <SettingsApp language={languageFor(navigator.language)} call={call} device={device} initial={initial} onExit={() => undefined} route={() => undefined}
    preview appearance={theme}/>;
}

/** `?permissions=deny|manual|auto|yolo`: the App permissions screen on the deterministic fixture (never on-device). */
function PermissionsShot({mode}: {mode: string}) {
  const [repository] = useState(() => createFixturePermissionsRepository({mode: isPermissionMode(mode) ? mode : 'deny'}));
  const [call] = useState(() => createSettingsFixture(''));
  const [device] = useState(createDeviceFixture);
  return <SettingsApp language={languageFor(navigator.language)} call={call} device={device} permissions={repository} initial={[{name: 'appAccess'}]}
    onExit={() => undefined} route={() => undefined} preview appearance="light"/>;
}

const styles = StyleSheet.create({dark: {flex: 1, backgroundColor: '#121212'}, loading: {flex: 1, alignItems: 'center', justifyContent: 'center', gap: 16, backgroundColor: colors.page}});
