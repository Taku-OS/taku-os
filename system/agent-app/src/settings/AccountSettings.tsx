import React, {useCallback, useEffect, useRef, useState} from 'react';
import {AppState, Linking, View} from 'react-native';
import * as Clipboard from 'expo-clipboard';
import {ListGroup, ListRow, SkeletonRow, SmoothSurface, TakuText, TextField, radius, space, useTakuTheme} from '../design-system';
import {holdSecureScreen} from '../native/agent';
import {agyView, type AgyStatus} from '../model/agyGemini';
import {accountFailure} from './accountErrors';
import {confirm, InlineDialog, Note, SecretDialog, useOverlay, useSettings} from './kit';
import {officialPage, planName, preferredName} from './model';
import {createReadQueue, type ReadQueue} from './readQueue';

/** `accounts/read`: `code` and `url` are present only while a sign-in is pending. */
type AccountStatus = {connected: boolean; phase: string; kind: string; plan: string; code: string; url: string};
type SavedKey = {id: string; ref: string; name: string; masked: string; provider: string};
type SavedKeys = {keys?: SavedKey[]};

/** Phases in which the runtime is working through a sign-in and its state changes by the second. */
const signInPhases = ['starting', 'pending', 'verifying'];
const idlePollMs = 15_000;
const officialHosts = ['auth.openai.com', 'chatgpt.com'];

/**
 * A one-time code to type on another page, large and spaced. The code is kept out of screenshots
 * while it shows ([holdSecureScreen]).
 */
export function SignInCode({code, label}: {code: string; label: string}) {
  const {colors} = useTakuTheme();
  useEffect(() => holdSecureScreen(), []);
  return <SmoothSurface fill={colors.fills.controlBackground} radius={radius.compactCards}
    style={{paddingVertical: space.standard, paddingHorizontal: space.standard, alignItems: 'center', gap: space.tight, marginVertical: space.small}}>
    <TakuText variant="caption/12-compact" color="secondary">{label}</TakuText>
    <TakuText variant="title/24-compact" selectable accessibilityLabel={`${label} ${code.split('').join(' ')}`} style={{letterSpacing: 3}}>{code}</TakuText>
  </SmoothSurface>;
}

/** Follows an account read: closely while [following] says a sign-in runs, otherwise now and then. */
function usePolledRead<T>(read: () => Promise<T>, following: (value: T) => boolean) {
  const [value, setValue] = useState<T | null>(null);
  const [unavailable, setUnavailable] = useState(false);
  const reading = useRef(false);
  const latest = useRef<T | null>(null);
  const lastRead = useRef(0);
  const mounted = useRef(true);
  const show = useCallback((next: T) => {
    if (!mounted.current) return;
    latest.current = next;
    setValue(next);
    setUnavailable(false);
  }, []);
  useEffect(() => {
    mounted.current = true;
    let foreground = AppState.currentState === 'active';
    const tick = (now = false) => {
      if (!foreground || reading.current) return;
      const follow = latest.current !== null && following(latest.current);
      if (!now && !follow && Date.now() - lastRead.current < idlePollMs) return;
      lastRead.current = Date.now();
      reading.current = true;
      void read().then(show, () => { if (mounted.current) setUnavailable(true); }).finally(() => { reading.current = false; });
    };
    tick(true);
    const timer = setInterval(() => tick(), 1000);
    const subscription = AppState.addEventListener('change', state => {
      foreground = state === 'active';
      if (foreground) tick(true);
    });
    return () => { mounted.current = false; clearInterval(timer); subscription.remove(); };
  }, [following, read, show]);
  return {value, unavailable, show};
}

const chatGptFollowing = (status: AccountStatus) => signInPhases.includes(status.phase);

/**
 * ChatGPT sign-in for Codex: device code or browser authorization, cancel, and connection status.
 * The runtime owns the login; this view only starts it and shows the state the runtime reports.
 */
