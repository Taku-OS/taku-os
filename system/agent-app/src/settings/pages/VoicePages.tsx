import React, {useCallback, useEffect, useRef, useState} from 'react';
import {AppState} from 'react-native';
import {ListGroup, ListRow, SkeletonRow} from '../../design-system';
import {hasSettingsText, type SettingsText, type SettingsTextKey} from '../../i18n/settings';
import {Note, NotedGroup, Page, SelectSheet, useOperation, useSettings, type SelectOption} from '../kit';
import type {DeviceGateway} from '../../native/deviceSettings';
import {useGatewayRead} from '../hooks';
import {createReadQueue, type ReadQueue} from '../readQueue';
import {readingLanguages} from '../model';

/** Taku Audio's settings snapshot (`settings {action:"read"}`), the fields Settings shows. */
export type AudioKey = {configured: boolean; masked: string | null; error: string | null};
export type DictationView = {
  primaryProfileId: string | null; fallbackProfileId: string | null; language: string | null; resolvedLanguage: string | null;
  isDefault: boolean; error: {code: string; message: string} | null;
  backends: {profileId: string; available: boolean; unavailableReasons: string[]; processing: string}[];
};
export type AudioSnapshot = {
  enabled: boolean;
  audioEnabled: boolean;
  reading: Record<string, {voiceId: string; speed: number}>;
  dictation: Record<string, DictationView>;
  fal: AudioKey & {model: string; models: {id: string; name: string}[]};
  live: {configured: boolean; profileId: string; allowLockedReads: boolean; gemini: AudioKey; moss: AudioKey};
  wake: {enabled: boolean; allowWhenLocked: boolean; state: string; blockedReason: string | null};
  localVoices?: {id: string; language: string; label: string}[];
};

const DICTATION_SCOPE = 'assistant-entry';
/** Translation models that run on fal and need its key (Taku Audio's `AudioProfiles.fal`). */
const falProfiles = new Set(['fal-kotoba', 'fal-grok', 'fal-whisper']);
const liveProviders = ['fal-grok', 'gemini-live', 'moss-live'] as const;
const speeds = [0.75, 1, 1.25, 1.5];

/** A text key when it exists, else the raw value (ids this build does not name). */
export function label(t: SettingsText, key: string, fallback: string): string {
  return hasSettingsText(key) ? t(key as SettingsTextKey) : fallback;
}

/** Each gateway's change still being saved, so a page opened meanwhile (Back right after a choice) reads what it saved. */
const saving = new WeakMap<DeviceGateway, Promise<unknown>>();

/** Taku Audio's settings for one page: read on open and on return, and while open with [followChanges]; changed one request at a time. */
export function useAudio(followChanges = false) {
  const {device, t, toast} = useSettings();
  const [snapshot, setSnapshot] = useState<AudioSnapshot | null>(null);
  const [failed, setFailed] = useState(false);
  const mounted = useRef(true);
  const {busy, run} = useOperation();
  const queue = useRef<ReadQueue | null>(null);
  const read = useCallback(() => { void queue.current?.read(); }, []);
  useEffect(() => {
    mounted.current = true;
    const reads = createReadQueue(async () => {
      await saving.get(device);
      if (queue.current !== reads) throw new Error('unmounted');
      return device.audio<AudioSnapshot>({action: 'read'});
    }, outcome => {
      if ('value' in outcome) { setSnapshot(outcome.value); setFailed(false); }
      else setFailed(true);
    });
    queue.current = reads;
    read();
    const subscription = AppState.addEventListener('change', state => { if (state === 'active') read(); });
    // The wake notification and Agent can change these settings without a foreground transition.
    const timer = followChanges ? setInterval(() => {
      if (AppState.currentState === 'active') void reads.poll();
    }, 3000) : undefined;
    return () => {
      mounted.current = false;
      queue.current = null;
      reads.invalidate();
      subscription.remove();
      if (timer !== undefined) clearInterval(timer);
    };
  }, [device, followChanges, read]);
  const apply = (request: Record<string, unknown>, done?: string) => void run(async () => {
    const change = device.audio<AudioSnapshot>(request);
    saving.set(device, change.catch(() => undefined));
    const next = await change;
    if (mounted.current) { queue.current?.invalidate(); setSnapshot(next); setFailed(false); }
    if (done) toast(done);
  }, problem => audioFailure(problem, t));
  return {snapshot, failed, busy, apply, read, setSnapshot};
}

