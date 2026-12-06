/**
 * Connecting an environment (Direction A): Connect → Pairing → Connected. The phone makes the one-time
 * code; the user's own agent installs the Taku bridge with it, or the user types the bridge's
 * address and code, or scans its QR. Nothing is paired until `POST /api/pair/confirm` succeeds.
 */
import React, {useCallback, useEffect, useRef, useState} from 'react';
import {ActivityIndicator, Pressable, StyleSheet, Text, TextInput, View, type LayoutChangeEvent, type ScrollView} from 'react-native';
import * as Clipboard from 'expo-clipboard';
import {CameraView, useCameraPermissions} from 'expo-camera';
import {DEFAULT_BRIDGE_URL, normalizeBaseUrl, parsePairingQr, providerName, type BridgeInfo, type BridgeProject, type Provider} from './contract.ts';
import {BridgeError} from './client.ts';
import {Icon, ProviderTile} from './icons';
import {discoverComputer, pairComputer, relayPair, requestNotifications} from './native.ts';
import {discoveryCode, isRejectedPairingCode, watchPairingDiscovery} from './pairing.ts';
import {steward, useSteward} from './store.ts';
import {Dot, PillButton, Toggle, ink, type, ui} from './ui';

const CODE_LIFETIME_MS = 10 * 60_000;
const ALL = '*all*';

export function newPairingCode(random: () => number = secureRandom): string {
  let code = '';
  for (let i = 0; i < 6; i++) code += String(Math.floor(random() * 10) % 10);
  return code;
}

function secureRandom(): number {
  const crypto = (globalThis as {crypto?: {getRandomValues?: (array: Uint32Array) => Uint32Array}}).crypto;
  if (crypto?.getRandomValues) return crypto.getRandomValues(new Uint32Array(1))[0] / 0x100000000;
  return Math.random();
}

export const setupPrompt = (code: string): string =>
  `Set up the Taku bridge in this environment so my phone can follow and steer my Codex and Claude Code sessions. ` +
  `Install it as a background service, pair it with code ${code.slice(0, 3)} ${code.slice(3)}, then ask me which project folders to share.`;

type Step =
  | {kind: 'connect'}
  | {kind: 'pairing'; baseUrl: string; info: BridgeInfo; code: string}
  | {kind: 'connected'; computerId: string};

function pairError(error: unknown): string {
  const code = error instanceof BridgeError ? error.code : '';
  if (isRejectedPairingCode(error)) {
    return 'That code didn’t match. Check the code in your environment, or start again.';
  }
  if (code === 'PAIRING_INACTIVE' || code === 'PAIRING_CLOSED') return 'Pairing isn’t open in that environment. Ask your agent to start pairing again.';
  if (code === 'UNREACHABLE' || code === 'TIMEOUT') return 'The environment didn’t answer. Check the address and try again.';
  return error instanceof Error && error.message ? error.message : 'Pairing didn’t finish. Try again.';
}

type OnboardingViewport = {
  scroll: React.RefObject<React.ComponentRef<typeof ScrollView> | null>;
  viewportHeight: number;
  keyboardVisible: boolean;
};

function usePairingCard({scroll, viewportHeight, keyboardVisible}: OnboardingViewport) {
  const card = useRef<React.ComponentRef<typeof View>>(null);
  const [focused, setFocused] = useState(false);
  const [cardHeight, setCardHeight] = useState(0);
  useEffect(() => {
    if (!focused || !keyboardVisible || !viewportHeight || !cardHeight) return;
    const container = scroll.current?.getInnerViewRef();
    if (!container) return;
    let active = true;
    card.current?.measureLayout(container, (_x, y) => {
      if (active) scroll.current?.scrollTo({y: Math.max(0, y - 8), animated: true});
    });
    return () => { active = false; };
  }, [cardHeight, focused, keyboardVisible, scroll, viewportHeight]);
  return {
    cardProps: {ref: card, collapsable: false, onLayout: (event: LayoutChangeEvent) => setCardHeight(event.nativeEvent.layout.height)},
    inputProps: {onFocus: () => setFocused(true), onBlur: () => setFocused(false)},
  };
}