export function ChatGptAccount({onChanged}: {onChanged?: () => void}) {
  const {accountText: t, t: settingsText, call, toast} = useSettings();
  const read = useCallback(() => call<AccountStatus>('accounts/read'), [call]);
  const {value: status, unavailable, show} = usePolledRead(read, chatGptFollowing);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const connected = useRef<boolean | null>(null);
  useEffect(() => {
    if (!status) return;
    if (connected.current !== null && connected.current !== status.connected) onChanged?.();
    connected.current = status.connected;
  }, [onChanged, status]);

  const command = (action: 'accounts/refresh' | 'accounts/login' | 'accounts/cancel', params: Record<string, unknown> = {}) => {
    if (busy) return;
    setBusy(true);
    setError('');
    void call<AccountStatus>(action, params).then(show, problem => setError(accountFailure(problem, t))).finally(() => setBusy(false));
  };
  const challenge = status && status.phase === 'pending' ? status : null;
  const page = challenge ? officialPage(challenge.url, officialHosts) : null;
  const copy = (value: string, done: 'codeCopied' | 'linkCopied') => void Clipboard.setStringAsync(value).then(() => toast(t(done)), () => undefined);
  const open = () => {
    if (!page) { setError(t('pageUnavailable')); return; }
    void Linking.openURL(page).catch(() => setError(t('browserRequired')));
  };

  const summary = !status ? '' : status.connected
    ? status.kind === 'magpie' ? t('phaseMagpie') : status.plan ? t('phaseConnectedPlan', {plan: planName(status.plan)}) : t('phaseConnected')
    : status.phase === 'starting' ? t('phaseStarting')
      : challenge ? t('phasePending')
        : status.phase === 'verifying' ? t('phaseVerifying')
          : status.phase === 'failed' ? t('phaseFailed') : t('phaseDisconnected');
  const idle = !!status && !status.connected && !challenge && status.phase !== 'starting' && status.phase !== 'verifying';

  return <View style={{gap: space.small}}>
    <ListGroup title={t('chatGptTitle')}>
      {!status ? (unavailable ? <ListRow type="info" label={t('statusUnavailable')} /> : <SkeletonRow note />) : <ListRow type="info" label="ChatGPT" note={summary}
        noteTone={status.phase === 'failed' ? 'destructive' : 'secondary'}
        status={status.connected ? {tone: 'active', label: settingsText('runtimeSignedIn')} : undefined} />}
      {challenge?.code ? <View><SignInCode code={challenge.code} label={t('deviceCode')} /></View> : null}
      {challenge?.code ? <ListRow type="action" label={t('copyCode')} disabled={busy} onPress={() => copy(challenge.code, 'codeCopied')} /> : null}
      {challenge ? <ListRow type="external" label={t('openPage')} disabled={busy} onPress={open} /> : null}
      {challenge && page ? <ListRow type="action" label={t('copyLink')} disabled={busy} onPress={() => copy(page, 'linkCopied')} /> : null}
      {challenge ? <ListRow type="destructive" label={t('cancelSignIn')} disabled={busy} onPress={() => command('accounts/cancel')} /> : null}
      {idle ? <ListRow type="action" label={t('signInDeviceCode')} disabled={busy} onPress={() => command('accounts/login', {type: 'chatgptDeviceCode'})} /> : null}
      {idle ? <ListRow type="external" label={t('signInBrowser')} disabled={busy} onPress={() => command('accounts/login', {type: 'chatgpt'})} /> : null}
      {status ? <ListRow type="action" label={t('refreshStatus')} disabled={busy} onPress={() => command('accounts/refresh')} /> : null}
    </ListGroup>
    {error ? <Note tone="destructive">{error}</Note> : null}
  </View>;
}

/**
 * Saved OpenRouter keys: add, replace and delete. The key is typed into a native field and goes
 * straight to the system gateway; only masked summaries are ever read back.
 */
