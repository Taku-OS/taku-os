/**
 * Proactivity: what can wake Taku without a message from the user, and what is waiting for the
 * user's word. One page over the task service's event bus (docs/proactive-event-bus.md):
 *
 *   - the five first-party sources and schedules, each on, paused or off, with what it last heard;
 *   - the four private sources, which only this surface can switch on, behind an explicit grant;
 *   - quiet hours for every subscription, and per subscription whether it asks first, how it
 *     delivers (right away, as a digest, or silently) and whether a wake may change anything;
 *   - the proposals that are open, to confirm or dismiss here as in the chat.
 *
 * Every switch is a `set`, `authorize`, `delete`, `confirm` or `decline` on the bus, and the page
 * shows what the bus answers. It keeps no setting of its own, so an Agent reading `events/list`
 * sees exactly what the user sees.
 */
import React, {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {
  ActivityIndicator, AppState, BackHandler, Modal, Platform, Pressable, RefreshControl, ScrollView, StyleSheet, Switch, Text, TextInput,
  useWindowDimensions, View,
} from 'react-native';
import {useLocales} from 'expo-localization';
import {useRouter} from 'expo-router';
import {SafeAreaView, useSafeAreaInsets} from 'react-native-safe-area-context';
import {Icon, IconButton, type IconName} from './Icon';
import {sourceIcon} from '../chat/proactiveSource';
import {languageFor} from '../i18n';
import {proactiveTextFor, type ProactiveText} from '../i18n/proactive';
import {closeAgent} from '../native/agent';
import {
  cadenceSpec, createSnapshotGate, defaultBindingSpec, elapsedTime, eventFailure, insideQuietHours, isPrivateSource, isSourceRow, otherSources,
  P0_SOURCES, proposalEvents, quietHoursSpecs, quietHoursState, scheduleExpr, shiftClock, SOURCE_ROWS, summarizeSource, wallClock,
  type EventBinding, type EventCadence, type EventErrorCode, type EventPermissionMode, type EventProposal, type EventRecord, type EventResult,
  type EventStatus, type P0Source, type ProactiveEventsRepository, type SourceSummary,
} from '../model/proactiveEvents';
import {colors, containsChinese, layout, typography, type TypeRole} from '../theme';
import {useTakuFonts} from '../theme/useTakuFonts';

type Snapshot = {status: EventStatus; bindings: EventBinding[]; proposals: EventProposal[]; events: EventRecord[]};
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
  | {kind: 'confirm' | 'decline'; taskId: string};
type Failure = {code: EventErrorCode; message: string};
type Confirmation = {kind: 'grant'; source: P0Source} | {kind: 'delete'; id: string};
type TypeFor = (role: TypeRole, content?: string) => ReturnType<typeof typography>;
type ScheduleDraft = {kind: 'daily' | 'weekdays' | 'weekly'; days: number[]; hour: number; minute: number; label: string; instructions: string};

const DEFAULT_POLL_MS = 10_000;
/** The log read behind "last heard" and the waiting rows: recent enough for a page, light enough to repeat. */
const LOG_LIMIT = 100;
const DEFAULT_QUIET: Window = {start: '22:00', end: '07:00'};
const QUIET_STEP_MINUTES = 30;
/** Lift tints mark which source a row is. They are identity, never status. */
const tints: Record<string, string> = {
  notification: colors.peach, location_arrival: colors.sage, calendar: colors.lavender, subagent: colors.mist, memory_nudge: colors.sand, cron: colors.rose,
};
const emptyDraft = (): ScheduleDraft => ({kind: 'daily', days: [1], hour: 8, minute: 0, label: '', instructions: ''});

/** The DS switch drawing (controls/switch-*.svg): brand track with ink thumb on, content-300 track with white thumb off. */
function TakuSwitch({value, disabled}: {value: boolean; disabled?: boolean}) {
  return <View pointerEvents="none" importantForAccessibility="no-hide-descendants" accessibilityElementsHidden>
    <Switch value={value} disabled={disabled} trackColor={{false: colors.switchOff, true: colors.brand}}
      thumbColor={value ? colors.ink : colors.white} ios_backgroundColor={colors.switchOff} {...webSwitch}/>
  </View>;
}
/** react-native-web paints the "on" thumb from its own prop; the gallery then shows the same drawing as the phone. */
const webSwitch: object = Platform.OS === 'web' ? {activeThumbColor: colors.ink} : {};

function Dot({color}: {color: string}) {
  return <View style={[styles.dot, {backgroundColor: color}]}/>;
}

function SourcePlate({source, size = 40}: {source: string; size?: number}) {
  return <View style={[styles.plate, {width: size, height: size, borderRadius: size >= 48 ? 14 : 12, backgroundColor: tints[source] ?? colors.control}]}
    accessibilityElementsHidden importantForAccessibility="no-hide-descendants">
    <Icon name={sourceIcon(source)} size={size >= 48 ? 24 : layout.glyph}/>
  </View>;
}

function Button({label, tone = 'gray', onPress, disabled, busy, type, testID, icon}: {
  label: string; tone?: 'ink' | 'gray' | 'danger'; onPress: () => void; disabled?: boolean; busy?: boolean; type: TypeFor; testID?: string; icon?: IconName;
}) {
  return <Pressable testID={testID} accessibilityRole="button" accessibilityState={{disabled: Boolean(disabled), busy: Boolean(busy)}} disabled={disabled} onPress={onPress}
    style={({pressed}) => [styles.button, tone === 'ink' && styles.buttonInk, tone === 'danger' && styles.buttonDanger, disabled && styles.dim, pressed && styles.pressed]}>
    {busy ? <ActivityIndicator size="small" color={tone === 'gray' ? colors.ink : colors.white}/>
      : icon ? <Icon name={icon} size={layout.glyph} color={tone === 'gray' ? colors.ink : colors.white}/> : null}
    <Text style={[type('label'), styles.buttonText, tone !== 'gray' && styles.inverse]}>{label}</Text>
  </Pressable>;
}

function FailedStrip({title, detail, retryLabel, onRetry, type}: {title: string; detail?: string; retryLabel: string; onRetry?: () => void; type: TypeFor}) {
  return <View style={styles.failed} accessibilityRole="alert">
    <View style={styles.failedCopy}>
      <View style={styles.inlineStatus}><Dot color={colors.error}/><Text style={type('meta')}>{title}</Text></View>
      {!!detail && <Text style={[type('meta'), styles.secondary]}>{detail}</Text>}
    </View>
    {onRetry && <Pressable accessibilityRole="button" onPress={onRetry} hitSlop={8} style={({pressed}) => [styles.linkButton, pressed && styles.pressed]}>
      <Text style={[type('label'), styles.link]}>{retryLabel}</Text>
    </Pressable>}
  </View>;
}

/** Choices that share the row's width (DS selection buttons); the chosen one sits on the card's surface. */
function Segmented<T extends string>({label, options, value, onChange, disabled, pending, type, testID}: {
  label: string; options: readonly {value: T; label: string}[]; value: T; onChange: (value: T) => void; disabled?: boolean; pending?: T | null; type: TypeFor; testID?: string;
}) {
  return <View accessibilityRole="radiogroup" accessibilityLabel={label} style={styles.segments}>
    {options.map(option => {
      const checked = option.value === value, target = pending === option.value;
      return <Pressable key={option.value} testID={testID ? `${testID}-${option.value}` : undefined} accessibilityRole="radio" accessibilityLabel={option.label}
        accessibilityState={{checked, disabled: Boolean(disabled), busy: target}} disabled={disabled} onPress={() => { if (!checked) onChange(option.value); }}
        style={({pressed}) => [styles.segment, checked && styles.segmentChecked, pressed && styles.pressed]}>
        {target ? <ActivityIndicator size="small" color={colors.ink}/>
          : <Text numberOfLines={1} style={[type('meta', option.label), checked ? styles.segmentTextChecked : styles.secondary]}>{option.label}</Text>}
      </Pressable>;
    })}
  </View>;
}

/** One value moved by two 48 dp steps: no keyboard, so a time is set without leaving the page. */
function Stepper({label, value, lowerLabel, raiseLabel, onLower, onRaise, disabled, type}: {
  label: string; value: string; lowerLabel: string; raiseLabel: string; onLower: () => void; onRaise: () => void; disabled?: boolean; type: TypeFor;
}) {
  return <View style={styles.stepperRow}>
    <Text style={[type('body'), styles.flex]}>{label}</Text>
    <View style={styles.stepper} accessible accessibilityRole="adjustable" accessibilityLabel={label} accessibilityValue={{text: value}}
      accessibilityActions={[{name: 'decrement', label: lowerLabel}, {name: 'increment', label: raiseLabel}]}
      onAccessibilityAction={event => { if (disabled) return; if (event.nativeEvent.actionName === 'increment') onRaise(); else onLower(); }}>
      <IconButton name="minus" label={`${label}. ${lowerLabel}`} onPress={onLower} disabled={disabled}/>
      <Text style={[type('label'), styles.stepperValue]}>{value}</Text>
      <IconButton name="plus" label={`${label}. ${raiseLabel}`} onPress={onRaise} disabled={disabled}/>
    </View>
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
  /** A source whose sheet is open from the start (deep link, gallery). */
  initialSource?: string;
}) {
  const router = useRouter();
  const insets = useSafeAreaInsets();
  const {height: windowHeight} = useWindowDimensions();
  const language = languageFor(useLocales()[0]?.languageTag);
  const zh = language === 'zh';
  const t = useMemo(() => proactiveTextFor(language), [language]);
  const type = useCallback<TypeFor>((role, content) => typography(role, content === undefined ? zh : containsChinese(content)), [zh]);
  const [fonts, fontError] = useTakuFonts();

  const [snapshot, setSnapshot] = useState<Snapshot | null>(null);
  const [loadError, setLoadError] = useState<Failure | null>(null);
  const [actionError, setActionError] = useState<(Failure & {retry: Operation | null}) | null>(null);
  const [pending, setPending] = useState<Operation | null>(null);
  const [refreshing, setRefreshing] = useState(false);
  const [clock, setClock] = useState(now);
  const [main, setMain] = useState<string | null>(null);
  const [titles, setTitles] = useState<ReadonlyMap<string, string>>(() => new Map());
  // The selected source outlives `sheetOpen` so the sheet keeps its content while it slides out.
  const [selected, setSelected] = useState<string | null>(initialSource ?? null);
  const [sheetOpen, setSheetOpen] = useState(Boolean(initialSource));
  const [expanded, setExpanded] = useState<string | null>(null);
  const [confirmation, setConfirmation] = useState<Confirmation | null>(null);
  const [openProposal, setOpenProposal] = useState<string | null>(null);
  const [quietOpen, setQuietOpen] = useState(false);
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
    const proposals = await repository.proposals();
    if (!proposals.ok) return proposals;
    // The log only dates and describes; without it the page still shows every subscription. Other
    // apps' content (payloads) is asked for only when a waiting proposal has events to describe.
    const log = await repository.log(LOG_LIMIT, proposals.value.length > 0);
    return {ok: true, value: {status: status.value, bindings: bindings.value, proposals: proposals.value, events: log.ok ? log.value : latest.current?.events ?? []}};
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
        return binding ? repository.authorize(binding.id, operation.authorization, undefined, binding.revision) : eventFailure('NOT_FOUND');
      }
      case 'permission': {
        const binding = find(operation.id);
        if (!binding || binding.authorization === 'wait') return eventFailure('NOT_FOUND');
        return repository.authorize(binding.id, binding.authorization, operation.permissionMode, binding.revision);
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
        return repository.save({threadId: thread, cron: {expr: operation.expr}, ...(operation.label ? {label: operation.label} : {}), instructions: operation.instructions, ...inherited});
      }
      case 'confirm': return repository.confirm(operation.taskId);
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
    && [...snapshot.bindings, ...snapshot.proposals].some(item => item.threadId !== main);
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
    setExpanded(null);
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

  const header = <View style={styles.header}>
    <IconButton name="arrow_left" label={t('back')} onPress={exit}/>
    <Text accessibilityRole="header" numberOfLines={1} style={[type('heading'), styles.headerTitle]}>{t('title')}</Text>
  </View>;

  if (!fonts && !fontError) return <View style={styles.center}><ActivityIndicator color={colors.ink}/></View>;

  if (!snapshot) return <SafeAreaView style={styles.screen} edges={['top', 'bottom']}>
    {header}
    <View style={styles.center}>
      {loadError ? <View style={styles.stateBlock}>
        <Text style={[type('context'), styles.centerText]}>{t('readFailed')}</Text>
        <Text style={[type('meta'), styles.secondary, styles.centerText]}>{t.error(loadError.code)}</Text>
        <Button label={t('retry')} tone="ink" onPress={() => void load()} type={type}/>
      </View> : <View style={styles.stateBlock}>
        <ActivityIndicator color={colors.ink}/>
        <Text style={[type('meta'), styles.secondary]}>{t('loading')}</Text>
      </View>}
    </View>
  </SafeAreaView>;

  const failedStrip = actionError && <FailedStrip title={t('updateFailed')} detail={t.error(actionError.code)} retryLabel={t('retry')}
    onRetry={actionError.retry ? () => { const retry = actionError.retry; if (retry) void run(retry); } : undefined} type={type}/>;

  const facts = (summary: SourceSummary): string => {
    const parts: string[] = [];
    if (summary.source === 'cron') {
      parts.push(t.plural('scheduleOne', 'schedules', summary.bindings.length));
      if (summary.nextFireAt) parts.push(t('nextRun', {time: t.moment(summary.nextFireAt, clock)}));
      return parts.join(' · ');
    }
    if (summary.bindings.length > 1) parts.push(t.plural('subscriptionOne', 'subscriptions', summary.bindings.length));
    if (summary.state === 'on') {
      parts.push(t(summary.silent ? 'factSilent' : summary.asksFirst ? 'factAsk' : 'factAuto'));
      if (summary.buffered) parts.push(t.plural('factHeldOne', 'factHeld', summary.buffered));
    }
    if (summary.lastEvent) parts.push(t('lastEvent', {time: t.elapsed(elapsedTime(summary.lastEvent.receivedAt, clock))}));
    return parts.join(' · ');
  };

  const sourceRow = (source: string, index: number) => {
    const summary = summaries.get(source) ?? summarizeSource(source, bindings, events, clock);
    const name = t.source(source), body = t.sourceBody(source);
    const rowPending = (pending?.kind === 'toggle' || pending?.kind === 'grant') && pending.source === source;
    const value = rowPending ? pending.kind === 'grant' || pending.enabled : summary.state === 'on';
    const stateLabel = t(summary.state === 'on' ? 'stateOn' : summary.state === 'paused' ? 'statePaused' : 'stateOff');
    const detail = facts(summary);
    // Schedules have nothing to switch on until one exists: the row leads to the sheet instead.
    const switchable = summary.state !== 'off' || (P0_SOURCES as readonly string[]).includes(source);
    return <View key={source} style={[styles.sourceRow, index > 0 && styles.divider]}>
      <Pressable testID={`source-row-${source}`} accessibilityRole="button" accessibilityLabel={`${name}. ${stateLabel}. ${summary.state === 'off' ? body : detail}`}
        onPress={() => openSource(source)} style={({pressed}) => [styles.sourceMain, pressed && styles.pressedRow]}>
        <SourcePlate source={source}/>
        <View style={styles.flexCopy}>
          <Text numberOfLines={1} style={type('label', name)}>{name}</Text>
          {summary.state === 'off' ? <Text style={[type('meta', body), styles.secondary]}>{body}</Text> : <View style={styles.wrapLine}>
            <View style={styles.inlineStatus}>
              <Dot color={summary.state === 'on' ? colors.successDot : colors.muted}/>
              <Text style={type('meta')}>{stateLabel}</Text>
            </View>
            {!!detail && <Text style={[type('meta', detail), styles.secondary, styles.shrink]}>{detail}</Text>}
          </View>}
        </View>
        {!switchable && <Icon name="chevron_right" size={layout.glyph} color={colors.secondary}/>}
      </Pressable>
      {switchable && <Pressable testID={`source-switch-${source}`} accessibilityRole="switch" accessibilityLabel={name} accessibilityHint={body}
        accessibilityState={{checked: value, disabled: busy, busy: rowPending}} disabled={busy} onPress={() => toggleSource(summary)} hitSlop={4}
        style={({pressed}) => [styles.switchSlot, pressed && styles.pressed]}>
        <View style={styles.switchRule}/>
        {rowPending && <ActivityIndicator size="small" color={colors.ink}/>}
        <TakuSwitch value={value} disabled={busy}/>
      </Pressable>}
    </View>;
  };

  const privateRows = SOURCE_ROWS.filter(source => isPrivateSource(source, snapshot.status));
  const workRows = SOURCE_ROWS.filter(source => !privateRows.includes(source));
  const otherRows = otherSources(bindings);

  // One proposal shows its actions at once; several stay one line each until opened, so the
  // sources below are never pushed off the first screen.
  const waiting = snapshot.proposals.length > 0 && <>
    <Text accessibilityRole="header" style={[type('context'), styles.sectionTitle]}>{t('waitingSection')}</Text>
    <View style={styles.card}>
      {snapshot.proposals.map((proposal, index) => {
        const alone = snapshot.proposals.length === 1, open = alone || openProposal === proposal.taskId;
        const content = t.content({binding: proposal.binding, ...proposalEvents(proposal, known)}, clock);
        const meta = [t.source(proposal.binding.source), conversation(proposal.threadId), t.elapsed(elapsedTime(proposal.createdAt, clock))].join(' · ');
        const sending = (pending?.kind === 'confirm' || pending?.kind === 'decline') && pending.taskId === proposal.taskId ? pending.kind : null;
        const detail = [...content.lines.slice(0, 2), content.facts.join(' · ')].filter(Boolean);
        return <View key={proposal.taskId} testID={`waiting-${proposal.taskId}`} style={index > 0 && styles.divider}>
          <Pressable accessibilityRole="button" accessibilityLabel={`${content.title}. ${meta}`} accessibilityState={{expanded: open}} disabled={alone}
            onPress={() => setOpenProposal(open ? null : proposal.taskId)} style={({pressed}) => [styles.listRow, pressed && styles.pressedRow]}>
            <SourcePlate source={proposal.binding.source}/>
            <View style={styles.flexCopy}>
              <Text numberOfLines={open ? 2 : 1} style={type('label', content.title)}>{content.title}</Text>
              <Text numberOfLines={1} style={[type('meta', meta), styles.secondary]}>{meta}</Text>
            </View>
            {!alone && <Icon name={open ? 'chevron_down' : 'chevron_right'} size={layout.glyph} color={colors.secondary}/>}
          </Pressable>
          {open && <View style={styles.waitingBody}>
            {detail.map((line, lineIndex) => <Text key={lineIndex} numberOfLines={2} style={[type('meta', line), styles.secondary]}>{line}</Text>)}
            <View style={styles.pair}>
              <View style={styles.flex}><Button testID={`waiting-confirm-${proposal.taskId}`} label={t('confirm')} tone="ink" disabled={busy} busy={sending === 'confirm'}
                onPress={() => void run({kind: 'confirm', taskId: proposal.taskId})} type={type}/></View>
              <View style={styles.flex}><Button testID={`waiting-dismiss-${proposal.taskId}`} label={t('dismiss')} disabled={busy} busy={sending === 'decline'}
                onPress={() => void run({kind: 'decline', taskId: proposal.taskId})} type={type}/></View>
            </View>
          </View>}
        </View>;
      })}
    </View>
  </>;

  const quietWindow: Window | null = quietDraft ?? (quiet.kind === 'uniform'
    ? {start: quiet.window.start, end: quiet.window.end, ...(quiet.window.timeZone ? {timeZone: quiet.window.timeZone} : {})} : null);
  const quietPending = pending?.kind === 'quiet';
  const quietZone = quiet.kind === 'uniform' ? quiet.window.timeZone : '';
  const quietActive = quietWindow !== null && insideQuietHours(quietWindow, wallClock(clock, quietZone));
  const quietMixed = quiet.kind === 'mixed' && !quietDraft;
  const quietSub = quiet.total === 0 ? t('quietEmpty') : quietMixed ? t('quietMixed', {n: quiet.kind === 'mixed' ? quiet.windows : 0, total: quiet.total})
    : quietWindow ? [t('range', {start: quietWindow.start, end: quietWindow.end}), quietActive ? t('quietActive') : ''].filter(Boolean).join(' · ') : t('quietOff');
  // Like a source's row: the row opens its times, the switch turns it on or off for every subscription.
  const quietCard = <View style={styles.card}>
    <View style={styles.sourceRow}>
      <Pressable testID="quiet-hours" accessibilityRole="button" accessibilityLabel={`${t('quietTitle')}. ${quietSub}`}
        accessibilityState={{expanded: quietOpen && quietWindow !== null, disabled: quietWindow === null || quietMixed}} disabled={quietWindow === null || quietMixed}
        onPress={() => setQuietOpen(!quietOpen)} style={({pressed}) => [styles.sourceMain, pressed && styles.pressedRow]}>
        <View style={[styles.plate, styles.plateNeutral]}><Icon name="notifications_off" size={layout.glyph}/></View>
        <View style={styles.flexCopy}>
          <Text style={type('label')}>{t('quietTitle')}</Text>
          <Text style={[type('meta', quietSub), styles.secondary]}>{quietSub}</Text>
        </View>
      </Pressable>
      {!quietMixed && <Pressable testID="quiet-switch" accessibilityRole="switch" accessibilityLabel={t('quietTitle')}
        accessibilityState={{checked: quietWindow !== null, disabled: busy || quiet.total === 0, busy: quietPending}} disabled={busy || quiet.total === 0} hitSlop={4}
        onPress={() => { if (!quietWindow) setQuietOpen(true); void run({kind: 'quiet', window: quietWindow ? null : DEFAULT_QUIET}); }}
        style={({pressed}) => [styles.switchSlot, pressed && styles.pressed]}>
        <View style={styles.switchRule}/>
        {quietPending && <ActivityIndicator size="small" color={colors.ink}/>}
        <TakuSwitch value={quietWindow !== null} disabled={busy || quiet.total === 0}/>
      </Pressable>}
    </View>
    {quietMixed && <View style={[styles.pair, styles.cardInset]}>
      <View style={styles.flex}><Button testID="quiet-unify" label={t('quietUnify')} disabled={busy}
        onPress={() => { const first = bindings.find(binding => !binding.once && binding.quietHours)?.quietHours;
          void run({kind: 'quiet', window: first ? {start: first.start, end: first.end, ...(first.timeZone ? {timeZone: first.timeZone} : {})} : DEFAULT_QUIET}); }} type={type}/></View>
      <View style={styles.flex}><Button testID="quiet-clear" label={t('quietClear')} disabled={busy} onPress={() => void run({kind: 'quiet', window: null})} type={type}/></View>
    </View>}
    {quietOpen && quietWindow && !quietMixed && <View style={[styles.divider, styles.quietTimes]}>
      <Stepper label={t('quietFrom')} value={quietWindow.start} lowerLabel={t('quietEarlier')} raiseLabel={t('quietLater')} disabled={busy}
        onLower={() => changeQuiet({...quietWindow, start: shiftClock(quietWindow.start, -QUIET_STEP_MINUTES)})}
        onRaise={() => changeQuiet({...quietWindow, start: shiftClock(quietWindow.start, QUIET_STEP_MINUTES)})} type={type}/>
      <Stepper label={t('quietTo')} value={quietWindow.end} lowerLabel={t('quietEarlier')} raiseLabel={t('quietLater')} disabled={busy}
        onLower={() => changeQuiet({...quietWindow, end: shiftClock(quietWindow.end, -QUIET_STEP_MINUTES)})}
        onRaise={() => changeQuiet({...quietWindow, end: shiftClock(quietWindow.end, QUIET_STEP_MINUTES)})} type={type}/>
      <Text style={[type('caption'), styles.secondary]}>{[t('quietOn', {end: quietWindow.end}), quietZone ? t('quietZone', {zone: quietZone}) : ''].filter(Boolean).join(' ')}</Text>
    </View>}
  </View>;

  const subscription = (binding: EventBinding, alone: boolean, index: number) => {
    const open = alone || expanded === binding.id;
    const title = binding.cron ? binding.label || t('scheduleDefault') : binding.label || t.match(binding);
    const where = [conversation(binding.threadId), binding.cron ? t.schedule(binding.cron.expr) : binding.label ? t.match(binding) : '', t(binding.createdBy === 'agent' ? 'byAgent' : 'byYou')]
      .filter(Boolean).join(' · ');
    const counts = [binding.pending ? t.plural('factPendingOne', 'factPending', binding.pending) : '', binding.buffered ? t.plural('factHeldOne', 'factHeld', binding.buffered) : '',
      binding.cron?.nextFireAt && binding.enabled ? t('nextRun', {time: t.moment(binding.cron.nextFireAt, clock)}) : '',
      quiet.kind === 'mixed' && binding.quietHours ? t('quietRange', {start: binding.quietHours.start, end: binding.quietHours.end}) : ''].filter(Boolean).join(' · ');
    const mine = (kind: Operation['kind']) => pending?.kind === kind && 'id' in pending && pending.id === binding.id ? pending : null;
    const enabling = mine('enable'), cadence = mine('cadence'), wake = mine('wake'), permission = mine('permission');
    const enabled = enabling?.kind === 'enable' ? enabling.enabled : binding.enabled;
    const silent = binding.cadence === 'silent_buffer';
    const hint = silent ? t('deliverySilentHint') : binding.cadence === 'batch' ? t('deliveryDigestHint') : t('deliveryNowHint');
    return <View key={binding.id} testID={`subscription-${binding.id}`} style={[styles.subscription, index > 0 && styles.subscriptionGap]}>
      <View style={styles.subscriptionHead}>
        <Pressable accessibilityRole="button" accessibilityLabel={`${title}. ${where}. ${t(open ? 'hideOptions' : 'showOptions')}`} accessibilityState={{expanded: open}}
          disabled={alone} onPress={() => setExpanded(open ? null : binding.id)} style={({pressed}) => [styles.subscriptionMain, pressed && styles.pressedRow]}>
          <View style={styles.flexCopy}>
            <Text numberOfLines={2} style={type('label', title)}>{title}</Text>
            <Text style={[type('meta', where), styles.secondary]}>{where}</Text>
            {!!counts && <Text style={[type('meta', counts), styles.secondary]}>{counts}</Text>}
          </View>
          {!alone && <Icon name={open ? 'chevron_down' : 'chevron_right'} size={layout.glyph} color={colors.secondary}/>}
        </Pressable>
        <Pressable testID={`subscription-switch-${binding.id}`} accessibilityRole="switch" accessibilityLabel={title}
          accessibilityState={{checked: enabled, disabled: busy, busy: enabling !== null}} disabled={busy}
          onPress={() => void run({kind: 'enable', id: binding.id, enabled: !binding.enabled})} hitSlop={4} style={({pressed}) => [styles.switchSlot, pressed && styles.pressed]}>
          <View style={styles.switchRule}/>
          {enabling !== null && <ActivityIndicator size="small" color={colors.ink}/>}
          <TakuSwitch value={enabled} disabled={busy}/>
        </Pressable>
      </View>
      {open && <View style={[styles.divider, styles.options]}>
        {!!binding.instructions && <Text style={[type('meta', binding.instructions), styles.secondary]}>{binding.instructions}</Text>}
        {/* A schedule fires at its own minute: only how a wake is delivered to a source's events can change. */}
        {!binding.cron && <View style={styles.option}>
          <Text style={[type('caption'), styles.secondary]}>{t('deliveryLabel')}</Text>
          <Segmented testID={`delivery-${binding.id}`} label={t('deliveryLabel')} type={type} disabled={busy} pending={cadence?.kind === 'cadence' ? cadence.cadence : null}
            value={binding.cadence}
            options={[{value: 'immediate', label: t('deliveryNow')}, {value: 'batch', label: t('deliveryDigest')}, {value: 'silent_buffer', label: t('deliverySilent')}]}
            onChange={next => void run({kind: 'cadence', id: binding.id, cadence: next})}/>
          <Text style={[type('caption', hint), styles.secondary]}>{hint}</Text>
        </View>}
        {/* A silent subscription never wakes: there is nothing to ask before, and nothing a wake may do. */}
        {!silent && <View style={styles.option}>
          <Text style={[type('caption'), styles.secondary]}>{t('wakeLabel')}</Text>
          <Segmented testID={`wake-${binding.id}`} label={t('wakeLabel')} type={type} disabled={busy} pending={wake?.kind === 'wake' ? wake.authorization : null}
            value={binding.authorization === 'preauthorized' ? 'preauthorized' : 'proposal'}
            options={[{value: 'proposal', label: t('wakeAsk')}, {value: 'preauthorized', label: t('wakeAuto')}]}
            onChange={authorization => void run({kind: 'wake', id: binding.id, authorization})}/>
        </View>}
        {!silent && <View style={styles.option}>
          <Text style={[type('caption'), styles.secondary]}>{t('permissionLabel')}</Text>
          <Segmented testID={`permission-${binding.id}`} label={t('permissionLabel')} type={type} disabled={busy} pending={permission?.kind === 'permission' ? permission.permissionMode : null}
            value={binding.permissionMode} options={[{value: 'readOnly', label: t('permissionRead')}, {value: 'ask', label: t('permissionAsk')}]}
            onChange={permissionMode => void run({kind: 'permission', id: binding.id, permissionMode})}/>
          <Text style={[type('caption'), styles.secondary]}>{t(binding.permissionMode === 'ask' ? 'permissionAskHint' : 'permissionReadHint')}</Text>
        </View>}
        <Pressable testID={`subscription-delete-${binding.id}`} accessibilityRole="button" accessibilityState={{disabled: busy}} disabled={busy}
          onPress={() => setConfirmation({kind: 'delete', id: binding.id})} hitSlop={4} style={({pressed}) => [styles.deleteLink, pressed && styles.pressed]}>
          <Text style={[type('label'), styles.danger]}>{t('deleteSubscription')}</Text>
        </Pressable>
      </View>}
    </View>;
  };

  const sheet = entry && <View style={[styles.sheet, {maxHeight: windowHeight * 0.9, paddingBottom: Math.max(insets.bottom, 16)}]}>
    <View style={styles.grabber}/>
    <View style={styles.sheetHeader}>
      <SourcePlate source={entry.source} size={48}/>
      <View style={styles.flexCopy}>
        <Text accessibilityRole="header" style={type('context', t.source(entry.source))}>{t.source(entry.source)}</Text>
        <Text style={[type('caption'), styles.secondary]}>
          {[isSourceRow(entry.source) && entry.source !== 'cron' ? t(isPrivateSource(entry.source, snapshot.status) ? 'privateSource' : 'openSource') : '',
            t(entry.state === 'on' ? 'stateOn' : entry.state === 'paused' ? 'statePaused' : 'stateOff')].filter(Boolean).join(' · ')}
        </Text>
      </View>
      <IconButton name="close" label={t('close')} onPress={closeSheet}/>
    </View>
    <ScrollView style={styles.sheetScroll} contentContainerStyle={styles.sheetBody} keyboardShouldPersistTaps="handled">
      <View style={styles.receives}>
        <Text style={type('meta', t.receives(entry.source))}>{t.receives(entry.source)}</Text>
        {!!t.needs(entry.source) && <Text style={[type('meta', t.needs(entry.source)), styles.secondary]}>{t.needs(entry.source)}</Text>}
      </View>
      {entry.bindings.length === 0 && entry.source !== 'cron' && <View style={styles.emptyCard}>
        <Text style={[type('label'), styles.centerText]}>{t('notOn')}</Text>
        {(P0_SOURCES as readonly string[]).includes(entry.source) && <Button testID="sheet-turn-on" label={t('turnOn')} tone="ink" disabled={busy}
          busy={pending?.kind === 'grant' && pending.source === entry.source} onPress={() => toggleSource(entry)} type={type}/>}
      </View>}
      {entry.bindings.length === 0 && entry.source === 'cron' && <View style={styles.emptyCard}>
        <Text style={[type('label'), styles.centerText]}>{t('noSchedules')}</Text>
      </View>}
      {entry.bindings.map((binding, index) => subscription(binding, entry.bindings.length === 1, index))}
      {entry.waits.map(wait => <View key={wait.id} style={styles.subscription}>
        <View style={styles.waitRow}>
          <Text numberOfLines={2} style={type('label', wait.label || t('oneTimeWait'))}>{wait.label || t('oneTimeWait')}</Text>
          <Text style={[type('meta'), styles.secondary]}>
            {[conversation(wait.threadId), wait.label ? t('oneTimeWait') : '', wait.expiresAt ? t('until', {time: t.moment(wait.expiresAt, clock)}) : ''].filter(Boolean).join(' · ')}
          </Text>
        </View>
      </View>)}
      {failedStrip}
      {entry.source === 'cron' && <Button testID="new-schedule" label={t('newSchedule')} icon="plus" disabled={busy} onPress={() => setDraft(emptyDraft())} type={type}/>}
      {entry.source !== 'cron' && <Text style={[type('caption'), styles.secondary]}>
        {entry.lastEvent ? [t('lastEvent', {time: t.elapsed(elapsedTime(entry.lastEvent.receivedAt, clock))}), t.plural('recentOne', 'recent', entry.recent)].join(' · ') : t('noEvents')}
      </Text>}
    </ScrollView>
  </View>;

  const draftExpr = draft ? scheduleExpr(draft.kind === 'weekly' ? {kind: 'weekly', hour: draft.hour, minute: draft.minute, days: [...draft.days].sort((a, b) => a - b)}
    : {kind: draft.kind, hour: draft.hour, minute: draft.minute}) : '';
  const draftReady = draft !== null && draft.instructions.trim().length > 0 && (draft.kind !== 'weekly' || draft.days.length > 0);
  const composer = draft && <SafeAreaView style={styles.screen} edges={['top', 'bottom']}>
    <View style={styles.header}>
      <IconButton name="close" label={t('close')} onPress={() => setDraft(null)}/>
      <Text accessibilityRole="header" numberOfLines={1} style={[type('heading'), styles.headerTitle]}>{t('newSchedule')}</Text>
    </View>
    <ScrollView contentContainerStyle={styles.content} keyboardShouldPersistTaps="handled">
      <Text accessibilityRole="header" style={[type('context'), styles.sectionTitle]}>{t('scheduleWhen')}</Text>
      <View style={[styles.card, styles.cardInset, styles.composerBlock]}>
        <Segmented testID="schedule-kind" label={t('scheduleWhen')} type={type} value={draft.kind}
          options={[{value: 'daily', label: t('scheduleDaily')}, {value: 'weekdays', label: t('scheduleWeekdays')}, {value: 'weekly', label: t('scheduleWeekly')}]}
          onChange={kind => setDraft({...draft, kind})}/>
        {draft.kind === 'weekly' && <View accessibilityLabel={t('scheduleDays')} style={styles.days}>
          {[1, 2, 3, 4, 5, 6, 0].map(day => {
            const on = draft.days.includes(day), name = t(`day.${day}` as Parameters<ProactiveText>[0]);
            return <Pressable key={day} testID={`schedule-day-${day}`} accessibilityRole="checkbox" accessibilityLabel={name} accessibilityState={{checked: on}}
              onPress={() => setDraft({...draft, days: on ? draft.days.filter(item => item !== day) : [...draft.days, day]})}
              style={({pressed}) => [styles.day, on && styles.dayOn, pressed && styles.pressed]}>
              <Text style={[type('meta', name), on && styles.inverse]}>{name}</Text>
            </Pressable>;
          })}
        </View>}
        <Stepper label={t('hour')} value={two(draft.hour)} lowerLabel={t('quietEarlier')} raiseLabel={t('quietLater')}
          onLower={() => setDraft({...draft, hour: (draft.hour + 23) % 24})} onRaise={() => setDraft({...draft, hour: (draft.hour + 1) % 24})} type={type}/>
        <Stepper label={t('minute')} value={two(draft.minute)} lowerLabel={t('quietEarlier')} raiseLabel={t('quietLater')}
          onLower={() => setDraft({...draft, minute: (draft.minute + 55) % 60})} onRaise={() => setDraft({...draft, minute: (draft.minute + 5) % 60})} type={type}/>
        <Text style={[type('meta'), styles.secondary]}>{t.schedule(draftExpr)}</Text>
      </View>
      <Text accessibilityRole="header" style={[type('context'), styles.sectionTitle]}>{t('scheduleWhat')}</Text>
      <TextInput testID="schedule-instructions" value={draft.instructions} onChangeText={instructions => setDraft({...draft, instructions})} multiline maxLength={1000}
        placeholder={t('scheduleWhatHint')} placeholderTextColor={colors.secondary} accessibilityLabel={t('scheduleWhat')}
        style={[type('body', draft.instructions || undefined), styles.field, styles.fieldTall]}/>
      <TextInput testID="schedule-name" value={draft.label} onChangeText={label => setDraft({...draft, label})} maxLength={80}
        placeholder={`${t('scheduleName')} · ${t('scheduleNameHint')}`} placeholderTextColor={colors.secondary} accessibilityLabel={t('scheduleName')}
        style={[type('body', draft.label || undefined), styles.field]}/>
      {failedStrip}
      <Button testID="schedule-add" label={t('scheduleAdd')} tone="ink" disabled={!draftReady || busy} busy={pending?.kind === 'schedule'} type={type}
        onPress={() => void run({kind: 'schedule', expr: draftExpr, label: draft.label.trim(), instructions: draft.instructions.trim()}).then(added => { if (added && mounted.current) setDraft(null); })}/>
    </ScrollView>
  </SafeAreaView>;

  const deleting = confirmation?.kind === 'delete';
  const confirmCopy = confirmation?.kind === 'grant'
    ? {title: t(`grant.${confirmation.source}` as Parameters<ProactiveText>[0]), body: `${t.receives(confirmation.source)} ${t('grantTail')}`, action: t('grantAction')}
    : {title: t('deleteTitle'), body: t('deleteBody'), action: t('deleteAction')};

  return <SafeAreaView style={styles.screen} edges={['top', 'bottom']}>
    {header}
    <ScrollView contentContainerStyle={styles.content} keyboardShouldPersistTaps="handled"
      refreshControl={<RefreshControl refreshing={refreshing} onRefresh={() => void load(true)} colors={[colors.ink]} tintColor={colors.ink}/>}>
      <Text style={[type('meta'), styles.secondary]}>{t('lead')}</Text>
      {loadError && <FailedStrip title={t('refreshFailed')} detail={t.error(loadError.code)} retryLabel={t('retry')} onRetry={() => void load()} type={type}/>}
      {!sheetVisible && !draft && failedStrip}
      {waiting}
      {quietCard}
      <View style={styles.sectionHeader}>
        <Text accessibilityRole="header" style={[type('context'), styles.shrink]}>{t('privateSection')}</Text>
        <Text style={[type('meta'), styles.secondary]}>{t('privateNote')}</Text>
      </View>
      <View style={styles.card}>{privateRows.map(sourceRow)}</View>
      <Text accessibilityRole="header" style={[type('context'), styles.sectionTitle]}>{t('workSection')}</Text>
      <View style={styles.card}>{workRows.map(sourceRow)}</View>
      {otherRows.length > 0 && <>
        <Text accessibilityRole="header" style={[type('context'), styles.sectionTitle]}>{t('otherSection')}</Text>
        <View style={styles.card}>{otherRows.map(sourceRow)}</View>
      </>}
    </ScrollView>
    <Modal visible={sheetVisible} transparent animationType="slide" onRequestClose={closeSheet} statusBarTranslucent>
      <View style={styles.overlay}>
        <Pressable style={styles.flex} accessibilityRole="button" accessibilityLabel={t('close')} onPress={closeSheet}/>
        {sheet}
      </View>
    </Modal>
    <Modal visible={draft !== null} animationType="slide" onRequestClose={() => setDraft(null)}>{composer}</Modal>
    <Modal visible={confirmation !== null} transparent animationType="fade" onRequestClose={() => setConfirmation(null)} statusBarTranslucent>
      <View style={[styles.overlay, styles.dialogOverlay]}>
        <View style={styles.dialog} accessibilityViewIsModal>
          <Text accessibilityRole="header" style={type('context')}>{confirmCopy.title}</Text>
          <Text style={[type('body'), styles.secondary]}>{confirmCopy.body}</Text>
          <View style={styles.dialogActions}>
            <View style={styles.flex}><Button label={t('cancel')} onPress={() => setConfirmation(null)} type={type}/></View>
            <View style={styles.flex}><Button testID="confirm-dialog" label={confirmCopy.action} tone={deleting ? 'danger' : 'ink'} onPress={confirm} type={type}/></View>
          </View>
        </View>
      </View>
    </Modal>
  </SafeAreaView>;
}

