/**
 * Proactivity: what can wake Taku without a message from the user, and what is waiting for the
 * user's word. One page over the task service's event bus (docs/proactive-event-bus.md):
 *
 *   - the five first-party sources and schedules, each on, paused or off, with what it last heard;
 *   - the four private sources, which only this surface can switch on, behind an explicit grant;
 *   - quiet hours for every subscription, and per subscription whether it asks first, how it
 *     delivers (right away, as a digest, or silently) and whether a wake may change anything;
 *   - what waits for the user, to answer here as in the chat: proposals that are due, schedules that
 *     ask to run by themselves, and runs that stopped because they need the user.
 *
 * It is a Settings page in look and behaviour (Settings › Proactivity): the same frame with Back, grouped
 * rows on the design system, and each source on a page of its own, as Settings opens a page per item.
 *
 * Every switch is a `set`, `authorize`, `delete`, `confirm`, `decline` or `acknowledge` on the bus, and the page
 * shows what the bus answers. It keeps no setting of its own, so an Agent reading `events/list`
 * sees exactly what the user sees.
 */
import React, {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {ActivityIndicator, AppState, BackHandler, Platform, Pressable, RefreshControl, TextInput, View} from 'react-native';
import {useLocales} from 'expo-localization';
import {useRouter} from 'expo-router';
import {
  Button, Dialog, IconButton, ListGroup, ListRow, TakuText, TextField, radius, size, space, useTakuTheme,
} from '../design-system';
import {languageFor} from '../i18n';
import {proactiveTextFor, type ProactiveText} from '../i18n/proactive';
import {closeAgent} from '../native/agent';
import {
  cadenceSpec, createSnapshotGate, defaultBindingSpec, elapsedTime, eventFailure, grantId, insideQuietHours, isPrivateSource, isSourceRow, otherSources,
  P0_SOURCES, proposalEvents, quietHoursSpecs, quietHoursState, scheduleExpr, shiftClock, SOURCE_ROWS, summarizeSource, wallClock,
  type EventBinding, type EventCadence, type EventErrorCode, type EventPermissionMode, type EventRecord, type EventResult,
  type EventStatus, type EventWaiting, type GrantReach, type P0Source, type ProactiveEventsRepository, type SeenBinding, type SourceSummary,
} from '../model/proactiveEvents';
import {allowingHelps, proposalReason} from '../chat/proposalChoices';
import {useChatBackdrop} from '../chat/useChatBackdrop';
import {NotedGroup, Note, PageFrame} from '../settings/kit';
import {useTakuFonts} from '../theme/useTakuFonts';

type Snapshot = {status: EventStatus; bindings: EventBinding[]; waiting: EventWaiting; events: EventRecord[]};
/** Quiet hours as the page edits them; the zone is named only when the bus already holds one. */
type Window = {start: string; end: string; timeZone?: string};
type Operation =
  | {kind: 'grant'; source: P0Source}
  | {kind: 'toggle'; source: string; enabled: boolean}
  | {kind: 'enable'; id: string; enabled: boolean}
  | {kind: 'cadence'; id: string; cadence: EventCadence}
  | {kind: 'wake'; id: string; authorization: 'preauthorized' | 'proposal'}
  | {kind: 'permission'; id: string; permissionMode: EventPermissionMode}
  | {kind: 'delete'; id: string}
  | {kind: 'quiet'; window: Window | null}
  | {kind: 'schedule'; expr: string; label: string; instructions: string}
  | {kind: 'confirm'; taskId: string; revision: number; reach: GrantReach}
  | {kind: 'answer'; id: string; binding: SeenBinding; authorization: 'preauthorized' | 'proposal'}
  | {kind: 'decline' | 'acknowledge'; taskId: string};
type Failure = {code: EventErrorCode; message: string};
type Confirmation = {kind: 'grant'; source: P0Source} | {kind: 'delete'; id: string};
type ScheduleDraft = {kind: 'daily' | 'weekdays' | 'weekly'; days: number[]; hour: number; minute: number; label: string; instructions: string};


const DEFAULT_POLL_MS = 10_000;
/** The log read behind "last heard" and the waiting rows: recent enough for a page, light enough to repeat. */
const LOG_LIMIT = 100;
const DEFAULT_QUIET: Window = {start: '22:00', end: '07:00'};
const QUIET_STEP_MINUTES = 30;
const sameOperation = (a: Operation, b: Operation) => JSON.stringify(a) === JSON.stringify(b);
const emptyDraft = (): ScheduleDraft => ({kind: 'daily', days: [1], hour: 8, minute: 0, label: '', instructions: ''});

/** The web gallery has no window to blur behind the page, so it keeps the canvas. */
const PREVIEW = Platform.OS === 'web';

/** A refusal from the bus, and Retry when asking again can help. */
function Problem({title, detail, retryLabel, onRetry}: {title: string; detail?: string; retryLabel: string; onRetry?: () => void}) {
  return <View accessibilityRole="alert">
    <ListGroup>
      <ListRow type="info" label={title} note={detail} noteTone="destructive" />
      {onRetry ? <ListRow type="action" label={retryLabel} onPress={onRetry} /> : null}
    </ListGroup>
  </View>;
}

/** A row's choices side by side (one of two or three), the chosen one on the primary fill. */
function Segmented<T extends string>({label, options, value, onChange, disabled, pending, hint, testID}: {
  label: string; options: readonly {value: T; label: string}[]; value: T; onChange: (value: T) => void; disabled?: boolean; pending?: T | null;
  hint?: string; testID?: string;
}) {
  const {colors} = useTakuTheme();
  return <View style={{paddingVertical: space.standard, gap: space.small}}>
    <TakuText variant="body/16-24">{label}</TakuText>
    <View accessibilityRole="radiogroup" accessibilityLabel={label}
      style={{flexDirection: 'row', gap: space.extraTight, padding: space.extraTight, borderRadius: radius.full, backgroundColor: colors.fills.controlBackground}}>
      {options.map(option => {
        const checked = option.value === value, target = pending === option.value;
        return <Pressable key={option.value} testID={testID ? `${testID}-${option.value}` : undefined} accessibilityRole="radio" accessibilityLabel={option.label}
          accessibilityState={{checked, disabled: Boolean(disabled), busy: target}} disabled={disabled} onPress={() => { if (!checked) onChange(option.value); }}
          style={({pressed}) => ({flex: 1, minHeight: size.button.compact, paddingHorizontal: space.small, borderRadius: radius.full, alignItems: 'center',
            justifyContent: 'center', backgroundColor: checked ? colors.actions.primary.background : 'transparent', opacity: disabled ? 0.48 : pressed ? 0.72 : 1})}>
          {target ? <ActivityIndicator size="small" color={checked ? colors.labels.onPrimary : colors.labels.primary} />
            : <TakuText variant="caption/12-compact" numberOfLines={1} style={{color: checked ? colors.labels.onPrimary : colors.labels.secondary}}>{option.label}</TakuText>}
        </Pressable>;
      })}
    </View>
    {hint ? <TakuText variant="caption/12-compact" color="secondary">{hint}</TakuText> : null}
  </View>;
}

/** A time moved by two steps, so it is set without a keyboard. */
function Stepper({label, value, lowerLabel, raiseLabel, onLower, onRaise, disabled}: {
  label: string; value: string; lowerLabel: string; raiseLabel: string; onLower: () => void; onRaise: () => void; disabled?: boolean;
}) {
  return <View style={{minHeight: 56, flexDirection: 'row', alignItems: 'center', gap: space.regular}}>
    <TakuText variant="body/16-24" style={{flex: 1}}>{label}</TakuText>
    <View accessible accessibilityRole="adjustable" accessibilityLabel={label} accessibilityValue={{text: value}}
      accessibilityActions={[{name: 'decrement', label: lowerLabel}, {name: 'increment', label: raiseLabel}]}
      onAccessibilityAction={event => { if (disabled) return; if (event.nativeEvent.actionName === 'increment') onRaise(); else onLower(); }}
      style={{flexDirection: 'row', alignItems: 'center', gap: space.small}}>
      <IconButton icon="minus" size="compact" accessibilityLabel={`${label}. ${lowerLabel}`} onPress={onLower} disabled={disabled} />
      <TakuText variant="body/16-24" style={{minWidth: 52, textAlign: 'center', fontVariant: ['tabular-nums']}}>{value}</TakuText>
      <IconButton icon="plus" size="compact" accessibilityLabel={`${label}. ${raiseLabel}`} onPress={onRaise} disabled={disabled} />
    </View>
  </View>;
}

/** Text inside a group, between its rows. */
function GroupText({children, tone = 'secondary'}: {children: React.ReactNode; tone?: 'primary' | 'secondary'}) {
  return <View style={{paddingVertical: space.standard, gap: space.tight}}>
    <TakuText variant="caption/12-compact" color={tone}>{children}</TakuText>
  </View>;
}

const two = (value: number) => String(value).padStart(2, '0');

export function ProactiveEventsScreen({repository, mainThread, threads, pollMs = DEFAULT_POLL_MS, now = Date.now, initialSource}: {
  /** Keep this instance stable (for example in `useState`); a new repository triggers a fresh read. */
  repository: ProactiveEventsRepository;
  /** TAKU's own thread, which a source switched on here wakes; '' while it has none. Keep it stable. */
  mainThread: () => Promise<string>;
  /** Conversations by ID, to name where a subscription wakes. Asked once, and only when one other than TAKU is woken. */
  threads?: () => Promise<readonly {id: string; title: string}[]>;
  /** Live refresh while visible; 0 disables polling (gallery). */
  pollMs?: number;
  /** Clock for relative times; injectable for deterministic fixtures. */
  now?: () => number;
  /** A source whose page is open from the start (deep link, gallery). */
  initialSource?: string;
}) {
  const router = useRouter();
  const language = languageFor(useLocales()[0]?.languageTag);
  const t = useMemo(() => proactiveTextFor(language), [language]);
  const [fonts, fontError] = useTakuFonts();
  const {colors} = useTakuTheme();
  // The window blurs what lies behind Taku Agent, as under Settings and the chat.
  useChatBackdrop();

  const [snapshot, setSnapshot] = useState<Snapshot | null>(null);
  const [loadError, setLoadError] = useState<Failure | null>(null);
  const [actionError, setActionError] = useState<(Failure & {retry: Operation | null}) | null>(null);
  const [pending, setPending] = useState<Operation | null>(null);
  const [refreshing, setRefreshing] = useState(false);
  const [clock, setClock] = useState(now);
  const [main, setMain] = useState<string | null>(null);
  const [titles, setTitles] = useState<ReadonlyMap<string, string>>(() => new Map());
  // The source whose page is open (`sheetOpen`); it outlives the page so Back never shows an empty one.
  const [selected, setSelected] = useState<string | null>(initialSource ?? null);
  const [sheetOpen, setSheetOpen] = useState(Boolean(initialSource));
  const [confirmation, setConfirmation] = useState<Confirmation | null>(null);
  const [openProposal, setOpenProposal] = useState<string | null>(null);
  const [quietDraft, setQuietDraft] = useState<Window | null>(null);
  const [draft, setDraft] = useState<ScheduleDraft | null>(null);
  const [gate] = useState(createSnapshotGate);
  const mounted = useRef(true), reading = useRef(false), mutating = useRef(false);
  const latest = useRef<Snapshot | null>(null);
  // A digest's timers as each binding last had them, so "Digest" restores them after "Silent".
  const digests = useRef(new Map<string, {batchWindowMs: number; quietWindowMs: number}>());
  const quietTimer = useRef<ReturnType<typeof setTimeout> | null>(null);
  // An inline `now` must not change `load`'s identity, which would restart polling on every render.
  const clockSource = useRef(now);
  useEffect(() => { clockSource.current = now; }, [now]);
  const foreground = useRef(AppState.currentState !== 'background' && AppState.currentState !== 'inactive');

  const apply = useCallback((ticket: number, next: Snapshot) => {
    if (!mounted.current || !gate.accept(ticket)) return;
    for (const binding of next.bindings) if (binding.cadence === 'batch') digests.current.set(binding.id, {batchWindowMs: binding.batchWindowMs, quietWindowMs: binding.quietWindowMs});
    latest.current = next;
    setSnapshot(next);
    setLoadError(null);
    setClock(clockSource.current());
  }, [gate]);

  /** One read at a time, in order: the page never takes more than one of the gateway's calls. */
  const read = useCallback(async (): Promise<EventResult<Snapshot>> => {
    const status = await repository.status();
    if (!status.ok) return status;
    const bindings = await repository.bindings();
    if (!bindings.ok) return bindings;
    const waiting = await repository.waiting();
    if (!waiting.ok) return waiting;
    // The log only dates and describes; without it the page still shows every subscription. Other
    // apps' content (payloads) is asked for only when a waiting proposal has events to describe.
    const log = await repository.log(LOG_LIMIT, waiting.value.proposals.length > 0);
    return {ok: true, value: {status: status.value, bindings: bindings.value, waiting: waiting.value, events: log.ok ? log.value : latest.current?.events ?? []}};
  }, [repository]);

  const load = useCallback(async (pull = false) => {
    // A change is followed by its own read; never let an older one race it.
    if (mutating.current || reading.current) return;
    reading.current = true;
    if (pull) setRefreshing(true);
    const ticket = gate.issue();
    try {
      const result = await read();
      if (result.ok) apply(ticket, result.value);
      else if (mounted.current && gate.accept(ticket)) setLoadError(result);
    } catch (cause) {
      if (mounted.current && gate.accept(ticket)) setLoadError({code: 'OPERATION_FAILED', message: String(cause)});
    } finally {
      reading.current = false;
      if (mounted.current) setRefreshing(false);
    }
  }, [apply, gate, read]);

  /** The bus calls of one change, against the state that was read. The first refusal stops it. */
  const perform = useCallback(async (operation: Operation, state: Snapshot): Promise<EventResult<unknown>> => {
    const find = (id: string) => state.bindings.find(binding => binding.id === id);
    const quiet = quietHoursState(state.bindings);
    // A new subscription takes the page's one quiet-hours window, zone included, so it stays one window.
    const inherited = quiet.kind === 'uniform'
      ? {doNotDisturb: {start: quiet.window.start, end: quiet.window.end, ...(quiet.window.timeZone ? {timeZone: quiet.window.timeZone} : {})}} : {};
    switch (operation.kind) {
      case 'grant': {
        const thread = await mainThread();
        if (mounted.current) setMain(thread);
        if (!thread) return eventFailure('NO_CONVERSATION');
        return repository.save({...defaultBindingSpec(operation.source, thread, state.status), ...inherited});
      }
      case 'toggle': {
        for (const binding of state.bindings.filter(item => item.source === operation.source && !item.once && item.enabled !== operation.enabled)) {
          const result = await repository.save({id: binding.id, expectedRevision: binding.revision, enabled: operation.enabled});
          if (!result.ok) return result;
        }
        return {ok: true, value: null};
      }
      case 'enable': {
        const binding = find(operation.id);
        return binding ? repository.save({id: binding.id, expectedRevision: binding.revision, enabled: operation.enabled}) : eventFailure('NOT_FOUND');
      }
      case 'cadence': {
        const binding = find(operation.id);
        return binding ? repository.save(cadenceSpec(binding, operation.cadence, digests.current.get(binding.id))) : eventFailure('NOT_FOUND');
      }
      case 'wake': {
        const binding = find(operation.id);
        return binding ? repository.authorize(binding, operation.authorization) : eventFailure('NOT_FOUND');
      }
      case 'permission': {
        const binding = find(operation.id);
        if (!binding || binding.authorization === 'wait') return eventFailure('NOT_FOUND');
        return repository.authorize(binding, binding.authorization, operation.permissionMode);
      }
      case 'delete': return repository.remove(operation.id);
      case 'quiet': {
        for (const spec of quietHoursSpecs(state.bindings, operation.window)) {
          const result = await repository.save(spec);
          if (!result.ok) return result;
        }
        return {ok: true, value: null};
      }
      case 'schedule': {
        const thread = await mainThread();
        if (mounted.current) setMain(thread);
        if (!thread) return eventFailure('NO_CONVERSATION');
        return repository.save({threadId: thread, cron: {expr: operation.expr}, ...(operation.label ? {label: operation.label} : {}), instructions: operation.instructions,
          authorization: 'preauthorized', ...inherited});
      }
      case 'confirm': return repository.confirm(operation.taskId, operation.revision, operation.reach === 'always');
      case 'answer': return repository.authorize(operation.binding, operation.authorization);
      case 'acknowledge': return repository.acknowledge(operation.taskId);
      default: return repository.decline(operation.taskId);
    }
  }, [mainThread, repository]);

  const run = useCallback(async (operation: Operation): Promise<boolean> => {
    // The ref blocks a second tap before React re-renders the disabled controls.
    const state = latest.current;
    if (mutating.current || !state) return false;
    mutating.current = true;
    setPending(operation);
    setActionError(null);
    let failure: Failure | null = null;
    try {
      const result = await perform(operation, state);
      if (!result.ok) failure = result;
    } catch (cause) {
      failure = {code: 'OPERATION_FAILED', message: String(cause)};
    }
    // Read what the bus holds now, whatever happened: the page never keeps a state it only assumed.
    const ticket = gate.issue();
    try {
      const result = await read();
      if (result.ok) apply(ticket, result.value);
      // What is on screen is then the last read, and says so, until a poll gets through.
      else if (mounted.current && gate.accept(ticket)) setLoadError(result);
    } catch { /* The next poll reads again. */ }
    mutating.current = false;
    if (!mounted.current) return failure === null;
    setPending(null);
    // A missing conversation is not fixed by asking again; every other refusal can be retried.
    if (failure) setActionError({...failure, retry: failure.code === 'NO_CONVERSATION' ? null : operation});
    return failure === null;
  }, [apply, gate, perform, read]);

  useEffect(() => {
    mounted.current = true;
    // Reads the event bus (external system); state is set only after the async read resolves.
    // eslint-disable-next-line react-hooks/set-state-in-effect
    void load();
    const timer = pollMs > 0 ? setInterval(() => { if (foreground.current) void load(); }, pollMs) : null;
    const subscription = AppState.addEventListener('change', state => {
      foreground.current = state === 'active';
      // Back from the chat or a notification: a proposal answered there is gone here at once.
      if (foreground.current) void load();
    });
    return () => {
      mounted.current = false;
      if (timer) clearInterval(timer);
      if (quietTimer.current) clearTimeout(quietTimer.current);
      subscription.remove();
    };
  }, [load, pollMs]);

  useEffect(() => {
    let current = true;
    void mainThread().then(thread => { if (current) setMain(thread); }, () => { if (current) setMain(''); });
    return () => { current = false; };
  }, [mainThread]);
  // Conversations are listed once, and only when something here wakes one other than TAKU: every
  // listing is a control request that leaves a record on the phone.
  const titlesAsked = useRef(false);
  const foreign = snapshot !== null && main !== null
    && [...snapshot.bindings, ...snapshot.waiting.proposals].some(item => item.threadId !== main);
  useEffect(() => {
    if (!foreign || titlesAsked.current || !threads) return;
    titlesAsked.current = true;
    void threads().then(list => { if (mounted.current) setTitles(new Map(list.map(thread => [thread.id, thread.title]))); }, () => {});
  }, [foreign, threads]);

  const exit = useCallback(() => {
    if (router.canGoBack()) { router.back(); return; }
    // Opened directly (deep link): leave the agent window instead of inventing a parent screen.
    router.replace('/');
    try { void closeAgent(); } catch { /* No native host (web gallery). */ }
  }, [router]);

  const bindings = useMemo(() => snapshot?.bindings ?? [], [snapshot]);
  const events = useMemo(() => snapshot?.events ?? [], [snapshot]);
  const summaries = useMemo(() => new Map<string, SourceSummary>([...SOURCE_ROWS, ...otherSources(bindings)].map(source => [source, summarizeSource(source, bindings, events, clock)])), [bindings, events, clock]);
  const known = useMemo(() => new Map(events.map(event => [event.id, event])), [events]);
  const quiet = useMemo(() => quietHoursState(bindings), [bindings]);
  const entry = selected ? summaries.get(selected) ?? summarizeSource(selected, bindings, events, clock) : null;
  const sheetVisible = sheetOpen && entry !== null && snapshot !== null;

  useEffect(() => {
    // The browser gallery has no hardware Back.
    if (Platform.OS === 'web') return;
    const subscription = BackHandler.addEventListener('hardwareBackPress', () => {
      if (confirmation) setConfirmation(null);
      else if (draft) setDraft(null);
      else if (sheetVisible) setSheetOpen(false);
      else exit();
      return true;
    });
    return () => subscription.remove();
  }, [confirmation, draft, exit, sheetVisible]);

  const busy = pending !== null;
  const openSource = (source: string) => {
    setSelected(source);
    setActionError(null);
    setSheetOpen(true);
  };
  const closeSheet = () => setSheetOpen(false);
  const conversation = (threadId: string) => threadId === main ? t('mainConversation') : titles.get(threadId) || t(titles.size ? 'otherConversation' : 'taskConversation');

  /** The row's switch: on means the source reaches Taku. The first time, a private source asks. */
  const toggleSource = (summary: SourceSummary) => {
    if (busy || !snapshot) return;
    if (summary.state === 'on') void run({kind: 'toggle', source: summary.source, enabled: false});
    else if (summary.state === 'paused') void run({kind: 'toggle', source: summary.source, enabled: true});
    else if ((P0_SOURCES as readonly string[]).includes(summary.source)) {
      const source = summary.source as P0Source;
      if (isPrivateSource(source, snapshot.status)) setConfirmation({kind: 'grant', source});
      else void run({kind: 'grant', source});
    } else openSource(summary.source);
  };
  const confirm = () => {
    const request = confirmation;
    setConfirmation(null);
    if (!request) return;
    if (request.kind === 'grant') void run({kind: 'grant', source: request.source});
    else void run({kind: 'delete', id: request.id});
  };

  /** Quiet hours change as the steppers move; the bus is written once they rest. */
  const changeQuiet = (window: Window) => {
    setQuietDraft(window);
    if (quietTimer.current) clearTimeout(quietTimer.current);
    quietTimer.current = setTimeout(() => {
      quietTimer.current = null;
      void run({kind: 'quiet', window}).then(() => { if (mounted.current) setQuietDraft(null); });
    }, 700);
  };


  const back = t('back');
  if (!fonts && !fontError) return <View style={{flex: 1, alignItems: 'center', justifyContent: 'center'}}><ActivityIndicator color={colors.labels.primary} /></View>;

  if (!snapshot) return <PageFrame title={t('title')} backLabel={back} onBack={exit} preview={PREVIEW}>
    {loadError ? <Problem title={t('readFailed')} detail={t.error(loadError.code)} retryLabel={t('retry')} onRetry={() => void load()} />
      : <View style={{alignItems: 'center', gap: space.regular, paddingTop: space.large}}>
        <ActivityIndicator color={colors.labels.primary} />
        <TakuText variant="caption/12-compact" color="secondary">{t('loading')}</TakuText>
      </View>}
  </PageFrame>;

  const failedStrip = actionError && <Problem title={t('updateFailed')} detail={t.error(actionError.code)} retryLabel={t('retry')}
    onRetry={actionError.retry ? () => { const retry = actionError.retry; if (retry) void run(retry); } : undefined} />;

  const facts = (summary: SourceSummary): string => {
    const parts: string[] = [];
    if (summary.source === 'cron') {
      parts.push(t.plural('scheduleOne', 'schedules', summary.bindings.length));
      if (summary.nextFireAt) parts.push(t('nextRun', {time: t.moment(summary.nextFireAt, clock)}));
      return parts.join(' · ');
    }
    if (summary.bindings.length > 1) parts.push(t.plural('subscriptionOne', 'subscriptions', summary.bindings.length));
    if (summary.state === 'on') {
      parts.push(t(summary.source === 'live_tryon' ? 'liveChoiceFact' : summary.silent ? 'factSilent' : summary.asksFirst ? 'factAsk' : 'factAuto'));
      if (summary.buffered) parts.push(t.plural('factHeldOne', 'factHeld', summary.buffered));
    }
    if (summary.lastEvent) parts.push(t('lastEvent', {time: t.elapsed(elapsedTime(summary.lastEvent.receivedAt, clock))}));
    return parts.join(' · ');
  };
  const stateLabel = (summary: SourceSummary) => t(summary.state === 'on' ? 'stateOn' : summary.state === 'paused' ? 'statePaused' : 'stateOff');

  // The row opens the source's details (why it is paused, delivery, its subscriptions) whenever it
  // has any, also while off or paused; the switch stays independent. A switch in flight waits.
  // Schedules have nothing to switch on until one exists, so that row only leads to its page.
  const sourceRow = (source: string) => {
    const summary = summaries.get(source) ?? summarizeSource(source, bindings, events, clock);
    const detail = summary.state === 'off' ? t.sourceBody(source) : [summary.state === 'paused' ? stateLabel(summary) : '', facts(summary)].filter(Boolean).join(' · ');
    const switchable = summary.state !== 'off' || (P0_SOURCES as readonly string[]).includes(source);
    if (!switchable) return <ListRow key={source} label={t.source(source)} note={detail || undefined} onPress={() => openSource(source)} />;
    const rowPending = (pending?.kind === 'toggle' || pending?.kind === 'grant') && pending.source === source;
    const on = rowPending ? pending.kind === 'grant' || pending.enabled : summary.state === 'on';
    const hasDetails = summary.state !== 'off' || summary.bindings.length > 0 || summary.waits.length > 0;
    return <ListRow key={source} type="toggle" label={t.source(source)} note={detail || undefined} selected={on}
      onValueChange={() => toggleSource(summary)} onPress={!rowPending && hasDetails ? () => openSource(source) : null} />;
  };

  const privateRows = SOURCE_ROWS.filter(source => isPrivateSource(source, snapshot.status));
  const workRows = SOURCE_ROWS.filter(source => !privateRows.includes(source));
  const otherRows = otherSources(bindings);

  // Everything that waits, as one list: what it is about, why it stopped, and the answers it takes.
  const {proposals, grants, blocked} = snapshot.waiting;
  const allow = (binding: EventBinding): Operation => ({kind: 'answer', id: binding.id, binding, authorization: 'preauthorized'});
  const waitingItems: {id: string; binding: EventBinding; at: number; lines: string[]; title: string; actions: {label: string; operation: Operation}[]}[] = [
    ...grants.map(binding => {
      const content = t.content({binding, events: [], missing: 0}, clock);
      return {id: grantId(binding), binding, at: binding.updatedAt, title: content.title, lines: [content.instructions, t.terms(binding).join(' · ')],
        actions: [{label: t('allowAlways'), operation: allow(binding)},
          {label: t('notNow'), operation: {kind: 'answer', id: binding.id, binding, authorization: 'proposal'} as Operation}]};
    }),
    ...proposals.map(proposal => {
      const {binding, taskId} = proposal, revision = binding.revision;
      const content = t.content({binding, ...proposalEvents(proposal, known)}, clock);
      const yes = (reach: GrantReach): Operation => ({kind: 'confirm', taskId, revision, reach});
      return {id: taskId, binding, at: proposal.createdAt, title: content.title, lines: [content.instructions, ...content.lines.slice(0, 2), [...t.terms(binding), ...content.facts].join(' · ')],
        actions: [...(binding.cron ? [{label: t('allowAlways'), operation: yes('always')}] : []), {label: t(binding.cron ? 'allowOnce' : 'confirm'), operation: yes('once')},
          {label: t(binding.cron ? 'notNow' : 'dismiss'), operation: {kind: 'decline', taskId} as Operation}]};
    }),
    ...blocked.map(({binding, taskId, createdAt, reason}) => {
      const content = t.content({binding, events: [], missing: 0}, clock);
      return {id: taskId, binding, at: createdAt, title: `${content.title} · ${t('blockedTitle')}`, lines: [proposalReason({reason}, language), content.instructions, t.terms(binding).join(' · ')],
        actions: [...(allowingHelps({binding, reason}) ? [{label: t('allowAlways'), operation: allow(binding)}] : []),
          {label: t('gotIt'), operation: {kind: 'acknowledge', taskId} as Operation}]};
    }),
  ];
  // One item shows its actions at once; several stay one row each until opened.
  const waiting = waitingItems.length > 0 && <ListGroup title={t('waitingSection')}>
    {waitingItems.flatMap(item => {
      const alone = waitingItems.length === 1, open = alone || openProposal === item.id;
      const meta = [t.source(item.binding.source), conversation(item.binding.threadId), t.elapsed(elapsedTime(item.at, clock))].join(' · ');
      const row = <ListRow key={item.id} type={alone ? 'info' : 'nav'} label={item.title} note={meta}
        onPress={alone ? undefined : () => setOpenProposal(open ? null : item.id)} />;
      if (!open) return [row];
      return [row, <View key={`${item.id}-body`} testID={`waiting-${item.id}`} style={{paddingBottom: space.standard, gap: space.regular}}>
        {item.lines.filter(Boolean).map((line, index) => <TakuText key={index} variant="caption/12-compact" color="secondary">{line}</TakuText>)}
        <View style={{flexDirection: item.actions.length > 2 ? 'column' : 'row', gap: space.small}}>
          {item.actions.map(({label, operation}, index) => <Button key={label} label={pending && sameOperation(pending, operation) ? t('loading') : label}
            hierarchy={index === 0 ? 'primary' : 'secondary'} fill={item.actions.length <= 2} disabled={busy} onPress={() => void run(operation)} />)}
        </View>
      </View>];
    })}
  </ListGroup>;

  const quietWindow: Window | null = quietDraft ?? (quiet.kind === 'uniform'
    ? {start: quiet.window.start, end: quiet.window.end, ...(quiet.window.timeZone ? {timeZone: quiet.window.timeZone} : {})} : null);
  const quietZone = quiet.kind === 'uniform' ? quiet.window.timeZone : '';
  const quietActive = quietWindow !== null && insideQuietHours(quietWindow, wallClock(clock, quietZone));
  const quietMixed = quiet.kind === 'mixed' && !quietDraft;
  const quietSub = quiet.total === 0 ? t('quietEmpty') : quietMixed ? t('quietMixed', {n: quiet.kind === 'mixed' ? quiet.windows : 0, total: quiet.total})
    : quietWindow ? [t('range', {start: quietWindow.start, end: quietWindow.end}), quietActive ? t('quietActive') : ''].filter(Boolean).join(' · ') : t('quietOff');
  // One switch for every subscription; while it is on, its times are set right below it.
  const quietGroup = <NotedGroup note={quietWindow && !quietMixed
    ? [t('quietOn', {end: quietWindow.end}), quietZone ? t('quietZone', {zone: quietZone}) : ''].filter(Boolean).join(' ') : undefined}>
    {quietMixed ? <ListRow type="info" label={t('quietTitle')} note={quietSub} />
      : <ListRow type="toggle" label={t('quietTitle')} note={quietSub} selected={quietWindow !== null} disabled={busy || quiet.total === 0}
        onValueChange={() => void run({kind: 'quiet', window: quietWindow ? null : DEFAULT_QUIET})} />}
    {quietMixed ? <ListRow type="action" label={t('quietUnify')} disabled={busy} onPress={() => {
      const first = bindings.find(binding => !binding.once && binding.quietHours)?.quietHours;
      void run({kind: 'quiet', window: first ? {start: first.start, end: first.end, ...(first.timeZone ? {timeZone: first.timeZone} : {})} : DEFAULT_QUIET});
    }} /> : null}
    {quietMixed ? <ListRow type="destructive" label={t('quietClear')} disabled={busy} onPress={() => void run({kind: 'quiet', window: null})} /> : null}
    {quietWindow && !quietMixed ? <Stepper label={t('quietFrom')} value={quietWindow.start} lowerLabel={t('quietEarlier')} raiseLabel={t('quietLater')} disabled={busy}
      onLower={() => changeQuiet({...quietWindow, start: shiftClock(quietWindow.start, -QUIET_STEP_MINUTES)})}
      onRaise={() => changeQuiet({...quietWindow, start: shiftClock(quietWindow.start, QUIET_STEP_MINUTES)})} /> : null}
    {quietWindow && !quietMixed ? <Stepper label={t('quietTo')} value={quietWindow.end} lowerLabel={t('quietEarlier')} raiseLabel={t('quietLater')} disabled={busy}
      onLower={() => changeQuiet({...quietWindow, end: shiftClock(quietWindow.end, -QUIET_STEP_MINUTES)})}
      onRaise={() => changeQuiet({...quietWindow, end: shiftClock(quietWindow.end, QUIET_STEP_MINUTES)})} /> : null}
  </NotedGroup>;

  /** One subscription of a source: its switch (when the source has several), then how a wake behaves. */
  const subscription = (binding: EventBinding, several: boolean) => {
    const title = binding.cron ? binding.label || t('scheduleDefault') : binding.label || t.match(binding);
    const where = [conversation(binding.threadId), binding.cron ? t.schedule(binding.cron.expr) : binding.label ? t.match(binding) : '', t(binding.createdBy === 'agent' ? 'byAgent' : 'byYou')]
      .filter(Boolean).join(' · ');
    const counts = [binding.pending ? t.plural('factPendingOne', 'factPending', binding.pending) : '', binding.buffered ? t.plural('factHeldOne', 'factHeld', binding.buffered) : '',
      binding.cron?.nextFireAt && binding.enabled ? t('nextRun', {time: t.moment(binding.cron.nextFireAt, clock)}) : '',
      quiet.kind === 'mixed' && binding.quietHours ? t('quietRange', {start: binding.quietHours.start, end: binding.quietHours.end}) : ''].filter(Boolean).join(' · ');
    const mine = (kind: Operation['kind']) => pending?.kind === kind && 'id' in pending && pending.id === binding.id ? pending : null;
    const enabling = mine('enable'), cadence = mine('cadence'), wake = mine('wake'), permission = mine('permission');
    const enabled = enabling?.kind === 'enable' ? enabling.enabled : binding.enabled;
    const live = binding.source === 'live_tryon';
    const silent = binding.cadence === 'silent_buffer';
    const hint = silent ? t('deliverySilentHint') : binding.cadence === 'batch' ? t('deliveryDigestHint') : t('deliveryNowHint');
    const note = [where, counts].filter(Boolean).join('\n');
    // A schedule always has its own switch: its source has no "on" of its own.
    const ownSwitch = several || Boolean(binding.cron);
    return <View key={binding.id} testID={`subscription-${binding.id}`}>
      <ListGroup>
        {ownSwitch ? <ListRow type="toggle" label={title} note={note} selected={enabled} disabled={busy}
          onValueChange={() => void run({kind: 'enable', id: binding.id, enabled: !binding.enabled})} />
          : <ListRow type="info" label={title} note={note} />}
        {live ? <GroupText>{t('liveChoiceHint')}</GroupText> : null}
        {binding.instructions ? <GroupText>{binding.instructions}</GroupText> : null}
        {/* A schedule fires at its own minute: only how a wake is delivered to a source's events can change. */}
        {!binding.cron && !live ? <Segmented testID={`delivery-${binding.id}`} label={t('deliveryLabel')} disabled={busy} pending={cadence?.kind === 'cadence' ? cadence.cadence : null}
          value={binding.cadence} hint={hint}
          options={[{value: 'immediate', label: t('deliveryNow')}, {value: 'batch', label: t('deliveryDigest')}, {value: 'silent_buffer', label: t('deliverySilent')}]}
          onChange={next => void run({kind: 'cadence', id: binding.id, cadence: next})} /> : null}
        {/* A silent subscription never wakes: there is nothing to ask before, and nothing a wake may do. */}
        {!silent && !live ? <Segmented testID={`wake-${binding.id}`} label={t('wakeLabel')} disabled={busy} pending={wake?.kind === 'wake' ? wake.authorization : null}
          value={binding.authorization === 'preauthorized' ? 'preauthorized' : 'proposal'} hint={t.terms(binding).join(' · ') || undefined}
          options={[{value: 'proposal', label: t('wakeAsk')}, {value: 'preauthorized', label: t('wakeAuto')}]}
          onChange={authorization => void run({kind: 'wake', id: binding.id, authorization})} /> : null}
        {!silent && !live ? <Segmented testID={`permission-${binding.id}`} label={t('permissionLabel')} disabled={busy}
          pending={permission?.kind === 'permission' ? permission.permissionMode : null} value={binding.permissionMode}
          hint={t(binding.permissionMode === 'ask' ? 'permissionAskHint' : 'permissionReadHint')}
          options={[{value: 'readOnly', label: t('permissionRead')}, {value: 'ask', label: t('permissionAsk')}]}
          onChange={permissionMode => void run({kind: 'permission', id: binding.id, permissionMode})} /> : null}
        <ListRow type="destructive" label={t('deleteSubscription')} disabled={busy} onPress={() => setConfirmation({kind: 'delete', id: binding.id})} />
      </ListGroup>
    </View>;
  };

  // A source's page: what it hears, its switch, then each subscription and one-time wait.
  let sourcePage: React.ReactNode = null;
  if (entry) {
    const p0 = (P0_SOURCES as readonly string[]).includes(entry.source);
    const rowPending = (pending?.kind === 'toggle' || pending?.kind === 'grant') && pending.source === entry.source;
    const on = rowPending ? pending.kind === 'grant' || pending.enabled : entry.state === 'on';
    const kind = isSourceRow(entry.source) && entry.source !== 'cron' ? t(isPrivateSource(entry.source, snapshot.status) ? 'privateSource' : 'openSource') : '';
    const lastHeard = entry.source === 'cron' ? facts(entry) : entry.lastEvent
      ? [t('lastEvent', {time: t.elapsed(elapsedTime(entry.lastEvent.receivedAt, clock))}), t.plural('recentOne', 'recent', entry.recent)].join(' · ') : t('noEvents');
    sourcePage = <PageFrame title={t.source(entry.source)} backLabel={back} onBack={closeSheet} preview={PREVIEW}>
      <NotedGroup note={[t.needs(entry.source), lastHeard].filter(Boolean).join('\n') || undefined}>
        {p0 || entry.state !== 'off'
          ? <ListRow type="toggle" label={t.source(entry.source)} note={[kind, t.receives(entry.source)].filter(Boolean).join(' · ')} selected={on} disabled={busy}
            onValueChange={() => toggleSource(entry)} />
          : <ListRow type="info" label={t.source(entry.source)} note={t.receives(entry.source)} />}
      </NotedGroup>
      {failedStrip}
      {entry.bindings.length === 0 && entry.source === 'cron' ? <Note>{t('noSchedules')}</Note> : null}
      {entry.bindings.map(binding => subscription(binding, entry.bindings.length > 1))}
      {entry.waits.length ? <ListGroup title={t('oneTimeWait')}>
        {entry.waits.map(wait => <ListRow key={wait.id} type="info" label={wait.label || t('oneTimeWait')}
          note={[conversation(wait.threadId), wait.expiresAt ? t('until', {time: t.moment(wait.expiresAt, clock)}) : ''].filter(Boolean).join(' · ')} />)}
      </ListGroup> : null}
      {entry.source === 'cron' ? <Button label={t('newSchedule')} icon="plus" hierarchy="secondary" fill disabled={busy} onPress={() => setDraft(emptyDraft())}
        style={{flexBasis: 'auto'}} /> : null}
    </PageFrame>;
  }

  const draftExpr = draft ? scheduleExpr(draft.kind === 'weekly' ? {kind: 'weekly', hour: draft.hour, minute: draft.minute, days: [...draft.days].sort((a, b) => a - b)}
    : {kind: draft.kind, hour: draft.hour, minute: draft.minute}) : '';
  const draftReady = draft !== null && draft.instructions.trim().length > 0 && (draft.kind !== 'weekly' || draft.days.length > 0);
  const composer = draft && <PageFrame title={t('newSchedule')} backLabel={t('close')} onBack={() => setDraft(null)} preview={PREVIEW}>
    <NotedGroup title={t('scheduleWhen')} note={t.schedule(draftExpr)}>
      <Segmented testID="schedule-kind" label={t('scheduleWhen')} value={draft.kind}
        options={[{value: 'daily', label: t('scheduleDaily')}, {value: 'weekdays', label: t('scheduleWeekdays')}, {value: 'weekly', label: t('scheduleWeekly')}]}
        onChange={kind => setDraft({...draft, kind})} />
      {draft.kind === 'weekly' ? <View accessibilityLabel={t('scheduleDays')} style={{flexDirection: 'row', flexWrap: 'wrap', gap: space.small, paddingVertical: space.standard}}>
        {[1, 2, 3, 4, 5, 6, 0].map(day => {
          const on = draft.days.includes(day), name = t(`day.${day}` as Parameters<ProactiveText>[0]);
          return <Pressable key={day} testID={`schedule-day-${day}`} accessibilityRole="checkbox" accessibilityLabel={name} accessibilityState={{checked: on}}
            onPress={() => setDraft({...draft, days: on ? draft.days.filter(item => item !== day) : [...draft.days, day]})}
            style={({pressed}) => ({minWidth: 44, height: size.button.compact, paddingHorizontal: space.regular, borderRadius: radius.full, alignItems: 'center',
              justifyContent: 'center', backgroundColor: on ? colors.actions.primary.background : colors.fills.controlBackground, opacity: pressed ? 0.72 : 1})}>
            <TakuText variant="caption/12-compact" style={{color: on ? colors.labels.onPrimary : colors.labels.primary}}>{name}</TakuText>
          </Pressable>;
        })}
      </View> : null}
      <Stepper label={t('hour')} value={two(draft.hour)} lowerLabel={t('quietEarlier')} raiseLabel={t('quietLater')}
        onLower={() => setDraft({...draft, hour: (draft.hour + 23) % 24})} onRaise={() => setDraft({...draft, hour: (draft.hour + 1) % 24})} />
      <Stepper label={t('minute')} value={two(draft.minute)} lowerLabel={t('quietEarlier')} raiseLabel={t('quietLater')}
        onLower={() => setDraft({...draft, minute: (draft.minute + 55) % 60})} onRaise={() => setDraft({...draft, minute: (draft.minute + 5) % 60})} />
    </NotedGroup>
    <View style={{gap: space.standard}}>
      <TakuText variant="label/16" accessibilityRole="header">{t('scheduleWhat')}</TakuText>
      <TextInput testID="schedule-instructions" value={draft.instructions} onChangeText={instructions => setDraft({...draft, instructions})} multiline maxLength={1000}
        placeholder={t('scheduleWhatHint')} placeholderTextColor={colors.labels.placeholder} accessibilityLabel={t('scheduleWhat')}
        style={{minHeight: 112, borderRadius: radius.cardsAndMenus, backgroundColor: colors.fills.controlBackground, color: colors.labels.primary,
          paddingHorizontal: space.standard, paddingVertical: space.regular, fontSize: 16, lineHeight: 24, textAlignVertical: 'top'}} />
      <TextField testID="schedule-name" value={draft.label} onChangeText={label => setDraft({...draft, label})} maxLength={80}
        placeholder={`${t('scheduleName')} · ${t('scheduleNameHint')}`} accessibilityLabel={t('scheduleName')} />
    </View>
    {failedStrip}
    <Button label={pending?.kind === 'schedule' ? t('loading') : t('scheduleAdd')} hierarchy="primary" fill disabled={!draftReady || busy} style={{flexBasis: 'auto'}}
      onPress={() => void run({kind: 'schedule', expr: draftExpr, label: draft.label.trim(), instructions: draft.instructions.trim()}).then(added => { if (added && mounted.current) setDraft(null); })} />
  </PageFrame>;

  const deleting = confirmation?.kind === 'delete';
  const confirmCopy = confirmation?.kind === 'grant'
    ? {title: t(`grant.${confirmation.source}` as Parameters<ProactiveText>[0]), body: `${t.receives(confirmation.source)} ${t(confirmation.source === 'live_tryon' ? 'liveGrantTail' : 'grantTail')}`, action: t('grantAction')}
    : {title: t('deleteTitle'), body: t('deleteBody'), action: t('deleteAction')};

  const page = composer || (sheetVisible ? sourcePage : null) || <PageFrame title={t('title')} backLabel={back} onBack={exit} preview={PREVIEW}
    scroll={{refreshControl: <RefreshControl refreshing={refreshing} onRefresh={() => void load(true)} colors={[colors.labels.primary]} tintColor={colors.labels.primary} />}}>
    <Note>{t('lead')}</Note>
    {loadError ? <Problem title={t('refreshFailed')} detail={t.error(loadError.code)} retryLabel={t('retry')} onRetry={() => void load()} /> : null}
    {failedStrip}
    {waiting}
    {quietGroup}
    <NotedGroup title={t('privateSection')} note={t('privateNote')}>{privateRows.map(sourceRow)}</NotedGroup>
    <ListGroup title={t('workSection')}>{workRows.map(sourceRow)}</ListGroup>
    {otherRows.length > 0 ? <ListGroup title={t('otherSection')}>{otherRows.map(sourceRow)}</ListGroup> : null}
  </PageFrame>;

  return <>
    {page}
    <Dialog visible={confirmation !== null} title={confirmCopy.title} message={confirmCopy.body} confirmLabel={confirmCopy.action} cancelLabel={t('cancel')}
      destructive={deleting} onConfirm={confirm} onCancel={() => setConfirmation(null)} />
  </>;
}