export function Onboarding({initial, onDone, onPaired, onRelay, ...viewport}: OnboardingViewport & {
  initial?: {computerId: string}; onDone: () => void; onPaired?: (computerId: string) => void; onRelay?: () => void;
}) {
  const [step, setStep] = useState<Step>(initial ? {kind: 'connected', computerId: initial.computerId} : {kind: 'connect'});
  const [dismissed, setDismissed] = useState<ReadonlySet<string>>(() => new Set());
  const found = useCallback((baseUrl: string, info: BridgeInfo, code: string) => setStep({kind: 'pairing', baseUrl, info, code}), []);
  return <View style={{flex: 1}}>
    {step.kind === 'connect' ? <ConnectStep dismissed={dismissed} onFound={found} onRelay={onRelay} viewport={viewport}/>
      : step.kind === 'pairing' ? <PairingStep {...step} viewport={viewport} onBack={() => {
        setDismissed(current => new Set([...current, step.info.computerId]));
        setStep({kind: 'connect'});
      }}
        onPaired={computerId => { setStep({kind: 'connected', computerId}); onPaired?.(computerId); }}/>
      : <ConnectedStep computerId={step.computerId} onAddAnother={() => setStep({kind: 'connect'})} onDone={onDone}/>}
  </View>;
}

// ---- Connect ------------------------------------------------------------------------------

