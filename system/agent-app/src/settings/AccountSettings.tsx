import React, {useCallback, useEffect, useRef, useState} from 'react';
import {AppState, Linking, View} from 'react-native';
import {ListGroup, ListRow, SkeletonRow, TextField, space} from '../design-system';
import {holdSecureScreen} from '../native/agent';
import {agyView, type AgyStatus} from '../model/agyGemini';
import {accountFailure} from './accountErrors';
import {DialogField, HIDDEN_KEY, InlineDialog, Note, SavedKeyDialog, SecretDialog, useOverlay, useSettings, type DialogFailure} from './kit';
import {officialPage, planName, preferredName} from './model';
import {GoogleMark} from './SignInMarks';
import {CodeTile, ErrorLine, SignInStep, StepButton, StepLink, StepLinks, useCopy} from './signIn';
import {createReadQueue, type ReadQueue} from './readQueue';

/** `accounts/read`: `code` and `url` are present only while a sign-in is pending. */
type AccountStatus = {connected: boolean; phase: string; kind: string; plan: string; code: string; url: string};
type SavedKey = {id: string; ref: string; name: string; masked: string; provider: string};
type SavedKeys = {keys?: SavedKey[]};

/** Phases in which the runtime is working through a sign-in and its state changes by the second. */
const signInPhases = ['starting', 'pending', 'verifying'];
const idlePollMs = 15_000;
const officialHosts = ['auth.openai.com', 'chatgpt.com'];

/** Follows an account read: closely while [following] says a sign-in runs, otherwise now and then. */
function usePolledRead<T>(read: () => Promise<T>, following: (value: T) => boolean) {
  const [value, setValue] = useState<T | null>(null);
  const [unavailable, setUnavailable] = useState(false);
  const reading = useRef(false);
  const latest = useRef<T | null>(null);
  const lastRead = useRef(0);
  const mounted = useRef(true);
  const tickRef = useRef<(now?: boolean) => void>(() => undefined);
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
    tickRef.current = tick;
    tick(true);
    const timer = setInterval(() => tick(), 1000);
    const subscription = AppState.addEventListener('change', state => {
      foreground = state === 'active';
      if (foreground) tick(true);
    });
    return () => { mounted.current = false; clearInterval(timer); subscription.remove(); };
  }, [following, read, show]);
  return {value, unavailable, show, reread: () => tickRef.current(true)};
}

const chatGptFollowing = (status: AccountStatus) => signInPhases.includes(status.phase);

/**
 * ChatGPT sign-in for Codex, one step at a time: Continue with ChatGPT (this phone's browser) or
 * Sign in on another device (a device code), then that method's step. The runtime owns the login;
 * this view only starts it and shows the state the runtime reports.
 */