const styles = StyleSheet.create({
  screen: {flex: 1, backgroundColor: colors.page},
  center: {flex: 1, alignItems: 'center', justifyContent: 'center', backgroundColor: colors.page, paddingHorizontal: layout.gutter},
  flex: {flex: 1},
  header: {minHeight: 64, flexDirection: 'row', alignItems: 'center', paddingHorizontal: 4, gap: 4},
  headerTitle: {flex: 1, minWidth: 0},
  content: {paddingHorizontal: layout.gutter, paddingBottom: 40, gap: 12},
  stateBlock: {alignItems: 'center', gap: 12, maxWidth: 320},
  centerText: {textAlign: 'center'},
  secondary: {color: colors.secondary},
  inverse: {color: colors.white},
  danger: {color: colors.error},
  shrink: {flexShrink: 1},
  sectionTitle: {marginTop: 12},
  sectionHeader: {marginTop: 12, flexDirection: 'row', alignItems: 'baseline', justifyContent: 'space-between', gap: 12},
  card: {backgroundColor: colors.surface, borderRadius: layout.radius, overflow: 'hidden'},
  cardInset: {paddingHorizontal: layout.gutter, paddingBottom: layout.gutter},
  divider: {borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: colors.border},
  pressed: {opacity: 0.72},
  pressedRow: {backgroundColor: colors.subtle},
  dim: {opacity: 0.38},
  flexCopy: {flex: 1, minWidth: 0, gap: 2},
  wrapLine: {flexDirection: 'row', alignItems: 'center', flexWrap: 'wrap', columnGap: 8, rowGap: 2},
  inlineStatus: {flexDirection: 'row', alignItems: 'center', gap: 6},
  dot: {width: 8, height: 8, borderRadius: 4},
  plate: {alignItems: 'center', justifyContent: 'center', width: 40, height: 40, borderRadius: 12},
  plateNeutral: {backgroundColor: colors.control},
  listRow: {minHeight: 72, paddingHorizontal: layout.gutter, paddingVertical: 12, flexDirection: 'row', alignItems: 'center', gap: layout.gap},
  sourceRow: {flexDirection: 'row', alignItems: 'stretch'},
  sourceMain: {flex: 1, minWidth: 0, minHeight: 72, paddingLeft: layout.gutter, paddingRight: 8, paddingVertical: 12, flexDirection: 'row', alignItems: 'center', gap: layout.gap},
  switchSlot: {minWidth: 64, minHeight: layout.touch, paddingRight: layout.gutter, flexDirection: 'row', alignItems: 'center', justifyContent: 'flex-end', gap: layout.gap},
  switchRule: {width: StyleSheet.hairlineWidth, height: 24, backgroundColor: colors.border},
  waitingBody: {paddingHorizontal: layout.gutter, paddingBottom: layout.gutter, gap: 8},
  pair: {flexDirection: 'row', gap: 8},
  quietTimes: {paddingHorizontal: layout.gutter, paddingTop: 4, paddingBottom: layout.gap, gap: 4},
  stepperRow: {minHeight: layout.touch, flexDirection: 'row', alignItems: 'center', gap: layout.gap},
  stepper: {flexDirection: 'row', alignItems: 'center'},
  stepperValue: {minWidth: 56, textAlign: 'center', fontVariant: ['tabular-nums']},
  segments: {flexDirection: 'row', gap: 2, padding: 2, borderRadius: 10, backgroundColor: colors.control},
  segment: {flex: 1, minHeight: 40, paddingHorizontal: 8, borderRadius: 8, alignItems: 'center', justifyContent: 'center'},
  segmentChecked: {backgroundColor: colors.surface},
  segmentTextChecked: {color: colors.ink},
  button: {minHeight: layout.touch, borderRadius: layout.buttonRadius, paddingVertical: 12, paddingHorizontal: layout.gutter,
    flexDirection: 'row', gap: 8, alignItems: 'center', justifyContent: 'center', backgroundColor: colors.control},
  buttonInk: {backgroundColor: colors.ink},
  buttonDanger: {backgroundColor: colors.error},
  buttonText: {color: colors.ink, textAlign: 'center'},
  failed: {backgroundColor: colors.errorSurface, borderRadius: 12, paddingVertical: 12, paddingLeft: layout.gutter, paddingRight: 8,
    flexDirection: 'row', alignItems: 'center', gap: 8},
  failedCopy: {flex: 1, minWidth: 0, gap: 2},
  linkButton: {minHeight: layout.touch, paddingHorizontal: 8, justifyContent: 'center'},
  link: {color: colors.ink, textDecorationLine: 'underline'},
  overlay: {flex: 1, justifyContent: 'flex-end', backgroundColor: colors.overlay},
  sheet: {backgroundColor: colors.surface, borderTopLeftRadius: 24, borderTopRightRadius: 24, paddingTop: 8},
  grabber: {width: 36, height: 4, borderRadius: 2, alignSelf: 'center', backgroundColor: colors.switchOff, marginBottom: 4},
  sheetHeader: {flexDirection: 'row', alignItems: 'flex-start', gap: layout.gap, paddingLeft: layout.gutter, paddingRight: 4, paddingTop: 8},
  sheetScroll: {flexGrow: 0, flexShrink: 1},
  sheetBody: {paddingHorizontal: layout.gutter, paddingTop: layout.gutter, paddingBottom: 8, gap: layout.gap},
  receives: {backgroundColor: colors.subtle, borderRadius: 12, padding: layout.gap, gap: 4},
  emptyCard: {borderRadius: 12, borderWidth: StyleSheet.hairlineWidth, borderColor: colors.border, padding: 20, alignItems: 'stretch', gap: 12},
  subscription: {borderRadius: 12, borderWidth: StyleSheet.hairlineWidth, borderColor: colors.border, overflow: 'hidden'},
  subscriptionGap: {marginTop: 0},
  subscriptionHead: {flexDirection: 'row', alignItems: 'stretch'},
  subscriptionMain: {flex: 1, minWidth: 0, minHeight: 72, paddingLeft: layout.gap, paddingRight: 8, paddingVertical: 12, flexDirection: 'row', alignItems: 'center', gap: layout.gap},
  waitRow: {paddingHorizontal: layout.gap, paddingVertical: 12, gap: 2},
  options: {paddingHorizontal: layout.gap, paddingTop: layout.gap, paddingBottom: 4, gap: layout.gutter},
  option: {gap: 6},
  deleteLink: {minHeight: layout.touch, justifyContent: 'center', alignSelf: 'flex-start'},
  composerBlock: {paddingTop: layout.gutter, gap: layout.gap},
  days: {flexDirection: 'row', flexWrap: 'wrap', gap: 8},
  day: {minHeight: 40, minWidth: 48, borderRadius: 20, paddingHorizontal: 12, alignItems: 'center', justifyContent: 'center', backgroundColor: colors.control},
  dayOn: {backgroundColor: colors.ink},
  field: {minHeight: layout.touch, borderRadius: 12, borderWidth: 1, borderColor: colors.border, backgroundColor: colors.surface, paddingHorizontal: 14, paddingVertical: 12, color: colors.ink},
  fieldTall: {minHeight: 96, textAlignVertical: 'top'},
  dialogOverlay: {justifyContent: 'center', paddingHorizontal: layout.gutter},
  dialog: {backgroundColor: colors.surface, borderRadius: layout.radius, padding: 20, gap: layout.gap, maxWidth: 440, width: '100%', alignSelf: 'center'},
  dialogActions: {flexDirection: 'row', gap: 8, marginTop: 8},
});