function ConnectStep({dismissed, onFound, onRelay, viewport}: {
  dismissed: ReadonlySet<string>; onFound: (baseUrl: string, info: BridgeInfo, code: string) => void; onRelay?: () => void; viewport: OnboardingViewport;
}) {
  const [code, setCode] = useState(() => newPairingCode());
  const [issuedAt, setIssuedAt] = useState(() => Date.now());
  const [copiedCode, setCopiedCode] = useState('');
  const copied = copiedCode === code;
  const [manual, setManual] = useState(false);
  const [scanning, setScanning] = useState(false);
  const computers = useSteward(state => state.computers);
  const [ready, setReady] = useState<BridgeInfo | null>(null);
  // A one-time code expires; a new one replaces it rather than being reused.
  useEffect(() => {
    const timer = setInterval(() => {
      if (Date.now() - issuedAt < CODE_LIFETIME_MS) return;
      setCode(newPairingCode()); setIssuedAt(Date.now()); setCopiedCode('');
    }, 15_000);
    return () => clearInterval(timer);
  }, [issuedAt]);
  useEffect(() => {
    if (manual || scanning) return;
    return watchPairingDiscovery(() => discoverComputer(DEFAULT_BRIDGE_URL, 2500), info => {
      const pairingCode = info ? discoveryCode(info, copied ? code : '', dismissed, computers) : undefined;
      if (info && pairingCode) {
        onFound(DEFAULT_BRIDGE_URL, info, pairingCode);
        return true;
      }
      setReady(pairingCode === '' ? info : null);
      return false;
    }, copied ? () => { setCopiedCode(''); setManual(true); } : undefined);
  }, [code, copied, dismissed, onFound, computers, manual, scanning]);
  const copy = async () => {
    if (await Clipboard.setStringAsync(setupPrompt(code))) setCopiedCode(code);
  };
  if (scanning) return <QrScanner onCancel={() => setScanning(false)} onCode={async (baseUrl, scanned) => {
    setScanning(false);
    const info = await discoverComputer(baseUrl, 4000).catch(() => null);
    if (info) onFound(baseUrl, info, scanned);
  }}/>;
  return <View>
    <View style={{marginTop: 22, marginHorizontal: 2}}>
      <View style={[ui.row, {gap: 6}]}>
        <ProviderTile provider="codex" size={32}/>
        <ProviderTile provider="claude" size={32}/>
      </View>
      <Text style={[type(30, 'display', ink.primary, 1.08), {marginTop: 16}]}>Follow your agents from your phone.</Text>
    </View>
    <View style={[ui.card, {marginTop: 18}]}>
      <View style={[ui.row, {gap: 8}]}>
        <Icon name="sparkles" size={20}/>
        <Text style={[type(16, 'medium'), {flex: 1}]}>Let your agent set it up</Text>
        <Text style={type(12, 'medium', ink.tertiary, 1.3)}>Fastest</Text>
      </View>
      <View style={styles.prompt}>
        <Text style={type(12.5, 'mono', '#2C3440', 1.55)}>
          Set up the <Text style={styles.bold}>Taku bridge</Text> in this environment so my phone can follow and steer my Codex and Claude Code sessions.
          Install it as a background service, pair it with code <Text style={styles.bold}>{`${code.slice(0, 3)} ${code.slice(3)}`}</Text>, then ask me which project folders to share.
        </Text>
      </View>
      <View style={[ui.row, {gap: 10, marginTop: 14}]}>
        <PillButton label={copied ? 'Copied' : 'Copy setup prompt'} icon={copied ? 'check' : 'copy'} onPress={() => { void copy(); }}/>
        <Text style={[type(12, 'regular', ink.tertiary, 1.35), {flex: 1}]}>
          {copied ? 'Waiting for your environment…' : 'One-time code · expires in 10 min'}
        </Text>
        {copied ? <ActivityIndicator size="small" color={ink.secondary}/> : null}
      </View>
    </View>
    {ready && !copied && !manual ? <AltRow icon="link" title={`${ready.name} is ready to pair`}
      onPress={() => onFound(DEFAULT_BRIDGE_URL, ready, '')}/> : null}
    {onRelay ? <AltRow icon="link" title="Use Taku Relay away from home" onPress={onRelay}/> : null}
    <AltRow icon="qr" title="Pair with a QR code"
      onPress={() => { setCopiedCode(''); setReady(null); setScanning(true); }}/>
    {manual ? <ManualPair onFound={onFound} viewport={viewport}/> : <AltRow icon="link" title="Enter the environment’s address"
      onPress={() => { setCopiedCode(''); setReady(null); setManual(true); }}/>}
  </View>;
}

function AltRow({icon, title, onPress}: {icon: 'qr' | 'link'; title: string; onPress: () => void}) {
  return <Pressable accessibilityRole="button" accessibilityLabel={title} onPress={onPress}
    style={({pressed}) => [styles.alt, pressed && {opacity: 0.8}]}>
    <View style={styles.altBox}><Icon name={icon} size={20} color={ink.secondary}/></View>
    <Text style={[type(15, 'medium'), {flex: 1, minWidth: 0}]}>{title}</Text>
    <Icon name="chevronRight" size={20} color={ink.secondary}/>
  </Pressable>;
}