export function OpenRouterKeys({onChanged}: {onChanged?: () => void}) {
  const {accountText: t, t: settingsText, call, toast} = useSettings();
  const overlay = useOverlay();
  const [keys, setKeys] = useState<SavedKey[] | null>(null);
  const [unavailable, setUnavailable] = useState(false);
  const show = useCallback((view: SavedKeys) => setKeys((view.keys ?? []).filter(key => key.provider === 'openrouter')), []);
  const read = useCallback(async () => show(await call<SavedKeys>('accounts/keys')), [call, show]);
  useEffect(() => {
    let alive = true;
    void call<SavedKeys>('accounts/keys').then(view => { if (alive) show(view); }, () => { if (alive) setUnavailable(true); });
    return () => { alive = false; };
  }, [call, show]);

  // A saved key opens the same dialog to replace it, with Delete under the field.
  const edit = (existing: SavedKey | null) => overlay.present(<SecretDialog
    title={t(existing ? 'replaceKeyTitle' : 'addKeyTitle')} message={existing ? `${existing.name} · ${existing.masked}` : undefined}
    placeholder={t('keyField')} confirmLabel={settingsText('save')} errorText={problem => accountFailure(problem, t)}
    footer={existing ? <ListRow type="destructive" label={settingsText('deleteKey')} onPress={() => { overlay.dismiss(); remove(existing); }} /> : undefined}
    onSubmit={async field => {
      const view = await field.submit<SavedKeys>('accounts/saveKey', existing ? {id: existing.id, ref: existing.ref} : {});
      if (view.keys) show(view); else await read();
      toast(t('keySaved'));
      onChanged?.();
    }} />);
  const remove = (key: SavedKey) => confirm(overlay, settingsText, {
    title: t('removeKeyTitle'), message: key.masked, confirmLabel: t('remove'), destructive: true,
    onConfirm: () => void call<SavedKeys>('accounts/removeKey', {id: key.id, ref: key.ref}).then(async view => {
      if (view.keys) show(view); else await read();
      toast(t('keyRemoved'));
      onChanged?.();
    }, problem => toast(accountFailure(problem, t), 'error')),
  });

  return <ListGroup title={t('keysTitle')}>
    {keys === null ? (unavailable ? <ListRow type="info" label={t('errorGeneric')} /> : <SkeletonRow />) : null}
    {keys?.map(key => <ListRow key={`${key.id}:${key.ref}`} type="nav" label={key.name} value={key.masked} onPress={() => edit(key)} />)}
    <ListRow type="action" label={t('addKey')} disabled={keys === null} onPress={() => edit(null)} />
  </ListGroup>;
}

const agyFollowing = (status: AgyStatus) => agyView(status).signingIn || status.checking;

/**
 * Gemini through Magpie's agy provider: Google sign-in (agy prints the page; the code Google shows
 * goes back through a native field and never reaches JavaScript) and the switch of the main
 * assistant to Gemini. Codex keeps running the assistant; only its model service changes.
 */