export function audioFailure(problem: unknown, t: SettingsText): string {
  const code = problem instanceof Error ? ((problem as {code?: string}).code || problem.message) : '';
  if (hasSettingsText(`error.${code}`)) return t(`error.${code}` as SettingsTextKey);
  // Why a translation did not start, in the engine's words, rather than a bare failure.
  const message = code === 'TRANSLATION_NOT_STARTED' && problem instanceof Error && problem.message !== code ? problem.message : '';
  return message ? t('translationEnded', {reason: message}) : t('updateFailed');
}

const providerName = (t: SettingsText, id: string) => label(t, `live.${id}`, id);
function liveKey(snapshot: AudioSnapshot, id: string): boolean {
  return id === 'gemini-live' ? snapshot.live.gemini.configured : id === 'moss-live' ? snapshot.live.moss.configured : snapshot.fal.configured;
}

/**
 * Settings › Voice (what the Taku Audio app was): voice AI and the microphone, Live Talk, "Hey
 * Taku", the voice features and the default translation model. Keys are in Account › API keys.
 */
export function VoicePage() {
  const {t, push, device, toast} = useSettings();
  const {snapshot, failed, busy, apply, read} = useAudio(true);
  const [choosingModel, setChoosingModel] = useState(false);
  const [permissions, setPermissions] = useState(device.permissions);
  useEffect(() => {
    const subscription = AppState.addEventListener('change', state => { if (state === 'active') setPermissions(device.permissions()); });
    return () => subscription.remove();
  }, [device]);
  if (!snapshot) return <Page title={t('voice')}><ListGroup>{failed ? <ListRow type="info" label={t('featureUnavailable')} /> : <><SkeletonRow note /><SkeletonRow /></>}</ListGroup></Page>;
  const on = snapshot.enabled && snapshot.audioEnabled;
  const wakeState = snapshot.wake.state;
  const turnWakeOn = () => {
    const now = device.permissions();
    setPermissions(now);
    if (!now.microphone || !now.notifications) {
      toast(t('wakePermissions'), 'error');
      void device.requestPermissions(true).catch(() => undefined);
      return;
    }
    apply({action: 'configureWake', enabled: true});
    // Settings is in front, so Android lets the engine start listening now.
    setTimeout(() => { void device.ensureWake().catch(() => undefined); setTimeout(read, 1500); }, 300);
  };
  const falModel = snapshot.fal.models.find(model => model.id === snapshot.fal.model);
  return <Page title={t('voice')}>
    <NotedGroup title={t('groupVoiceAi')} note={!snapshot.enabled ? t('voicePausedBySystem') : undefined}>
      <ListRow type="toggle" label={t('enableVoice')} note={t('enableVoiceNote')} selected={snapshot.audioEnabled} disabled={busy || !snapshot.enabled}
        onValueChange={enabled => apply({action: 'setAudioEnabled', enabled})} />
      {permissions.microphone
        ? <ListRow type="external" label={t('microphone')} value={t('microphoneAllowed')} onPress={() => void device.openPage('audioApp')} />
        : <ListRow type="action" label={t('microphoneAllow')} note={t('microphoneNote')}
          onPress={() => void device.requestPermissions(false).catch(() => void device.openPage('audioApp'))} />}
    </NotedGroup>
    <ListGroup title={t('groupLiveTalk')}>
      {/* A missing key goes on the second line, so the provider's name keeps the value slot. */}
      <ListRow label={t('liveProvider')} value={providerName(t, snapshot.live.profileId)} disabled={busy || !on}
        note={liveKey(snapshot, snapshot.live.profileId) ? t('liveProviderNote') : t('liveKeyMissing')}
        noteTone={liveKey(snapshot, snapshot.live.profileId) ? 'secondary' : 'destructive'}
        onPress={() => push({name: 'liveProvider'})} />
      <ListRow label={t('manageVoiceKeys')} onPress={() => push({name: 'account', params: {from: 'voice',
        key: snapshot.live.profileId === 'fal-grok' ? 'fal' : snapshot.live.profileId === 'moss-live' ? 'moss' : 'gemini'}})} />
      <ListRow type="toggle" label={t('lockedReads')} note={t('lockedReadsNote')} selected={snapshot.live.allowLockedReads} disabled={busy || !on}
        onValueChange={allowLockedReads => apply({action: 'configureLiveTalk', allowLockedReads})} />
    </ListGroup>
    <NotedGroup title={t('groupWake')} note={snapshot.wake.enabled ? label(t, `wake.${wakeState}`, wakeState) : undefined}>
      <ListRow type="toggle" label={t('wakeEnabled')} note={t('wakeEnabledNote')} selected={snapshot.wake.enabled} disabled={busy || !on}
        onValueChange={enabled => { if (enabled) turnWakeOn(); else apply({action: 'configureWake', enabled: false}); }} />
      <ListRow type="toggle" label={t('wakeLocked')} selected={snapshot.wake.allowWhenLocked} disabled={busy || !on || !snapshot.wake.enabled}
        onValueChange={allowWhenLocked => apply({action: 'configureWake', allowWhenLocked})} />
      {snapshot.wake.enabled && wakeState === 'listening' ? <ListRow type="action" label={t('wakePause')} disabled={busy} onPress={() => apply({action: 'wakeControl', mode: 'pause'})} /> : null}
      {snapshot.wake.enabled && wakeState === 'paused' ? <ListRow type="action" label={t('wakeResume')} disabled={busy} onPress={() => apply({action: 'wakeControl', mode: 'resume'})} /> : null}
      {snapshot.wake.enabled && (wakeState === 'listening' || wakeState === 'paused')
        ? <ListRow type="destructive" label={t('wakeStop')} disabled={busy} onPress={() => apply({action: 'wakeControl', mode: 'stop'})} /> : null}
    </NotedGroup>
    <ListGroup title={t('groupVoiceFeatures')}>
      <ListRow label={t('voiceInput')} note={t('voiceInputNote')} disabled={!on} onPress={() => push({name: 'voiceInput'})} />
      <ListRow label={t('videoTranslation')} note={t('videoTranslationNote')} disabled={!on} onPress={() => push({name: 'translation', params: {page: 'video'}})} />
      <ListRow label={t('callTranslation')} note={t('callTranslationNote')} disabled={!on} onPress={() => push({name: 'translation', params: {page: 'call'}})} />
      <ListRow label={t('localReading')} note={t('localReadingNote')} disabled={!on} onPress={() => push({name: 'reading'})} />
      <ListRow label={t('audioStatus')} note={t('audioStatusNote')} onPress={() => push({name: 'audioStatus'})} />
    </ListGroup>
    <NotedGroup title={t('groupTranslationDefaults')} note={t('keysInAccount')}>
      <ListRow label={t('defaultModel')} note={snapshot.fal.configured ? t('defaultModelNote') : t('falKeyNeeded')}
        value={falModel?.name ?? snapshot.fal.model} disabled={busy || !on || !snapshot.fal.configured || !snapshot.fal.models.length}
        onPress={() => setChoosingModel(true)} />
    </NotedGroup>
    <SelectSheet visible={choosingModel} title={t('defaultModel')} onClose={() => setChoosingModel(false)}
      options={snapshot.fal.models.map(model => ({key: model.id, label: model.name, selected: model.id === snapshot.fal.model,
        onSelect: () => apply({action: 'selectFalModel', model: model.id})}))} />
  </Page>;
}