function ManualPair({onFound, viewport}: {
  onFound: (baseUrl: string, info: BridgeInfo, code: string) => void; viewport: OnboardingViewport;
}) {
  const {cardProps, inputProps} = usePairingCard(viewport);
  const [address, setAddress] = useState('');
  const [code, setCode] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const connect = async () => {
    const baseUrl = normalizeBaseUrl(address);
    if (!baseUrl) { setError('Enter the address the bridge shows.'); return; }
    setBusy(true); setError('');
    try {
      const info = await discoverComputer(baseUrl, 5000);
      if (!info.pairingActive) setError('Pairing isn’t open in that environment. Start pairing in the bridge first.');
      else onFound(baseUrl, info, code);
    } catch (e) { setError(pairError(e)); } finally { setBusy(false); }
  };
  return <View {...cardProps} style={[ui.card, {marginTop: 10}]}>
    <Text style={type(15, 'medium')}>Enter the environment’s address</Text>
    <TextInput value={address} onChangeText={setAddress} placeholder="macbook-pro.local:47928" placeholderTextColor={ink.tertiary}
      {...inputProps} autoCapitalize="none" autoCorrect={false} keyboardType="url" style={styles.input} accessibilityLabel="Environment address"/>
    <TextInput value={code} onChangeText={value => setCode(value.replace(/\D/g, '').slice(0, 6))} placeholder="6-digit code"
      {...inputProps} placeholderTextColor={ink.tertiary} keyboardType="number-pad" style={[styles.input, type(18, 'mono', ink.primary, 1.2)]} accessibilityLabel="Pairing code"/>
    <PillButton label="Continue" onPress={() => { void connect(); }} busy={busy} disabled={code.length !== 6 || !address.trim()} style={{marginTop: 12}}/>
    {error ? <Text style={[type(13, 'regular', ink.del, 1.35), {marginTop: 10}]}>{error}</Text> : null}
  </View>;
}

function QrScanner({onCode, onCancel}: {onCode: (baseUrl: string, code: string) => void; onCancel: () => void}) {
  const [permission, request] = useCameraPermissions();
  const [error, setError] = useState('');
  const handled = useRef(false);
  useEffect(() => { if (permission && !permission.granted && permission.canAskAgain) void request(); }, [permission, request]);
  return <View style={[ui.card, {marginTop: 22}]}>
    <View style={[ui.row, {gap: 8}]}>
      <Text style={[type(16, 'medium'), {flex: 1}]}>Scan the pairing code</Text>
      <Pressable onPress={onCancel} accessibilityRole="button" accessibilityLabel="Cancel scanning" hitSlop={8}>
        <Icon name="close" size={20}/>
      </Pressable>
    </View>
    {permission?.granted ? <View style={styles.camera}>
      <CameraView style={StyleSheet.absoluteFill} facing="back" barcodeScannerSettings={{barcodeTypes: ['qr']}}
        onBarcodeScanned={({data}) => {
          if (handled.current) return;
          if (data.startsWith('taku-relay:')) {
            if (!relayPair.scan(data)) { setError('That QR code isn’t a valid Relay pairing link.'); return; }
            handled.current = true;
            onCancel();
            return;
          }
          const pairing = parsePairingQr(data);
          if (!pairing) { setError('That QR code isn’t a Taku bridge pairing code.'); return; }
          handled.current = true;
          onCode(pairing.baseUrl, pairing.code);
        }}/>
    </View> : <Text style={[type(14, 'regular', ink.secondary, 1.45), {marginTop: 12}]}>
      {permission && !permission.canAskAgain ? 'Allow camera access for Taku Agent in Settings to scan the code.' : 'Taku needs the camera to scan the code.'}
    </Text>}
    {error ? <Text style={[type(13, 'regular', ink.del, 1.35), {marginTop: 10}]}>{error}</Text> : null}
  </View>;
}

// ---- Pairing ------------------------------------------------------------------------------

function ComputerHeader({name, detail, dot}: {name: string; detail: string; dot: string}) {
  return <View style={[ui.row, {gap: 12}]}>
    <View style={styles.laptop}><Icon name="laptop" size={26} color={ink.secondary}/></View>
    <View style={{flex: 1, minWidth: 0}}>
      <Text numberOfLines={1} style={type(20, 'display', ink.primary, 1.15)}>{name}</Text>
      <View style={[ui.row, {gap: 6}]}><Dot color={dot}/><Text style={type(13, 'regular', ink.secondary, 1.35)}>{detail}</Text></View>
    </View>
  </View>;
}