export function AgyGeminiAccount({onChanged}: {onChanged?: () => void}) {
  const {accountText: t, t: settingsText, call, toast} = useSettings();
  const overlay = useOverlay();
  const read = useCallback(() => call<AgyStatus>('accounts/agyRead'), [call]);
  const {value: status, unavailable, show} = usePolledRead(read, agyFollowing);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const view = status ? agyView(status) : null;
  // Google's page and the code it shows must not reach screenshots or the recents preview.
  const signingIn = !!view?.signingIn;
  useEffect(() => (signingIn ? holdSecureScreen() : undefined), [signingIn]);

  const command = (action: 'accounts/agyRefresh' | 'accounts/agySignIn' | 'accounts/agyCancel') => {
    if (busy) return;
    setBusy(true);
    setError('');
    void call<AgyStatus>(action).then(show, problem => setError(accountFailure(problem, t))).finally(() => setBusy(false));
  };
  const open = () => {
    if (!view?.page) { setError(t('pageUnavailable')); return; }
    void Linking.openURL(view.page).catch(() => setError(t('browserRequired')));
  };
  const enterCode = () => overlay.present(<SecretDialog title={t('agyCodeField')} placeholder={t('agyCodeField')} revealed
    confirmLabel={t('agySubmitCode')} errorText={problem => accountFailure(problem, t)}
    onSubmit={async field => { show(await field.submit<AgyStatus>('accounts/agyCode')); }} />);
  const use = () => {
    if (!view || busy) return;
    setBusy(true);
    setError('');
    void call<AgyStatus>('accounts/agyUse', {model: view.model}).then(next => {
      show(next);
      toast(t('agyUsed'));
      onChanged?.();
    }, problem => setError(accountFailure(problem, t))).finally(() => setBusy(false));
  };

  return <View style={{gap: space.small}}>
    <ListGroup title={t('agyTitle')}>
      {!view ? (unavailable ? <ListRow type="info" label={t('statusUnavailable')} /> : <SkeletonRow note />)
        : <ListRow type="info" label="Gemini" note={t(view.summary, {plan: view.plan})}
          status={view.active ? {tone: 'active', label: settingsText('on')} : undefined} />}
      {view?.restingUntil ? <ListRow type="info" label={t('agyResting', {until: new Date(view.restingUntil).toLocaleString()})} /> : null}
      {view?.awaitingCode ? <ListRow type="external" label={t('agyOpenPage')} disabled={busy} onPress={open} /> : null}
      {view?.awaitingCode ? <ListRow type="action" label={t('agySubmitCode')} disabled={busy} onPress={enterCode} /> : null}
      {view?.signingIn ? <ListRow type="destructive" label={t('cancelSignIn')} disabled={busy} onPress={() => command('accounts/agyCancel')} /> : null}
      {view?.canSignIn ? <ListRow type="action" label={t('agySignIn')} disabled={busy} onPress={() => command('accounts/agySignIn')} /> : null}
      {view?.canUse ? <ListRow type="action" label={t('agyUse')} disabled={busy} onPress={use} /> : null}
      {view ? <ListRow type="action" label={t('refreshStatus')} disabled={busy} onPress={() => command('accounts/agyRefresh')} /> : null}
    </ListGroup>
    {error ? <Note tone="destructive">{error}</Note> : <Note>{t('agyIntro')}</Note>}
  </View>;
}

type AudioKeysSnapshot = {fal: {configured: boolean; masked: string | null; error: string | null};
  live: {gemini: {configured: boolean; masked: string | null; error: string | null}; moss: {configured: boolean; masked: string | null; error: string | null}}};

/**
 * Taku Audio's provider keys (fal, the Gemini API key for Gemini Live, MOSS), saved straight from
 * the native field to Taku Audio's settings owner. Only masked summaries are read back.
 */