export function ChatGptAccount({onChanged}: {onChanged?: () => void}) {
  const {accountText: t, t: settingsText, call} = useSettings();
  const read = useCallback(() => call<AccountStatus>('accounts/read'), [call]);
  const {value: status, unavailable, show, reread} = usePolledRead(read, chatGptFollowing);
  const copyText = useCopy();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const connected = useRef<boolean | null>(null);
  // Continue with ChatGPT opens the page itself once the runtime has it.
  const openWhenReady = useRef(false);
  useEffect(() => {
    if (!status) return;
    if (connected.current !== null && connected.current !== status.connected) onChanged?.();
    connected.current = status.connected;
  }, [onChanged, status]);

  // Refresh asks the runtime to read the account again (the poll only reads what it last saw).
  const command = (action: 'accounts/refresh' | 'accounts/login' | 'accounts/cancel', params: Record<string, unknown> = {}) => {
    if (busy) return;
    setBusy(true);
    setError('');
    openWhenReady.current = params.type === 'chatgpt';
    void call<AccountStatus>(action, params).then(show, problem => {
      openWhenReady.current = false;
      setError(accountFailure(problem, t));
    }).finally(() => setBusy(false));
  };
  // A sign-in that ends without a page (it failed, or the account connected) opens nothing later.
  const ended = !!status && (status.connected || status.phase === 'failed');
  useEffect(() => { if (ended) openWhenReady.current = false; }, [ended]);
  const challenge = status && status.phase === 'pending' ? status : null;
  const page = challenge ? officialPage(challenge.url, officialHosts) : null;
  const copy = (value: string, done: 'codeCopied' | 'linkCopied') => copyText(value, t(done));
  const open = () => {
    if (!page) { setError(t('pageUnavailable')); return; }
    void Linking.openURL(page).catch(() => setError(t('browserRequired')));
  };
  const deviceCode = challenge?.code;
  useEffect(() => {
    if (!page || deviceCode || !openWhenReady.current) return;
    openWhenReady.current = false;
    void Linking.openURL(page).catch(() => setError(t('browserRequired')));
  }, [deviceCode, page, t]);

  const title = t('chatGptTitle');
  const refresh = {label: t('refresh'), disabled: busy};
  if (!status) {
    return unavailable ? <SignInStep title={title} line={t('statusUnavailable')} tone="destructive" refresh={{...refresh, onPress: reread}} />
      : <ListGroup title={title}><SkeletonRow note /></ListGroup>;
  }
  const errorLine = <ErrorLine text={error} />;
  if (status.connected) {
    return <View style={{gap: space.small}}>
      <ListGroup title={title}>
        <ListRow type="info" label="ChatGPT" note={status.kind === 'magpie' ? t('phaseMagpie') : undefined}
          status={{tone: 'active', label: status.plan ? planName(status.plan) : settingsText('runtimeSignedIn')}} />
      </ListGroup>
      {error ? <Note tone="destructive">{error}</Note> : null}
    </View>;
  }
  const cancel = <StepLink label={t('cancel')} icon="chevronLeft" disabled={busy} onPress={() => command('accounts/cancel')} />;
  if (challenge?.code) {
    return <SignInStep title={title} line={t('codeOnOtherDevice')}>
      <CodeTile code={challenge.code} label={t('signInCode')} copyLabel={t('copyCode')} onCopy={() => copy(challenge.code, 'codeCopied')} />
      {errorLine}
      <StepButton label={t('copyLink')} icon="copy" hierarchy="primary" disabled={busy || !page} onPress={() => page && copy(page, 'linkCopied')} />
      <StepLinks left={cancel} right={page ? <StepLink label={t('openHere')} disabled={busy} onPress={open} /> : null} />
    </SignInStep>;
  }
  if (challenge) {
    return <SignInStep title={title} line={t('phasePending')}>
      {errorLine}
      <StepButton label={t('openPage')} icon="arrowTopRight" iconPosition="right" hierarchy="primary" disabled={busy} onPress={open} />
      <StepLinks left={cancel} right={page ? <StepLink label={t('copyLink')} disabled={busy} onPress={() => copy(page, 'linkCopied')} /> : null} />
    </SignInStep>;
  }
  if (status.phase === 'starting' || status.phase === 'verifying') {
    return <SignInStep title={title} line={t(status.phase === 'starting' ? 'phaseStarting' : 'phaseVerifying')}>
      <StepLinks left={cancel} />
    </SignInStep>;
  }
  const failed = status.phase === 'failed';
  return <SignInStep title={title} line={failed ? t('phaseFailed') : t('signInPrompt')} tone={failed ? 'destructive' : 'secondary'}
    refresh={failed ? {...refresh, onPress: () => command('accounts/refresh')} : undefined}>
    <StepButton label={t('chatGptContinue')} hierarchy="primary" disabled={busy} onPress={() => command('accounts/login', {type: 'chatgpt'})} />
    <StepButton label={t('otherDevice')} hierarchy="secondary" disabled={busy} onPress={() => command('accounts/login', {type: 'chatgptDeviceCode'})} />
    {errorLine}
  </SignInStep>;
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

  const add = () => overlay.present(<SecretDialog title={t('addKeyTitle')}
    placeholder={t('keyField')} confirmLabel={settingsText('save')} errorText={problem => accountFailure(problem, t)}
    onSubmit={async field => {
      const view = await field.submit<SavedKeys>('accounts/saveKey', {});
      if (view.keys) show(view); else await read();
      toast(t('keySaved'));
      onChanged?.();
    }} />);
  // A saved key can only be deleted; a new one is added with Add.
  const remove = (key: SavedKey) => overlay.present(<SavedKeyDialog title={t('removeKeyTitle')} message={key.name}
    source={{provider: 'openrouter', id: key.id, ref: key.ref, masked: key.masked}}
    confirmLabel={settingsText('deleteKey')}
    onDelete={() => void call<SavedKeys>('accounts/removeKey', {id: key.id, ref: key.ref}).then(async view => {
      if (view.keys) show(view); else await read();
      toast(t('keyRemoved'));
      onChanged?.();
    }, problem => toast(accountFailure(problem, t), 'error'))} />);

  return <ListGroup title={t('keysTitle')}>
    {keys === null ? (unavailable ? <ListRow type="info" label={t('errorGeneric')} /> : <SkeletonRow />) : null}
    {keys?.map(key => <ListRow key={`${key.id}:${key.ref}`} type="nav" label={key.name} value={HIDDEN_KEY} onPress={() => remove(key)} />)}
    <ListRow type="action" label={t('addKey')} disabled={keys === null} onPress={add} />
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
  const {value: status, unavailable, show, reread} = usePolledRead(read, agyFollowing);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const view = status ? agyView(status) : null;
  // Google's page and the code it shows must not reach screenshots or the recents preview.
  const signingIn = !!view?.signingIn;
  useEffect(() => (signingIn ? holdSecureScreen() : undefined), [signingIn]);

  // Continue with Google opens Google's page itself once agy has printed it.
  const openWhenReady = useRef(false);
  // Refresh makes agy check the account now instead of waiting for its next check.
  const command = (action: 'accounts/agyRefresh' | 'accounts/agySignIn' | 'accounts/agyCancel') => {
    if (busy) return;
    setBusy(true);
    setError('');
    openWhenReady.current = action === 'accounts/agySignIn';
    void call<AgyStatus>(action).then(show, problem => {
      openWhenReady.current = false;
      setError(accountFailure(problem, t));
    }).finally(() => setBusy(false));
  };
  // A sign-in that ended (failed, cancelled, done) opens nothing later.
  const signInPhase = status?.signIn?.phase ?? 'idle';
  const ended = ['failed', 'cancelled', 'done'].includes(signInPhase);
  useEffect(() => { if (ended) openWhenReady.current = false; }, [ended]);
  const page = view?.page ?? null;
  const open = () => {
    if (!page) { setError(t('pageUnavailable')); return; }
    void Linking.openURL(page).catch(() => setError(t('browserRequired')));
  };
  useEffect(() => {
    if (!page || !openWhenReady.current) return;
    openWhenReady.current = false;
    void Linking.openURL(page).catch(() => setError(t('browserRequired')));
  }, [page, t]);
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

  const title = t('agyTitle');
  const errorLine = <ErrorLine text={error} />;
  const refresh = {label: t('refresh'), disabled: busy, onPress: () => command('accounts/agyRefresh')};
  const cancel = <StepLink label={t('cancel')} icon="chevronLeft" disabled={busy} onPress={() => command('accounts/agyCancel')} />;
  const intro = <Note>{t('agyIntro')}</Note>;
  if (view?.awaitingCode) {
    return <View style={{gap: space.small}}>
      <SignInStep title={title} line={t('agyPending')}>
        {errorLine}
        <StepButton label={t('agyEnterCode')} hierarchy="primary" disabled={busy} onPress={enterCode} />
        <StepLinks left={cancel} right={<StepLink label={t('agyOpenPage')} icon="arrowTopRight" iconPosition="right" disabled={busy} onPress={open} />} />
      </SignInStep>
      {intro}
    </View>;
  }
  if (view?.signingIn) {
    return <View style={{gap: space.small}}>
      <SignInStep title={title} line={t(view.summary)}><StepLinks left={cancel} /></SignInStep>
      {intro}
    </View>;
  }
  if (!view && unavailable) {
    return <View style={{gap: space.small}}>
      <SignInStep title={title} line={t('statusUnavailable')} tone="destructive" refresh={{...refresh, onPress: reread}} />
      {intro}
    </View>;
  }
  if (view?.canSignIn) {
    const failed = view.summary === 'agyFailed';
    return <View style={{gap: space.small}}>
      <SignInStep title={title} line={failed ? t('agyFailed') : view.summary === 'agyNotConfigured' ? t('agyNotConfigured') : t('signInPrompt')}
        tone={failed ? 'destructive' : 'secondary'} refresh={failed ? refresh : undefined}>
        <StepButton label={t('takuGoogleContinue')} leading={<GoogleMark />} hierarchy="primary" disabled={busy} onPress={() => command('accounts/agySignIn')} />
        {errorLine}
      </SignInStep>
      {intro}
    </View>;
  }
  if (view?.summary === 'agyUnavailable') {
    return <View style={{gap: space.small}}>
      <SignInStep title={title} line={t('agyUnavailable')} tone="destructive" refresh={refresh}>{errorLine}</SignInStep>
      {intro}
    </View>;
  }
  return <View style={{gap: space.small}}>
    <ListGroup title={title}>
      {!view ? <SkeletonRow note />
        : <ListRow type="info" label="Gemini" note={t(view.summary, {plan: view.plan})}
          status={view.active ? {tone: 'active', label: settingsText('on')} : undefined} />}
      {view?.restingUntil ? <ListRow type="info" label={t('agyResting', {until: new Date(view.restingUntil).toLocaleString()})} /> : null}
      {view?.canUse ? <ListRow type="action" label={t('agyUse')} disabled={busy} onPress={use} /> : null}
    </ListGroup>
    {error ? <Note tone="destructive">{error}</Note> : intro}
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
  // A saved (or unreadable) key can only be deleted; an empty one opens the field to add it.
  const remove = (entry: (typeof keys)[number]) => overlay.present(<SavedKeyDialog title={t('deleteNamedKeyTitle', {name: entry.name})}
    message={t('deleteKeyBody', {name: entry.name})} source={{provider: entry.id, masked: entry.key.masked}} confirmLabel={t('deleteKey')}
    onDelete={() => void device.audio<AudioKeysSnapshot>({action: entry.remove}).then(next => { setSnapshot(next); toast(t('keyDeleted')); },
      () => toast(t('updateFailed'), 'error'))} />);
  const add = (entry: (typeof keys)[number]) => overlay.present(<SecretDialog title={t('keyActions', {name: entry.name})}
    placeholder={t('keyFieldPlaceholder')} confirmLabel={t('save')}
    onSubmit={async (_field, fieldId) => {
      setSnapshot(await device.audioKey<AudioKeysSnapshot>(fieldId, entry.save));
      toast(t('keySaved'));
    }} />);
  const saved = (entry: (typeof keys)[number]) => entry.key.configured || !!entry.key.masked || !!entry.key.error;
  return <ListGroup title={t('voice')}>
    {!snapshot ? (unavailable ? <ListRow type="info" label={t('featureUnavailable')} /> : <SkeletonRow />) : null}
    {keys.map(entry => <ListRow key={entry.id} label={entry.name} note={entry.key.error ? t('keyUnreadable') : entry.note}
      noteTone={entry.key.error ? 'destructive' : 'secondary'} value={saved(entry) ? HIDDEN_KEY : t('addKey')}
      onPress={() => (saved(entry) ? remove : add)(entry)} />)}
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
  const [failure, setFailure] = useState<DialogFailure | null>(null);
  const [busy, setBusy] = useState(false);
  const save = () => {
    const next = value.trim();
    if (!next || next.length > 20) { setFailure({message: t('callYouInvalid')}); return; }
    setBusy(true);
    void onSave(next).then(overlay.dismiss, () => { setBusy(false); setFailure({message: t('updateFailed')}); });
  };
  return <InlineDialog title={t('callYou')} confirmLabel={t('save')} cancelLabel={t('cancel')} busy={busy} onCancel={overlay.dismiss} onConfirm={save}>
    <DialogField failure={failure}>
      <TextField value={value} onChangeText={next => { setValue(next); setFailure(null); }} autoFocus maxLength={20} returnKeyType="done"
        onSubmitEditing={save} error={failure?.message} />
    </DialogField>
  </InlineDialog>;
}