function CheckRow({title, detail, provider, state = 'ok', trailing}: {
  title: string; detail?: string; provider?: Provider; state?: 'ok' | 'wait'; trailing?: React.ReactNode;
}) {
  return <View style={styles.check}>
    {provider ? <ProviderTile provider={provider} size={24}/> : <View style={styles.okTile}><Icon name="check" size={15} color={ink.okInk} strokeWidth={2.2}/></View>}
    <View style={{flex: 1, minWidth: 0}}>
      <Text style={type(14.5, 'regular', ink.primary, 1.35)}>{title}</Text>
      {detail ? <Text style={type(12.5, 'regular', ink.tertiary, 1.35)}>{detail}</Text> : null}
    </View>
    {trailing ?? (provider ? state === 'ok' ? <Icon name="check" size={20} color={ink.okInk}/> : <ActivityIndicator size="small" color={ink.secondary}/> : null)}
  </View>;
}

function agentDetail(signedIn: boolean, projects: number | null, detail: string): string {
  if (!signedIn) return detail || 'Finishing setup in the environment';
  return projects === null ? 'Signed in' : `Signed in · ${projects === 1 ? '1 project' : `${projects} projects`}`;
}

function PairingStep({baseUrl, info: initialInfo, code: initialCode, onBack, onPaired, viewport}: {
  baseUrl: string; info: BridgeInfo; code: string; onBack: () => void; onPaired: (computerId: string) => void; viewport: OnboardingViewport;
}) {
  const {cardProps, inputProps} = usePairingCard(viewport);
  const [info, setInfo] = useState(initialInfo);
  const [code, setCode] = useState(initialCode);
  const [editing, setEditing] = useState(initialCode.length !== 6);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  // Agents may still be signing in while the user compares codes; keep their state current.
  useEffect(() => {
    const timer = setInterval(() => {
      void discoverComputer(baseUrl, 3000).then(setInfo, () => {});
    }, 3000);
    return () => clearInterval(timer);
  }, [baseUrl]);
  const confirm = async () => {
    setBusy(true); setError('');
    try {
      const computer = await pairComputer(baseUrl, info.computerId, code);
      await steward.syncPairings();
      onPaired(computer.computerId);
      // Lock-screen cards need the notification permission; ask once an environment can send them.
      void requestNotifications();
    } catch (e) {
      setError(pairError(e));
      if (isRejectedPairingCode(e)) {
        setCode('');
        setEditing(true);
      }
    } finally { setBusy(false); }
  };
  return <View>
    <View style={{marginTop: 22, marginHorizontal: 2}}>
      <Text style={type(30, 'display', ink.primary, 1.08)}>Almost there.</Text>
      <Text style={[type(15.5, 'regular', ink.intro, 1.5), {marginTop: 10}]}>
        Enter the 6-digit code shown in your environment.
      </Text>
    </View>
    <View {...cardProps} style={[ui.card, {marginTop: 18, paddingTop: 18}]}>
      <ComputerHeader name={info.name} detail={[info.location, 'pairing'].filter(Boolean).join(' · ')} dot={ink.run}/>
      {editing ? <TextInput value={code} onChangeText={value => { setCode(value.replace(/\D/g, '').slice(0, 6)); setError(''); }}
        {...inputProps} placeholder="6-digit code" placeholderTextColor={ink.tertiary} keyboardType="number-pad" autoFocus selectTextOnFocus editable={!busy}
        style={[styles.input, type(20, 'mono', ink.primary, 1.2)]} accessibilityLabel="Pairing code"/>
        : <Pressable onPress={() => setEditing(true)} disabled={busy} accessibilityRole="button" accessibilityLabel={`Edit pairing code, ${code.split('').join(' ')}`}
          style={{minHeight: 48}}>
        <View style={styles.code}>
          {code.split('').map((digit, index) => <React.Fragment key={index}>
            {index === 3 ? <View style={{width: 10}}/> : null}
            <View style={styles.digit}><Text style={type(30, 'display', ink.primary, 1)}>{digit}</Text></View>
          </React.Fragment>)}
        </View>
        <Text style={[type(13, 'medium', ink.secondary, 1.35), {textAlign: 'center', paddingBottom: 8}]}>Edit code</Text>
      </Pressable>}
      {error ? <Text style={[type(13, 'regular', ink.del, 1.35), {marginTop: 10}]}>{error}</Text> : null}
      <PillButton label="Confirm code" size="lg" onPress={() => { void confirm(); }} busy={busy} disabled={code.length !== 6} style={{marginTop: 16}}/>
      <View style={styles.checks}>
        <CheckRow title="Taku bridge installed"/>
        {info.agents.map(agent => <CheckRow key={agent.provider} provider={agent.provider} title={agent.name}
          detail={agentDetail(agent.signedIn, agent.projects, agent.detail)} state={agent.signedIn ? 'ok' : 'wait'}/>)}
      </View>
    </View>
    <Pressable onPress={onBack} disabled={busy} accessibilityRole="button" style={{alignSelf: 'center', padding: 12, marginTop: 6}}>
      <Text style={type(14, 'medium', ink.secondary, 1.3)}>Use a different environment</Text>
    </Pressable>
  </View>;
}