export function AudioKeys() {
  const {t, device, toast} = useSettings();
  const overlay = useOverlay();
  const [snapshot, setSnapshot] = useState<AudioKeysSnapshot | null>(null);
  const [unavailable, setUnavailable] = useState(false);
  useEffect(() => {
    let alive = true;
    void device.audio<AudioKeysSnapshot>({action: 'read'}).then(next => { if (alive) setSnapshot(next); }, () => { if (alive) setUnavailable(true); });
    return () => { alive = false; };
  }, [device]);
  const keys = snapshot ? [
    {id: 'fal', name: t('falKey'), note: t('falKeyNote'), key: snapshot.fal, save: 'saveFalKey', remove: 'removeFalKey'},
    {id: 'gemini', name: t('geminiKey'), note: t('geminiKeyNote'), key: snapshot.live.gemini, save: 'saveLiveKey', remove: 'removeLiveKey'},
    {id: 'moss', name: t('mossKey'), note: t('mossKeyNote'), key: snapshot.live.moss, save: 'saveMossKey', remove: 'removeMossKey'},
  ] as const : [];
  const remove = (entry: (typeof keys)[number]) => confirm(overlay, t, {
    title: t('deleteKeyTitle'), message: t('deleteKeyBody', {name: entry.name}), confirmLabel: t('deleteKey'), destructive: true,
    onConfirm: () => void device.audio<AudioKeysSnapshot>({action: entry.remove}).then(next => { setSnapshot(next); toast(t('keyDeleted')); },
      () => toast(t('updateFailed'), 'error')),
  });
  const edit = (entry: (typeof keys)[number]) => overlay.present(<SecretDialog title={t('keyActions', {name: entry.name})}
    message={entry.key.masked ?? undefined} placeholder={t('keyFieldPlaceholder')} confirmLabel={t('save')}
    footer={entry.key.configured || entry.key.error ? <ListRow type="destructive" label={t('deleteKey')} onPress={() => { overlay.dismiss(); remove(entry); }} /> : undefined}
    onSubmit={async (_field, fieldId) => {
      setSnapshot(await device.audioKey<AudioKeysSnapshot>(fieldId, entry.save));
      toast(t('keySaved'));
    }} />);
  return <ListGroup title={t('voice')}>
    {!snapshot ? (unavailable ? <ListRow type="info" label={t('featureUnavailable')} /> : <SkeletonRow />) : null}
    {keys.map(entry => <ListRow key={entry.id} label={entry.name} note={entry.key.error ? t('keyUnreadable') : entry.note}
      noteTone={entry.key.error ? 'destructive' : 'secondary'} value={entry.key.masked ?? (entry.key.configured ? '••••' : t('addKey'))}
      onPress={() => edit(entry)} />)}
  </ListGroup>;
}

/** What to call you: the name Memory and Taku Home use, read and saved through Memory itself. */
export function ProfileName() {
  const {t, device, toast} = useSettings();
  const overlay = useOverlay();
  const [name, setName] = useState<string | null>(null);
  const [unavailable, setUnavailable] = useState(false);
  const reads = useRef<ReadQueue | null>(null);
  useEffect(() => {
    // Onboarding and Memory can change the name while this page is in the background.
    const queue = createReadQueue(() => device.memoryName<{userName?: string}>({}), result => {
      if ('value' in result) {
        setName(preferredName(result.value.userName));
        setUnavailable(false);
      } else setUnavailable(true);
    });
    reads.current = queue;
    void queue.read();
    const subscription = AppState.addEventListener('change', state => {
      if (state === 'active') void queue.read();
    });
    return () => { subscription.remove(); queue.invalidate(); reads.current = null; };
  }, [device]);
  if (unavailable && name === null) return null;
  const edit = () => overlay.present(<NameDialog initial={name ?? ''} onSave={async next => {
    const saved = await device.memoryName<{userName?: string}>({userName: next});
    reads.current?.invalidate();
    setName(preferredName(saved.userName ?? next));
    toast(t('updated'));
  }} />);
  return <ListGroup title={t('groupProfile')}>
    {name === null ? <SkeletonRow /> : <ListRow label={t('callYou')} value={name || t('notSet')} onPress={edit} />}
  </ListGroup>;
}

function NameDialog({initial, onSave}: {initial: string; onSave: (name: string) => Promise<void>}) {
  const {t} = useSettings();
  const overlay = useOverlay();
  const [value, setValue] = useState(initial);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const save = () => {
    const next = value.trim();
    if (!next || next.length > 20) { setError(t('callYouInvalid')); return; }
    setBusy(true);
    void onSave(next).then(overlay.dismiss, () => { setBusy(false); setError(t('updateFailed')); });
  };
  return <InlineDialog title={t('callYou')} confirmLabel={t('save')} cancelLabel={t('cancel')} busy={busy} onCancel={overlay.dismiss} onConfirm={save}>
    <TextField value={value} onChangeText={next => { setValue(next); setError(''); }} autoFocus maxLength={20} returnKeyType="done"
      onSubmitEditing={save} error={error || undefined} />
  </InlineDialog>;
}