/** Settings › Voice › Provider: the service Live Talk runs on. One without its key can still be chosen; the key is added in Account. */
export function LiveProviderPage() {
  const {t} = useSettings();
  const {snapshot, failed, busy, apply} = useAudio(true);
  if (!snapshot) return <Page title={t('liveProvider')}><ListGroup>{failed ? <ListRow type="info" label={t('featureUnavailable')} /> : liveProviders.map(id => <SkeletonRow key={id} note />)}</ListGroup></Page>;
  return <Page title={t('liveProvider')}>
    <ListGroup>
      {liveProviders.map(id => {
        const selected = snapshot.live.profileId === id;
        const hasKey = liveKey(snapshot, id);
        // A missing key is a problem only for the provider in use, as on the Voice page.
        return <ListRow key={id} type="select" label={providerName(t, id)} note={hasKey ? label(t, `live.${id}.note`, '') : t('liveKeyMissing')}
          noteTone={selected && !hasKey ? 'destructive' : 'secondary'} selected={selected} disabled={busy}
          onPress={() => { if (!selected) apply({action: 'selectLiveProvider', profileId: id}); }} />;
      })}
    </ListGroup>
  </Page>;
}

/** Settings › Voice › Voice input: the recognition backend, language and fallback for dictation. */
export function VoiceInputPage() {
  const {t} = useSettings();
  const {snapshot, failed, busy, apply} = useAudio();
  const [sheet, setSheet] = useState<'backend' | 'language' | 'fallback' | null>(null);
  const view = snapshot?.dictation?.[DICTATION_SCOPE];
  if (!snapshot || !view) return <Page title={t('voiceInput')}><ListGroup>{failed ? <ListRow type="info" label={t('featureUnavailable')} /> : <SkeletonRow note />}</ListGroup></Page>;
  const primary = view.primaryProfileId ?? 'zipformer';
  const language = view.language ?? 'system';
  const fallback = view.fallbackProfileId;
  const save = (next: {primary?: string; language?: string; fallback?: string | null}) => {
    const nextPrimary = next.primary ?? primary;
    const nextFallback = next.fallback !== undefined ? next.fallback : fallback === nextPrimary ? null : fallback;
    apply({action: 'configureDictation', scope: DICTATION_SCOPE, primaryProfileId: nextPrimary,
      fallbackProfileId: nextFallback === nextPrimary ? null : nextFallback, language: next.language ?? language});
  };
  const backends = view.backends.map(backend => backend.profileId);
  const reasons = (id: string) => view.backends.find(backend => backend.profileId === id)?.unavailableReasons ?? [];
  const cloud = primary === 'fal-whisper' || fallback === 'fal-whisper';
  return <Page title={t('voiceInput')}>
    <NotedGroup title={t('groupRecognition')} note={`${cloud ? t('voiceInputCloud') : t('voiceInputLocal')} ${t('nextRecording')}`}>
      <ListRow label={t('backend')} value={label(t, `backend.${primary}`, primary)} disabled={busy}
        status={reasons(primary).length ? {tone: 'error', label: label(t, `reason.${reasons(primary)[0]}`, reasons(primary)[0])} : undefined}
        onPress={() => setSheet('backend')} />
      <ListRow label={t('recognitionLanguage')} value={language === 'system' && view.resolvedLanguage
        ? `${t('language.system')} · ${label(t, `language.${view.resolvedLanguage}`, view.resolvedLanguage)}` : label(t, `language.${language}`, language)}
        disabled={busy} onPress={() => setSheet('language')} />
      <ListRow label={t('fallback')} note={t('fallbackNote')} value={fallback ? label(t, `backend.${fallback}`, fallback) : t('fallbackNone')}
        disabled={busy} onPress={() => setSheet('fallback')} />
    </NotedGroup>
    {view.error ? <Note tone="destructive">{view.error.message}</Note> : null}
    {!view.isDefault ? <ListGroup><ListRow type="action" label={t('restoreDefaults')} disabled={busy}
      onPress={() => apply({action: 'resetDictation', scope: DICTATION_SCOPE})} /></ListGroup> : null}
    <SelectSheet visible={sheet === 'backend'} title={t('backend')} onClose={() => setSheet(null)} options={backends.map(id => ({
      key: id, label: label(t, `backend.${id}`, id), note: label(t, `backend.${id}.note`, ''), selected: id === primary, onSelect: () => save({primary: id}),
    }))} />
    <SelectSheet visible={sheet === 'language'} title={t('recognitionLanguage')} onClose={() => setSheet(null)}
      options={['system', 'zh-CN', 'en-US'].map(id => ({key: id, label: label(t, `language.${id}`, id), selected: id === language, onSelect: () => save({language: id})}))} />
    <SelectSheet visible={sheet === 'fallback'} title={t('fallback')} onClose={() => setSheet(null)} options={[
      {key: 'none', label: t('fallbackNone'), selected: !fallback, onSelect: () => save({fallback: null})},
      ...backends.filter(id => id !== primary).map(id => ({key: id, label: label(t, `backend.${id}`, id), selected: id === fallback, onSelect: () => save({fallback: id})})),
    ]} />
  </Page>;
}

