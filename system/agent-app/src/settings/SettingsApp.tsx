import React, {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {ActivityIndicator, AppState, BackHandler, Platform, View} from 'react-native';
import {StatusBar} from 'expo-status-bar';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {Button, TakuText, TakuThemeProvider, space, useTakuTheme, type ToastTone} from '../design-system';
import {useChatAppearance} from '../chat/chatTheme';
import {useChatBackdrop} from '../chat/useChatBackdrop';
import {accountTextFor} from '../i18n/accounts';
import type {Language} from '../i18n';
import {settingsTextFor} from '../i18n/settings';
import {useTakuFonts} from '../theme/useTakuFonts';
import type {DeviceGateway} from '../native/deviceSettings';
import {OverlayHost, SettingsContext, ToastHost, type Gateway, type PageRef, type SettingsContextValue, type ToastAction} from './kit';
import {createCreditsRefresh, type SystemAiState} from './model';
import {HomePage} from './pages/HomePage';
import {AccountPage} from './pages/AccountPage';
import {RuntimePage} from './pages/RuntimePage';
import {GeminiPage} from './pages/GeminiPage';
import {AgentPage} from './pages/AgentPage';
import {ModelPage} from './pages/ModelPage';
import {UsagePage} from './pages/UsagePage';
import {CallsPage} from './pages/CallsPage';
import {DeveloperPage} from './pages/DeveloperPage';
import {RoutingPage} from './pages/RoutingPage';
import {GroupPage} from './pages/GroupPage';
import {BridgePage} from './pages/BridgePage';
import {AudioStatusPage, ReadingPage, TranslationPage, VoiceInputPage, VoicePage} from './pages/VoicePages';
import {KeyboardPage} from './pages/KeyboardPage';
import {AppAccessPage, AppDetailPage} from './pages/AppAccessPages';
import {WorkspacePage, WorkspacesPage} from './pages/WorkspacesPages';
import {createNativeAppPermissionsRepository} from '../model/appPermissionsRepository';
import type {AppPermissionsRepository} from '../model/appPermissions';

const pages = {
  home: HomePage, account: AccountPage, runtime: RuntimePage, gemini: GeminiPage, agent: AgentPage, model: ModelPage, usage: UsagePage,
  calls: CallsPage, developer: DeveloperPage, routing: RoutingPage, group: GroupPage, bridge: BridgePage,
  voice: VoicePage, voiceInput: VoiceInputPage, translation: TranslationPage, reading: ReadingPage, audioStatus: AudioStatusPage,
  keyboard: KeyboardPage, appAccess: AppAccessPage, appDetail: AppDetailPage, workspaces: WorkspacesPage, workspace: WorkspacePage,
} as const;

/** How often the shared system state is read while Settings is in front. */
const pollMs = 3000;
const toastMs = 3000;

export type SettingsPosition = {stack: PageRef[]; offsets: Map<number, number | 'end'>};

export interface SettingsAppProps {
  language: Language;
  call: Gateway;
  device: DeviceGateway;
  /** The App Permission Center; by default through [call]. */
  permissions?: AppPermissionsRepository;
  /** The pages open at start, home first; a deep link opens one page over Home. */
  initial: PageRef[];
  /** Back from Home, or from a page opened for another screen. */
  onExit: (from: PageRef) => boolean | void;
  /**
   * Whether Settings is the screen in front. Android Back belongs to the screen in front: with
   * another screen pushed over Settings (Developer › Skills, Connectors) Back leaves that screen
   * and Settings keeps its page.
   */
  focused?: boolean;
  /** Opens another screen of the app. */
  route: (path: string, position: SettingsPosition) => void;
  offsets?: Map<number, number | 'end'>;
  /** The web catalog: no native views, no gateway. */
  preview?: boolean;
  /** The web catalog's fixed appearance; on a device Settings follows Settings → Appearance → Theme. */
  appearance?: 'dark' | 'light';
}

/**
 * Settings (TAKU-581): Home and the pages it opens, in the app's appearance (Settings → Appearance
 * → Theme, the chat's `taku_chat_appearance`), with design-system components throughout.
 */
export function SettingsApp(props: SettingsAppProps) {
  const appearance = useChatAppearance();
  return <TakuThemeProvider appearance={props.appearance ?? appearance}><SettingsFrame {...props} /></TakuThemeProvider>;
}

function SettingsFrame({language, call, device, permissions: givenPermissions, initial, onExit, route, offsets, preview = false, focused = true}: SettingsAppProps) {
  const [fonts, fontError] = useTakuFonts();
  // The window blurs what lies behind Taku Agent (Home, Feed or another app) under the chat's tint, as on
  // the chat, Plugins, Panels and Connectors; pages leave their background clear so it shows through.
  useChatBackdrop();
  const {colors, scheme} = useTakuTheme();
  const insets = useSafeAreaInsets();
  const t = useMemo(() => settingsTextFor(language), [language]);
  const permissions = useMemo(() => givenPermissions ?? createNativeAppPermissionsRepository((action, params) => call(action, params)),
    [call, givenPermissions]);
  const accountText = useMemo(() => accountTextFor(language), [language]);
  const [stack, setStack] = useState<PageRef[]>(initial.length ? initial : [{name: 'home'}]);
  const [scrollMemory] = useState(() => new Map<number, number | 'end'>(offsets));
  const [system, setSystem] = useState<SystemAiState | null>(null);
  const [systemFailed, setSystemFailed] = useState(false);
  const [refreshCredits] = useState(createCreditsRefresh);
  const [loadingCredits, setLoadingCredits] = useState(false);
  const [toastState, setToastState] = useState<{message: string; tone: ToastTone; action?: ToastAction; id: number} | null>(null);
  const reading = useRef(false);
  const foreground = useRef(AppState.currentState !== 'background' && AppState.currentState !== 'inactive');
  const mounted = useRef(true);

  const refreshSystem = useCallback(() => {
    if (!foreground.current || reading.current) return;
    reading.current = true;
    void call<SystemAiState>('readSystemAi').then(next => {
      if (!mounted.current) return;
      setSystem(next);
      setSystemFailed(false);
    }, () => { if (mounted.current) setSystemFailed(true); }).finally(() => { reading.current = false; });
  }, [call]);

  useEffect(() => {
    mounted.current = true;
    // Polls the native system AI state (external system); state is set only once the read resolves.
    refreshSystem();
    const timer = setInterval(refreshSystem, pollMs);
    const subscription = AppState.addEventListener('change', state => {
      foreground.current = state === 'active';
      if (foreground.current) refreshSystem();
    });
    return () => { mounted.current = false; clearInterval(timer); subscription.remove(); };
  }, [refreshSystem]);

  useEffect(() => {
    if (!toastState) return;
    const timer = setTimeout(() => setToastState(null), toastState.action ? toastMs + 3000 : toastMs);
    return () => clearTimeout(timer);
  }, [toastState]);

  const top = stack[stack.length - 1];
  useEffect(() => {
    if (preview || !focused || !foreground.current || (top.name !== 'account' && top.name !== 'usage')) return;
    // Re-read the current native account after the request, even on failure (offline indicator).
    // Keep the last known balance visible while refreshing.
    void refreshCredits(system?.takuAccount, Date.now(), async () => {
      setLoadingCredits(true);
      try {
        await call('takuAccountRefresh');
      } catch {
        // The next eligible foreground poll retries without interrupting the user.
      } finally {
        if (mounted.current) {
          setLoadingCredits(false);
          refreshSystem();
        }
      }
    });
  }, [call, focused, preview, refreshCredits, refreshSystem, system, top.name]);

  const back = useCallback(() => {
    if (stack.length > 1) { setStack(stack.slice(0, -1)); return; }
    onExit(top);
  }, [onExit, stack, top]);

  useEffect(() => {
    if (Platform.OS === 'web' || !focused) return;
    const subscription = BackHandler.addEventListener('hardwareBackPress', () => { back(); return true; });
    return () => subscription.remove();
  }, [back, focused]);

  const value = useMemo<SettingsContextValue>(() => ({
    language, t, accountText, call, device, permissions, system, systemFailed, refreshSystem, loadingCredits, preview, back,
    route: path => route(path, {stack, offsets: new Map(scrollMemory)}),
    depth: stack.length - 1, scrollMemory,
    push: page => setStack(current => {
      // A page opened afresh starts at its top.
      for (const depth of [...scrollMemory.keys()]) if (depth >= current.length) scrollMemory.delete(depth);
      return [...current, page];
    }),
    toast: (message, tone = 'success', action) => setToastState({message, tone, action, id: Date.now()}),
  }), [accountText, back, call, device, language, loadingCredits, permissions, preview, refreshSystem, route, scrollMemory, stack, system, systemFailed, t]);

  const Current = pages[top.name] ?? HomePage;
  const ready = (fonts || fontError) && (system || systemFailed);
  return <SettingsContext.Provider value={value}>
    <StatusBar style={scheme === 'dark' ? 'light' : 'dark'} />
    {ready && system ? <OverlayHost key={`${stack.length}:${top.name}:${JSON.stringify(top.params ?? {})}`}><Current params={top.params ?? {}} /></OverlayHost>
      : <View style={{flex: 1, backgroundColor: preview ? colors.backgrounds.primary : 'transparent', alignItems: 'center', justifyContent: 'center',
        gap: space.regular, padding: space.section, paddingTop: insets.top}}>
        {!ready ? <><ActivityIndicator color={colors.labels.secondary} /><TakuText variant="body/16-24" color="secondary">{t('loading')}</TakuText></>
          : <>
            <TakuText variant="label/16-tall">{t('unavailableTitle')}</TakuText>
            <TakuText variant="body/16-24" color="secondary">{t('unavailableBody')}</TakuText>
            <Button label={t('retry')} hierarchy="secondary" onPress={() => { setSystemFailed(false); refreshSystem(); }} />
            <Button label={t('back')} hierarchy="tertiary" onPress={() => onExit(top)} />
          </>}
      </View>}
    <ToastHost toast={toastState} />
  </SettingsContext.Provider>;
}