// ---- Connected ----------------------------------------------------------------------------

function ConnectedStep({computerId, onAddAnother, onDone}: {computerId: string; onAddAnother: () => void; onDone: () => void}) {
  const computer = useSteward(state => state.computers.find(c => c.computerId === computerId));
  const live = useSteward(state => state.live[computerId]);
  const [projects, setProjects] = useState<BridgeProject[] | null>(null);
  const [error, setError] = useState('');
  const [saving, setSaving] = useState<string | null>(null);
  const load = useCallback(() => {
    steward.projects(computerId).then(next => { setError(''); setProjects(next); },
      () => setError('Project folders couldn’t load.'));
  }, [computerId]);
  useEffect(load, [load]);
  if (!computer) return null;
  const toggle = async (project: BridgeProject, shared: boolean) => {
    setSaving(project.id);
    setProjects(current => current?.map(p => p.id === project.id ? {...p, shared} : p) ?? null);
    try { setProjects(await steward.setProjectShared(computerId, project.id, shared)); }
    catch { setProjects(current => current?.map(p => p.id === project.id ? {...p, shared: !shared} : p) ?? null); setError('That change didn’t reach the environment.'); }
    finally { setSaving(null); }
  };
  // Shares (or stops sharing) every listed folder in one go; each one the bridge refuses flips back.
  const shareAll = async (shared: boolean) => {
    const targets = (projects ?? []).filter(p => p.shared !== shared);
    if (!targets.length) return;
    setSaving(ALL); setError('');
    setProjects(current => current?.map(p => ({...p, shared})) ?? null);
    let latest: BridgeProject[] | null = null, failed = false;
    for (const project of targets) {
      try { latest = await steward.setProjectShared(computerId, project.id, shared); } catch { failed = true; }
    }
    if (latest) setProjects(latest);
    if (failed) { setError('Some changes didn’t reach the environment.'); load(); }
    setSaving(null);
  };
  const allShared = !!projects?.length && projects.every(p => p.shared);
  const online = live?.online !== false;
  const agents: {provider: Provider; signedIn: boolean; projects: number | null; detail: string}[] = computer.agents.length ? computer.agents
    : [{provider: 'codex', signedIn: true, projects: null, detail: ''}];
  return <View>
    <View style={{marginTop: 22, marginHorizontal: 2}}>
      <Text style={type(30, 'display', ink.primary, 1.08)}>{`${computer.name} is connected.`}</Text>
    </View>
    <View style={[ui.card, {marginTop: 18, paddingTop: 18}]}>
      <ComputerHeader name={computer.name} detail={[computer.location, online ? 'online' : 'offline'].filter(Boolean).join(' · ')} dot={online ? ink.ok : ink.tertiary}/>
      <View style={styles.checks}>
        <CheckRow title="Taku bridge installed"/>
        {agents.map(agent => <CheckRow key={agent.provider} provider={agent.provider} title={providerName(agent.provider)}
          detail={agentDetail(agent.signedIn, agent.projects, agent.detail)} state={agent.signedIn ? 'ok' : 'wait'}/>)}
      </View>
      <View style={[ui.row, {gap: 10, marginTop: 16, marginHorizontal: 2}]}>
        <Text style={[type(13, 'regular', ink.muted, 1.35), {flex: 1}]}>Shared project folders</Text>
        {projects && projects.length > 1 ? <>
          <Text style={type(13, 'medium', ink.secondary, 1.35)}>Share all</Text>
          <Toggle value={allShared} disabled={saving !== null} label="Share all project folders" onChange={shared => { void shareAll(shared); }}/>
        </> : null}
      </View>
      {projects === null && !error ? <ActivityIndicator style={{marginTop: 12}} color={ink.secondary}/> : null}
      {projects?.length === 0 ? <Text style={[type(14, 'regular', ink.secondary, 1.45), {marginTop: 8}]}>No project folders yet. Ask your agent to add one.</Text> : null}
      {projects?.map(project => <CheckRow key={project.id} provider={project.provider ?? undefined} title={project.name}
        detail={project.path || (project.shared ? 'Shared' : 'Not shared')}
        trailing={<Toggle value={project.shared} disabled={saving === project.id || saving === ALL} label={`Share ${project.name}`}
          onChange={shared => { void toggle(project, shared); }}/>}/>)}
      {error ? <Text style={[type(13, 'regular', ink.del, 1.35), {marginTop: 10}]} onPress={load}>{`${error} Tap to retry.`}</Text> : null}
      <View style={[ui.row, {gap: 8, marginTop: 16}]}>
        <PillButton label="Add another" variant="secondary" onPress={onAddAnother} style={{flex: 1}}/>
        <PillButton label="Done" onPress={onDone} style={{flex: 1}}/>
      </View>
    </View>
  </View>;
}