/** `readTranslation`: both translation pages, the apps, the floating entry and the session. */
type TranslationPageState = {
  target: string; language: string; targetLanguage: string; profileId: string; voiceId: string;
  speech?: boolean; replace?: boolean; outgoingProfileId?: string; outgoingVoiceId?: string;
  voices: {id: string; label: string; followsReading?: boolean}[]; outgoingVoices?: {id: string; label: string; followsReading?: boolean}[];
};
export type TranslationState = {
  video: TranslationPageState; call: TranslationPageState; languages: string[]; profiles: {video: string[]; call: string[]};
  apps: {package: string; label: string}[]; overlay: {enabled: boolean; permitted: boolean};
  session: {active: boolean; status: string; page: 'video' | 'call' | null};
};

type TranslationSheet = 'app' | 'from' | 'to' | 'model' | 'voice' | 'outModel' | 'outVoice' | null;

/**
 * Settings › Voice › Video or Call translation: what to translate, the model and voice, then the
 * session itself (Start and Stop) and the floating entry, which opens this page from other apps.
 */
export function TranslationPage({params}: {params: Record<string, string>}) {
  const {t, device, toast, push} = useSettings();
  const call = params.page === 'call';
  const audio = useAudio();
  const [state, setState] = useState<TranslationState | null>(null);
  const [failed, setFailed] = useState(false);
  // Started from this page: a session that ends again on its own keeps its reason here.
  const [attempted, setAttempted] = useState(false);
  const [sheet, setSheet] = useState<TranslationSheet>(null);
  const {busy, run} = useOperation();
  const mounted = useRef(true);
  const read = useCallback(() => {
    void device.audio<TranslationState>({action: 'readTranslation'}).then(next => { if (mounted.current) { setState(next); setFailed(false); } },
      () => { if (mounted.current) setFailed(true); });
  }, [device]);
  useEffect(() => {
    mounted.current = true;
    // Follows the session (an external system) while the page is open.
    read();
    const timer = setInterval(read, 2000);
    const subscription = AppState.addEventListener('change', next => { if (next === 'active') read(); });
    return () => { mounted.current = false; clearInterval(timer); subscription.remove(); };
  }, [read]);
  const title = call ? t('callTranslation') : t('videoTranslation');
  if (!state) return <Page title={title}><ListGroup>{failed ? <ListRow type="info" label={t('featureUnavailable')} /> : <><SkeletonRow /><SkeletonRow /></>}</ListGroup></Page>;
  const page = call ? state.call : state.video;
  const active = state.session.active;
  const locked = busy || active;
  const send = (request: Record<string, unknown>) => void run(async () => {
    setState(await device.audio<TranslationState>(request));
  }, problem => {
    const code = problem instanceof Error ? ((problem as {code?: string}).code || problem.message) : '';
    if (code === 'OVERLAY_PERMISSION_REQUIRED') void device.openPage('audioOverlay').catch(() => undefined);
    return audioFailure(problem, t);
  });
  const configure = (fields: Record<string, unknown>) => send({action: 'configureTranslation', page: call ? 'call' : 'video', ...fields});
  const appLabel = state.apps.find(app => app.package === page.target)?.label;
  const voiceName = (voices: TranslationPageState['voices'] | undefined, id: string | undefined) => {
    const voice = voices?.find(item => item.id === (id ?? ''));
    return voice?.followsReading ? t('voiceFollowReading') : voice?.label || t('voiceDefault');
  };
  const voiceOptions = (voices: TranslationPageState['voices'] | undefined, selected: string | undefined, field: string): SelectOption[] =>
    (voices ?? []).map(voice => ({key: voice.id || '-', label: voice.followsReading ? t('voiceFollowReading') : voice.label || t('voiceDefault'),
      selected: voice.id === (selected ?? ''), onSelect: () => configure({[field]: voice.id})}));
  const languageOptions = (selected: string, field: string): SelectOption[] => state.languages.map(id => ({
    key: id, label: label(t, `language.${id}`, id), selected: id === selected, onSelect: () => configure({[field]: id})}));
  const profiles = call ? state.profiles.call : state.profiles.video;
  const profileOptions = (selected: string | undefined, field: string): SelectOption[] => profiles.map(id => ({
    key: id, label: label(t, `profile.${id}`, id), selected: id === selected, onSelect: () => configure({[field]: id})}));
  const disclosure = call
    ? (page.profileId === 'local-hybrid' && page.outgoingProfileId === 'local-hybrid' ? t('callLocal') : t('callCloud'))
    : page.profileId === 'fal-whisper' ? t('translationWhisper') : page.profileId === 'local-hybrid' ? t('translationLocal') : t('translationCloud');
  const otherRunning = active && state.session.page !== (call ? 'call' : 'video');
  // fal models need the fal key: say so before starting, with the way to Account › API keys.
  const needsFal = falProfiles.has(page.profileId) || call && falProfiles.has(page.outgoingProfileId ?? '');
  const keyUnknown = needsFal && (audio.failed || !audio.snapshot);
  const missingKey = needsFal && !audio.failed && audio.snapshot?.fal.configured === false;
  const start = () => { setAttempted(true); send({action: 'startTranslation', page: call ? 'call' : 'video'}); };
  const ended = attempted && !active && state.session.status ? state.session.status : '';

  return <Page title={title}>
    <NotedGroup title={t('groupSource')} note={call ? t('callInstructions') : undefined}>
      <ListRow label={t('sourceApp')} value={appLabel ?? t('sourceAppNone')} disabled={locked} onPress={() => setSheet('app')} />
      <ListRow label={call ? t('theirLanguage') : t('fromLanguage')} value={label(t, `language.${page.language}`, page.language)} disabled={locked} onPress={() => setSheet('from')} />
      <ListRow label={call ? t('myLanguage') : t('toLanguage')} value={label(t, `language.${page.targetLanguage}`, page.targetLanguage)} disabled={locked} onPress={() => setSheet('to')} />
    </NotedGroup>
    <ListGroup title={call ? t('groupIncoming') : t('groupModel')}>
      <ListRow label={t('translationModel')} value={label(t, `profile.${page.profileId}`, page.profileId)} disabled={locked} onPress={() => setSheet('model')} />
      <ListRow label={t('translationVoice')} value={voiceName(page.voices, page.voiceId)} disabled={locked || page.voices.length < 2} onPress={() => setSheet('voice')} />
    </ListGroup>
    {call ? <ListGroup title={t('groupOutgoing')}>
      <ListRow label={t('translationModel')} value={label(t, `profile.${page.outgoingProfileId}`, page.outgoingProfileId ?? '')} disabled={locked} onPress={() => setSheet('outModel')} />
      <ListRow label={t('translationVoice')} value={voiceName(page.outgoingVoices, page.outgoingVoiceId)} disabled={locked || (page.outgoingVoices?.length ?? 0) < 2}
        onPress={() => setSheet('outVoice')} />
    </ListGroup> : <ListGroup title={t('groupOutput')}>
      <ListRow type="toggle" label={t('playSpeech')} note={t('playSpeechNote')} selected={!!page.speech} disabled={locked || page.profileId === 'fal-whisper'}
        onValueChange={speech => configure({speech})} />
      <ListRow type="toggle" label={t('replaceAudio')} selected={!!page.replace} disabled={locked || !page.speech} onValueChange={replace => configure({replace})} />
    </ListGroup>}
    {ended && !missingKey ? <Note tone="destructive">{t('translationEnded', {reason: ended})}</Note> : null}
    <NotedGroup title={t('groupSession')} note={disclosure}>
      <ListRow type="info" label={active ? (otherRunning ? t('sessionOtherPage') : state.session.status || title) : t('sessionIdle')}
        status={active ? {tone: 'active', label: t('on')} : undefined} />
      {active ? <ListRow type="destructive" label={t('stopTranslation')} disabled={busy} onPress={() => send({action: 'stopTranslation'})} />
        : <ListRow type="action" label={call ? t('startCall') : t('startVideo')} disabled={busy || keyUnknown || missingKey} onPress={start} />}
      {!active && needsFal && audio.failed ? <ListRow label={t('retry')} note={t('featureUnavailable')} onPress={audio.read} /> : null}
      {!active && missingKey ? <ListRow label={t('addFalKey')} note={t('error.PROVIDER_NOT_CONFIGURED')} noteTone="destructive"
        onPress={() => push({name: 'account', params: {from: 'translation'}})} /> : null}
      {state.overlay.permitted ? <ListRow type="toggle" label={t('floatingEntry')} note={t('floatingEntryNote')} selected={state.overlay.enabled} disabled={busy}
        onValueChange={enabled => send({action: 'setTranslationOverlay', enabled})} />
        : <ListRow type="external" label={t('overlayPermission')} note={t('overlayPermissionNote')}
          onPress={() => void device.openPage('audioOverlay').catch(() => toast(t('openFailed'), 'error'))} />}
    </NotedGroup>
    <SelectSheet visible={sheet === 'app'} title={t('sourceApp')} onClose={() => setSheet(null)}
      options={state.apps.map(app => ({key: app.package, label: app.label, note: app.package, selected: app.package === page.target, onSelect: () => configure({target: app.package})}))} />
    <SelectSheet visible={sheet === 'from'} title={call ? t('theirLanguage') : t('fromLanguage')} onClose={() => setSheet(null)} options={languageOptions(page.language, 'language')} />
    <SelectSheet visible={sheet === 'to'} title={call ? t('myLanguage') : t('toLanguage')} onClose={() => setSheet(null)} options={languageOptions(page.targetLanguage, 'targetLanguage')} />
    <SelectSheet visible={sheet === 'model'} title={t('translationModel')} onClose={() => setSheet(null)} options={profileOptions(page.profileId, 'profileId')} />
    <SelectSheet visible={sheet === 'voice'} title={t('translationVoice')} onClose={() => setSheet(null)} options={voiceOptions(page.voices, page.voiceId, 'voiceId')} />
    <SelectSheet visible={sheet === 'outModel'} title={t('translationModel')} onClose={() => setSheet(null)} options={profileOptions(page.outgoingProfileId, 'outgoingProfileId')} />
    <SelectSheet visible={sheet === 'outVoice'} title={t('translationVoice')} onClose={() => setSheet(null)}
      options={voiceOptions(page.outgoingVoices, page.outgoingVoiceId, 'outgoingVoiceId')} />
  </Page>;
}

/** Settings › Voice › Local reading: the on-phone voice and speed for each reading language; Use defaults removes the saved choice. */
export function ReadingPage() {
  const {t} = useSettings();
  const {snapshot, failed, busy, apply} = useAudio();
  const [sheet, setSheet] = useState<{language: string; kind: 'voice' | 'speed'} | null>(null);
  if (!snapshot) return <Page title={t('localReading')}><ListGroup>{failed ? <ListRow type="info" label={t('featureUnavailable')} /> : <SkeletonRow />}</ListGroup></Page>;
  const voices = snapshot.localVoices ?? [];
  const languages = readingLanguages(snapshot);
  const voiceLabel = (id: string) => voices.find(voice => voice.id === id)?.label ?? id;
  const current = sheet ? languages.find(entry => entry.language === sheet.language) : undefined;
  return <Page title={t('localReading')}>
    {!languages.length ? <ListGroup><ListRow type="info" label={t('noLocalVoices')} /></ListGroup> : null}
    {languages.map(settings => {
      const language = settings.language;
      return <ListGroup key={language} title={label(t, `language.${language}`, language)}>
        {/* Local voices may differ only by the last digit. Let the full name wrap. */}
        <ListRow label={t('readingVoice')} note={voiceLabel(settings.voiceId)} value={settings.saved ? undefined : t('readingDefault')}
          disabled={busy} onPress={() => setSheet({language, kind: 'voice'})} />
        <ListRow label={t('readingSpeed')} value={`${settings.speed}×`} disabled={busy} onPress={() => setSheet({language, kind: 'speed'})} />
        {settings.saved ? <ListRow type="action" label={t('useDefaults')} disabled={busy} onPress={() => apply({action: 'resetReading', language})} /> : null}
      </ListGroup>;
    })}
    <Note>{t('readingNote')}</Note>
    <SelectSheet visible={sheet !== null} title={sheet?.kind === 'speed' ? t('readingSpeed') : t('readingVoice')} onClose={() => setSheet(null)}
      options={!sheet || !current ? [] : sheet.kind === 'voice'
        ? voices.filter(voice => voice.language === sheet.language).map(voice => ({key: voice.id, label: voice.label, selected: voice.id === current.voiceId,
          onSelect: () => apply({action: 'configureReading', language: sheet.language, voiceId: voice.id, speed: current.speed})}))
        : speeds.map(speed => ({key: String(speed), label: `${speed}×`, selected: speed === current.speed,
          onSelect: () => apply({action: 'configureReading', language: sheet.language, voiceId: current.voiceId, speed})}))} />
  </Page>;
}