const styles = StyleSheet.create({
  bold: {fontFamily: 'TakuCode', color: '#1B1B1B', fontWeight: '700'},
  prompt: {marginTop: 14, paddingHorizontal: 14, paddingVertical: 12, borderRadius: 16, backgroundColor: '#EEF1F5'},
  alt: {flexDirection: 'row', alignItems: 'center', gap: 12, marginTop: 10, paddingHorizontal: 16, paddingVertical: 14, borderRadius: 22, backgroundColor: 'rgba(255,255,255,0.66)'},
  altBox: {width: 40, height: 40, borderRadius: 12, alignItems: 'center', justifyContent: 'center', backgroundColor: '#FFFFFF'},
  input: {marginTop: 10, minHeight: 48, paddingHorizontal: 14, borderRadius: 14, backgroundColor: '#F1F3F6', ...type(15, 'regular')},
  camera: {marginTop: 12, height: 280, borderRadius: 18, overflow: 'hidden', backgroundColor: '#000000'},
  laptop: {width: 48, height: 48, borderRadius: 14, backgroundColor: '#EEF1F5', alignItems: 'center', justifyContent: 'center'},
  code: {flexDirection: 'row', justifyContent: 'center', gap: 6, marginTop: 18, marginBottom: 8},
  digit: {width: 42, height: 52, borderRadius: 12, backgroundColor: '#F1F3F6', alignItems: 'center', justifyContent: 'center'},
  checks: {marginTop: 14, borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: 'rgba(0,0,0,0.12)'},
  check: {flexDirection: 'row', alignItems: 'center', gap: 10, minHeight: 48, paddingVertical: 8, borderBottomWidth: StyleSheet.hairlineWidth, borderBottomColor: 'rgba(0,0,0,0.12)'},
  okTile: {width: 24, height: 24, borderRadius: 7, backgroundColor: ink.okFill, alignItems: 'center', justifyContent: 'center'},
});