type Capabilities = {
  enabled?: boolean; configured?: boolean;
  resourceState?: {busy?: boolean; purpose?: string; phase?: string};
  availability?: {profileId: string; available: boolean; unavailableReasons: string[]; output?: string}[];
};

/** Settings › Voice › Audio status: what each voice feature can use now, from the engine itself. Opening it starts nothing. */
export function AudioStatusPage() {
  const {t, device} = useSettings();
  const [purpose, setPurpose] = useState('DICTATION');
  const [language, setLanguage] = useState('zh-CN');
  const [sheet, setSheet] = useState<'purpose' | 'language' | null>(null);
  const status = useGatewayRead<Capabilities>('audioCapabilities', {purpose, language});
  const value = status.value;
  return <Page title={t('audioStatus')}>
    <ListGroup title={t('groupCheck')}>
      <ListRow label={t('purpose')} value={label(t, `purpose.${purpose}`, purpose)} onPress={() => setSheet('purpose')} />
      <ListRow label={t('recognitionLanguage')} value={label(t, `language.${language}`, language)} onPress={() => setSheet('language')} />
    </ListGroup>
    <ListGroup title={t('groupNow')}>
      {value ? <>
        <ListRow type="info" label={t('systemAudio')} status={value.enabled ? {tone: 'active', label: t('on')} : {tone: 'idle', label: t('off')}} />
        <ListRow type="info" label={t('currentResource')} value={value.resourceState?.busy
          ? label(t, `purpose.${value.resourceState.purpose ?? ''}`, value.resourceState.purpose ?? '') : t('resourceIdle')} />
      </> : status.failed ? <ListRow type="info" label={t('featureUnavailable')} /> : <SkeletonRow />}
      <ListRow type="action" label={t('refreshStatus')} onPress={() => void status.read()} />
    </ListGroup>
    {value?.availability?.length ? <ListGroup title={t('groupStatusModels')}>
      {value.availability.map((entry, index) => <ListRow key={`${entry.profileId}-${index}`} type="info" label={label(t, `model.${entry.profileId}`, entry.profileId)}
        note={entry.output ? label(t, `output.${entry.output}`, entry.output) : undefined}
        status={entry.available ? {tone: 'active', label: t('modelReady')}
          : {tone: 'error', label: entry.unavailableReasons.map(reason => label(t, `reason.${reason}`, reason)).join(' · ') || t('groupUnavailable')}} />)}
    </ListGroup> : null}
    <ListGroup title={t('groupSystem')}>
      <ListRow type="external" label={t('soundSettings')} onPress={() => void device.openPage('sound')} />
      <ListRow type="external" label={t('audioAppPermissions')} onPress={() => void device.openPage('audioApp')} />
    </ListGroup>
    <SelectSheet visible={sheet === 'purpose'} title={t('purpose')} onClose={() => setSheet(null)}
      options={['DICTATION', 'SPEAK', 'MEDIA_TRANSLATE', 'CALL_TRANSLATE'].map(id => ({key: id, label: label(t, `purpose.${id}`, id), selected: id === purpose, onSelect: () => setPurpose(id)}))} />
    <SelectSheet visible={sheet === 'language'} title={t('recognitionLanguage')} onClose={() => setSheet(null)}
      options={['zh-CN', 'en-US', 'ja-JP', 'ko-KR'].map(id => ({key: id, label: label(t, `language.${id}`, id), selected: id === language, onSelect: () => setLanguage(id)}))} />
  </Page>;
}
