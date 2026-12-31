/**
 * My projects' computers, over Taku Relay only. The account decides the screen: signed out asks to
 * sign in with Taku; an empty account (or Add another computer) shows the three setup steps, where
 * the agent on the computer installs everything with the phone's code and this phone binds the new
 * computer by itself; otherwise every computer on the account sits in one tray with its action at
 * the end of the row. A computer whose bridge has not paired this phone opens its approval in
 * place. A computer without a browser signs in with a device code the phone reviews (name,
 * fingerprint, quota) before approving.
 */
import React, {useCallback, useEffect, useLayoutEffect, useRef, useState} from 'react';
import {AppState, ScrollView, StyleSheet, Text, TextInput, View} from 'react-native';
import * as Clipboard from 'expo-clipboard';
import {CameraView, useCameraPermissions} from 'expo-camera';
import {
  AccountChip, ActionRow, CommandBox, ComputerLine, Excerpt, GlassDrawer, Hairline, MinorActions, Opening, PageHead, PageMenu, RunTag,
  SectionHead, StepBadge, Tile, Tray, Waiting, kit, revealField,
} from './ComputerKit';
import {Icon, ProviderTile} from './icons';
import {FadeIn} from './Motion';
import {nativePairingCode, relayPair, requestNotifications, watchPairings} from './native.ts';
import {panelFeedbackBottom} from './presentation.ts';
import {
  approvePrompt, nextArrival, bindRetry, CODE_LIFETIME_MS, computerRows, DEVICE_LOGIN_COMMAND, deviceCodeInput, deviceCodeReady,
  hubScreen, machineName, newPairingCode, quotaLine, RESTART_COMMAND, rowAction, rowStatus, setupPrompt, setupPromptParts, setupStep,
  spacedCode, setupAttempt, pollSerially, ARRIVAL_POLL_MS, type ComputerRow, type RelayInspection, type RelayMachine,
} from './relayFlow.ts';
import {Toast, useNow} from './SessionCards';
import {steward, useProjectsOverview} from './store.ts';
import {IconButton, PillButton, ink, type, ui} from './ui';
import {stewardStyles} from './palette.ts';
import {useForegroundSignal, type RelayAccount} from './useRelayAccount.ts';

/** D: this phone's approval on a computer that is set up but hasn't paired this phone. */
interface Approval {machineId: string; name: string; code: string; issuedAt: number; mode: 'copy' | 'enter'; copied: boolean; pin: string; error: string}

const freshPairingCode = (): string => nativePairingCode() ?? newPairingCode();

export function RelayHub({relay, adding, closable, pairMachine, bottomInset, keyboardVisible, onClose, onAdd, onShowComputers, onManage, onOpen, onBound}: {
  relay: RelayAccount; adding: boolean; closable: boolean; pairMachine: string | null; bottomInset: number; keyboardVisible: boolean;
  onClose: () => void; onAdd: () => void; onShowComputers: (message?: string) => void; onManage: () => void;
  onOpen: (computerId: string) => void; onBound: (computerId: string, fresh: boolean) => void;
}) {
  const overview = useProjectsOverview();
  const {refresh, fail} = relay;
  const foreground = useForegroundSignal();
  const onBoundLatest = useRef(onBound);
  useLayoutEffect(() => { onBoundLatest.current = onBound; });
  const now = useNow();
  const scroll = useRef<React.ComponentRef<typeof ScrollView>>(null);
  const [menu, setMenu] = useState(false);
  const [toast, setToast] = useState<{id: number; value: string} | null>(null);
  const say = (value: string) => setToast({id: Date.now(), value});

  // ---- B: setup with the phone's code ----
  const [code, setCode] = useState(() => ({value: freshPairingCode(), issuedAt: Date.now()}));
  const [attempt, setAttempt] = useState<ReturnType<typeof setupAttempt> | null>(null);
  const copied = attempt !== null;
  const [excerptOpen, setExcerptOpen] = useState(false);
  const [arriving, setArriving] = useState<{id: string; name: string} | null>(null);
  const [setupError, setSetupError] = useState('');

  // ---- E: a computer without a browser ----
  const [deviceOpen, setDeviceOpen] = useState(false);
  const [commandCopied, setCommandCopied] = useState(false);
  const [deviceCode, setDeviceCode] = useState('');
  const [scanning, setScanning] = useState(false);
  const [inspection, setInspection] = useState<RelayInspection | null>(null);
  const [deviceNote, setDeviceNote] = useState<{text: string; error: boolean} | null>(null);
  const [pending, setPending] = useState(() => relayPair.pending());
  const reviewed = useRef('');

  // ---- A: the computer list ----
  const [busy, setBusy] = useState('');
  const [restart, setRestart] = useState<string | null>(null);
  const [listError, setListError] = useState('');
  const [approval, setApproval] = useState<Approval | null>(null);
  const manualApproval = useForegroundSignal(approval?.mode === 'enter' ? approval.machineId : undefined);
  const request = useRef(false);
  const reveal = (field: React.ComponentRef<typeof TextInput> | null) => revealField(scroll, field);
  const deviceField = useRef<React.ComponentRef<typeof TextInput>>(null);

  const screen = hubScreen({signedIn: relay.signedIn, machines: relay.machines, adding: adding || copied});
  const rows = computerRows(relay.machines ?? [], overview.computers, id => overview.live[id]?.online !== false);

  /** One Relay request at a time from this page; a failure shows where it was asked. */
  const perform = useCallback(async (label: string, action: () => Promise<void>, onError: (text: string) => void) => {
    if (request.current || !foreground || foreground.aborted) return;
    request.current = true;
    setBusy(label);
    try { await action(); }
    catch (failure) { if (!foreground.aborted) onError(fail(failure)); }
    finally { request.current = false; setBusy(''); }
  }, [fail, foreground]);

  const bound = useCallback(async (computerId: string, fresh: boolean, signal: AbortSignal) => {
    if (signal.aborted) return;
    await steward.syncPairings();
    if (signal.aborted) return;
    // Lock-screen cards need the notification permission; ask once a computer can send them.
    void requestNotifications();
    onBoundLatest.current(computerId, fresh);
  }, []);

  // A one-time code expires with the bridge's; a new one replaces it and has to be copied again.
  useEffect(() => {
    const timer = setInterval(() => {
      if (Date.now() - code.issuedAt < CODE_LIFETIME_MS) return;
      setCode({value: freshPairingCode(), issuedAt: Date.now()});
      setAttempt(null); setArriving(null); setSetupError('');
    }, 15_000);
    return () => clearInterval(timer);
  }, [code.issuedAt]);
  const approvalIssued = approval?.issuedAt ?? 0;
  useEffect(() => {
    if (!approvalIssued) return;
    const timer = setInterval(() => {
      if (Date.now() - approvalIssued < CODE_LIFETIME_MS) return;
      setApproval(current => current?.issuedAt === approvalIssued
        ? {...current, code: freshPairingCode(), issuedAt: Date.now(), copied: false} : current);
    }, 15_000);
    return () => clearInterval(timer);
  }, [approvalIssued]);

  // B: after the prompt is copied, look for the computer on the account and bind it with the same code.
  const showComputers = useRef(onShowComputers);
  useLayoutEffect(() => { showComputers.current = onShowComputers; });
  useLayoutEffect(() => {
    if (!attempt || !foreground || relay.signedIn !== true || screen !== 'setup') return;
    return pollSerially(foreground, ARRIVAL_POLL_MS, async signal => {
      const candidate = await nextArrival(refresh, attempt, signal, code.issuedAt);
      if (signal.aborted) return;
      if (candidate === 'choose') {
        setAttempt(null); setArriving(null);
        showComputers.current('Several computers came online. Choose your computer.');
        return;
      }
      if (!candidate) { setArriving(null); return; }
      setArriving({id: candidate.id, name: machineName(candidate)});
      try {
        const computer = await relayPair.bind(candidate.id, code.value, signal);
        await bound(computer.computerId, true, signal);
      } catch (failure) {
        if (signal.aborted) return;
        const next = bindRetry(failure);
        if (next === 'retry') return;
        attempt.refused.add(candidate.id);
        setArriving(null);
        setSetupError(next === 'rejected' ? `${machineName(candidate)} didn’t accept this phone’s code. Copy the setup prompt again.` : fail(failure));
      }
    });
  }, [attempt, foreground, relay.signedIn, screen, refresh, code, bound, fail]);

  // D: the computer can take several polls to open its approval window after the prompt is copied.
  const approvalId = approval?.copied ? approval.machineId : null;
  const approvalCode = approval?.code;
  useLayoutEffect(() => {
    if (!approvalId || !approvalCode || !foreground || screen !== 'computers') return;
    return pollSerially(foreground, ARRIVAL_POLL_MS, async signal => {
      if (Date.now() - approvalIssued >= CODE_LIFETIME_MS) return;
      try {
        const computer = await relayPair.bind(approvalId, approvalCode, signal);
        await bound(computer.computerId, true, signal);
      } catch (failure) {
        if (signal.aborted) return;
        const next = bindRetry(failure);
        if (next === 'retry') return;
        const error = next === 'rejected' ? null : fail(failure);
        setApproval(current => current?.machineId !== approvalId ? current : error === null
          ? {...current, mode: 'enter', copied: false, pin: '', error: `${current.name} is waiting for a different code. Enter the code it shows.`}
          : {...current, copied: false, error});
      }
    });
  }, [approvalId, approvalCode, approvalIssued, foreground, screen, bound, fail]);

  const startApproval = useCallback((machine: RelayMachine) => {
    setApproval({machineId: machine.id, name: machineName(machine), code: freshPairingCode(), issuedAt: Date.now(), mode: 'copy', copied: false, pin: '', error: ''});
  }, []);

  // Manage computers sent a computer that needs this phone approved; it opens once the account has loaded.
  const [lastPair, setLastPair] = useState<string | null>(null);
  if (pairMachine !== lastPair && (!pairMachine || relay.machines)) {
    setLastPair(pairMachine);
    const machine = pairMachine ? relay.machines?.find(m => m.id === pairMachine) : null;
    if (machine) startApproval(machine);
  }

  // E: a scanned or opened taku-relay:// link waits natively; review it once signed in.
  useEffect(() => {
    const subscription = watchPairings(() => { setInspection(null); setPending(relayPair.pending()); });
    return () => subscription?.remove();
  }, []);
  const inspect = useCallback((input: string) => perform('inspect', async () => {
    setInspection(null); setDeviceNote(null);
    setInspection(await relayPair.inspect(input));
  }, text => setDeviceNote({text, error: true})), [perform]);
  useEffect(() => {
    if (!foreground || foreground.aborted || !pending || pending.id === reviewed.current || relay.signedIn !== true || relay.retryUntil || busy) return;
    queueMicrotask(() => {
      if (foreground.aborted || reviewed.current === pending.id) return;
      reviewed.current = pending.id;
      setDeviceOpen(true);
      setDeviceCode(deviceCodeInput(pending.code));
      void inspect(pending.code);
    });
  }, [pending, relay.signedIn, relay.retryUntil, busy, inspect, foreground]);

  const decide = (approve: boolean) => {
    const current = inspection;
    if (!current) return;
    void perform('decide', async () => {
      await relayPair.decide(current.inspection, approve);
      if (pending) relayPair.clear(pending.id);
      setPending(null); setInspection(null); setDeviceCode('');
      const name = machineName(current);
      setDeviceNote({text: approve ? `${name} is on your Taku account.` : `Declined ${name}.`, error: false});
      const machines = await refresh();
      // Without the setup prompt its bridge has no code from this phone yet: approve it from the list.
      if (foreground && !foreground.aborted && approve && !copied && machines?.length) {
        say(`${name} is on your Taku account`);
        onShowComputers();
      }
    }, text => { setInspection(null); setDeviceNote({text, error: true}); });
  };

  const copySetup = async () => {
    if (!foreground || foreground.aborted) return;
    // Finish reading the baseline before the prompt can reach a new computer.
    const machines = attempt ? relay.machines : await refresh();
    if (foreground.aborted) return;
    if (!machines) { setSetupError('Couldn’t check your computers. Try copying again.'); return; }
    if (!(await Clipboard.setStringAsync(setupPrompt(code.value))) || foreground.aborted) return;
    setSetupError(''); setArriving(null);
    setAttempt(setupAttempt(machines, attempt));
  };

  const connect = (row: ComputerRow) => {
    const machine = row.machine;
    if (!machine || !foreground) return;
    setListError('');
    void perform(`connect:${machine.id}`, async () => {
      try {
        const computer = await relayPair.bind(machine.id, undefined, foreground);
        await bound(computer.computerId, false, foreground);
      } catch (failure) {
        if (foreground.aborted) return;
        if (bindRetry(failure) !== 'needsCode') throw failure;
        startApproval(machine);
      }
    }, setListError);
  };

  const confirmPin = () => {
    const current = approval;
    if (!current || !manualApproval || current.mode !== 'enter' || current.pin.length !== 6) return;
    void perform('approve', async () => {
      try {
        const computer = await relayPair.bind(current.machineId, current.pin, manualApproval);
        await bound(computer.computerId, true, manualApproval);
      } catch (failure) {
        if (manualApproval.aborted) return;
        const next = bindRetry(failure);
        const text = next === 'rejected' ? `That code didn’t match. Check the code on ${current.name}.`
          : next === 'retry' ? `Pairing isn’t open on ${current.name}. Ask its agent to start pairing again.` : fail(failure);
        setApproval(value => value?.machineId === current.machineId ? {...value, pin: next === 'rejected' ? '' : value.pin, error: text} : value);
      }
    }, text => setApproval(value => value ? {...value, error: text} : value));
  };

  const head = closable ? <IconButton icon="close" label="Close" onPress={onClose}/>
    : screen === 'computers' ? <IconButton icon="more" label="My projects menu" onPress={() => setMenu(open => !open)}/> : undefined;
  const feedback = panelFeedbackBottom(bottomInset, false);

  return <View style={{flex: 1}}>
    <PageHead title="My projects" right={head}/>
    <ScrollView ref={scroll} style={{flex: 1}} keyboardShouldPersistTaps="handled"
      contentContainerStyle={[styles.scroll, {paddingBottom: (keyboardVisible ? 0 : bottomInset) + 24}]}>
      {screen === 'loading' ? relay.error ? <FadeIn style={{marginTop: 22}}>
        <Text style={type(15, 'regular', ink.intro, 1.45)}>{relay.error}</Text>
        <PillButton label="Try again" variant="secondary" icon="refresh" onPress={() => { void refresh(); }} style={{alignSelf: 'flex-start', marginTop: 12}}/>
      </FadeIn> : null
        : screen === 'signedOut' ? <SignedOut/>
        : screen === 'setup' ? <FadeIn key="setup">
          <AccountChip account={relay.account}/>
          <SectionHead title={rows.length ? 'Set up another computer' : 'Set up your first computer'} right="About 1 min"/>
          <SetupSteps code={code.value} copied={copied} excerptOpen={excerptOpen} onExcerpt={() => setExcerptOpen(open => !open)}
            arriving={arriving} accountLabel={relay.account?.label ?? null} onCopy={() => { void copySetup(); }}/>
          {setupError ? <Text accessibilityLiveRegion="polite" style={[type(13, 'regular', ink.del, 1.35), styles.note]}>{setupError}</Text> : null}
          <GlassDrawer icon="terminal" title="No browser on that computer?" open={deviceOpen} onPress={() => setDeviceOpen(open => !open)} style={{marginTop: 12}}>
            <Tile>
              <View style={[kit.px, {paddingTop: 4}]}>
                <Text style={type(14, 'medium', ink.primary, 1.35)}>Run this on the server</Text>
                <Text style={[type(13, 'regular', ink.secondary, 1.35), {marginTop: 2}]}>It prints a QR code and an 8-character code.</Text>
              </View>
              <CommandBox command={DEVICE_LOGIN_COMMAND} copied={commandCopied} style={{marginTop: 8}}
                onCopy={() => { void Clipboard.setStringAsync(DEVICE_LOGIN_COMMAND).then(done => { if (done) setCommandCopied(true); }); }}/>
            </Tile>
            <Tile>
              {inspection ? <Review inspection={inspection} busy={busy} onDecide={decide}/>
                : scanning ? <Scanner onCancel={() => setScanning(false)}/>
                : <>
                  <ActionRow icon="qr" title="Scan its QR code" chevron onPress={() => { setDeviceNote(null); setScanning(true); }}/>
                  <View style={[ui.row, {gap: 8, marginTop: 4}]}>
                    <TextInput ref={deviceField} onFocus={() => reveal(deviceField.current)} value={deviceCode} onChangeText={value => setDeviceCode(deviceCodeInput(value))}
                      placeholder="XXXX-XXXX" placeholderTextColor={ink.tertiary} autoCapitalize="characters" autoCorrect={false} maxLength={9}
                      accessibilityLabel="8-character code" style={[kit.field, kit.deviceCode, {flex: 1}]}/>
                    <PillButton label="Review" minWidth={92} busy={busy === 'inspect'} onPress={() => { void inspect(deviceCode); }}
                      disabled={!!busy || !!relay.retryUntil || !deviceCodeReady(deviceCode)}/>
                  </View>
                </>}
              {deviceNote ? <Text accessibilityLiveRegion="polite" style={[type(13, 'regular', deviceNote.error ? ink.del : ink.secondary, 1.35), styles.tileNote]}>
                {deviceNote.text}
              </Text> : null}
            </Tile>
          </GlassDrawer>
        </FadeIn>
        : <FadeIn key="computers">
          <AccountChip account={relay.account}/>
          <SectionHead title="Computers" count={rows.length} right={relay.quota ? quotaLine(relay.quota) : undefined}
            rightTone={relay.quota?.overLimit ? ink.del : undefined}/>
          <Tray>
            {rows.map((row, index) => <ComputerTile key={row.key} row={row} now={now} busy={busy}
              primary={rows.findIndex(r => rowAction(r) === 'connect') === index}
              approval={approval?.machineId === row.machine?.id ? approval : null}
              restartShown={restart === row.key} onReveal={reveal}
              onOpen={onOpen} onConnect={() => connect(row)}
              onRestart={() => { void Clipboard.setStringAsync(RESTART_COMMAND).then(done => { if (done) setRestart(row.key); }); }}
              onApproval={change => setApproval(current => current ? {...current, ...change} : current)}
              onCopyApproval={() => {
                const current = approval;
                if (!current) return;
                void Clipboard.setStringAsync(approvePrompt(current.code)).then(done => {
                  if (done && foreground && !foreground.aborted) setApproval(value => value?.machineId === current.machineId && value?.code === current.code ? {...value, copied: true, error: ''} : value);
                });
              }}
              onConfirm={confirmPin} onCancel={() => setApproval(null)}/>)}
          </Tray>
          {listError ? <Text accessibilityLiveRegion="polite" style={[type(13, 'regular', ink.del, 1.35), styles.note]}>{listError}</Text> : null}
          <GlassDrawer icon="plus" title="Add another computer" onPress={onAdd} style={{marginTop: 12}}/>
        </FadeIn>}
    </ScrollView>
    {menu ? <PageMenu onClose={() => setMenu(false)} items={[
      {label: 'Manage computers', icon: 'laptop', run: onManage},
      {label: 'Refresh', icon: 'refresh', run: () => { void refresh().then(machines => { if (machines) say('Computers are up to date'); }); }},
    ]}/> : null}
    <Toast text={toast} bottom={feedback.toast}/>
  </View>;
}

/** C: not signed in to Taku. The account keeps the computers, so signing in is the whole first step. */
function SignedOut() {
  const [opening, setOpening] = useState(false);
  useEffect(() => {
    if (!opening) return;
    const subscription = AppState.addEventListener('change', state => { if (state !== 'active') setOpening(false); });
    const timer = setTimeout(() => setOpening(false), 4000);
    return () => { subscription.remove(); clearTimeout(timer); };
  }, [opening]);
  return <FadeIn>
    <View style={{marginTop: 22, marginHorizontal: 2}}>
      <View style={[ui.row, {gap: 6}]}>
        <ProviderTile provider="codex" size={32}/>
        <ProviderTile provider="claude" size={32}/>
      </View>
      <Text style={[type(30, 'display', ink.primary, 1.08), {marginTop: 16}]}>Follow your agents from your phone.</Text>
    </View>
    <View style={[ui.card, {marginTop: 18}]}>
      <Text style={type(16, 'medium', ink.primary, 1.45)}>Sign in to see your computers</Text>
      <Text style={[type(14, 'regular', ink.secondary, 1.45), {marginTop: 4}]}>
        Your Taku account keeps track of the computers you’ve set up, so this phone connects to them in one tap.
      </Text>
      <PillButton label="Sign in with Taku" icon="spark" size="lg" busy={opening} style={{marginTop: 16}}
        onPress={() => { setOpening(true); relayPair.signIn(); }}/>
    </View>
    <Text style={[type(13, 'regular', ink.secondary, 1.35), {textAlign: 'center', marginTop: 14}]}>
      New to Taku? You can create an account when you sign in.
    </Text>
  </FadeIn>;
}

function SetupSteps({code, copied, excerptOpen, onExcerpt, arriving, accountLabel, onCopy}: {
  code: string; copied: boolean; excerptOpen: boolean; onExcerpt: () => void; arriving: {id: string; name: string} | null;
  accountLabel: string | null; onCopy: () => void;
}) {
  const step = setupStep({copied, arriving: arriving?.id ?? null, bound: false});
  const state = (n: number) => step > n ? 'done' : step === n ? 'active' : 'todo';
  return <Tray>
    <Step n={1} state={copied ? 'done' : 'todo'} title="Copy the setup prompt" detail="For Codex or Claude Code"
      trailing={<PillButton label={copied ? 'Copied' : 'Copy'} icon={copied ? 'check' : 'copy'} size="sm" minWidth={100}
        variant={copied ? 'secondary' : 'primary'} onPress={onCopy}/>}>
      <Excerpt parts={setupPromptParts(code)} open={excerptOpen} onToggle={onExcerpt}/>
    </Step>
    <Step n={2} state={state(1)} title="Your agent installs Taku Relay"
      detail={step >= 2 ? accountLabel ? `Signed in as ${accountLabel}` : 'Signed in to your Taku account' : 'Then you sign in to Taku in the browser'}
      trailing={step === 1 ? <RunTag label="Waiting"/> : null}/>
    <Step n={3} state={state(2)} title="This phone connects on its own"
      detail={arriving ? `${arriving.name} found on your account` : 'No codes to type'}
      trailing={step === 2 ? <RunTag label="Connecting"/> : null}/>
  </Tray>;
}

function Step({n, state, title, detail, trailing, children}: {
  n: number; state: 'todo' | 'active' | 'done'; title: string; detail: string; trailing?: React.ReactNode; children?: React.ReactNode;
}) {
  return <Tile>
    <View style={kit.line}>
      <StepBadge n={n} state={state}/>
      <View style={{flex: 1, minWidth: 0}}>
        <Text style={type(15, 'medium', ink.primary, 1.4)}>{title}</Text>
        <Text style={type(13, 'regular', ink.secondary, 1.35)}>{detail}</Text>
      </View>
      {trailing}
    </View>
    {children}
  </Tile>;
}

function ComputerTile({row, now, busy, primary, approval, restartShown, onReveal, onOpen, onConnect, onRestart, onApproval, onCopyApproval, onConfirm, onCancel}: {
  row: ComputerRow; now: number; busy: string; primary: boolean; approval: Approval | null; restartShown: boolean;
  onReveal: (field: React.ComponentRef<typeof TextInput> | null) => void;
  onOpen: (computerId: string) => void; onConnect: () => void; onRestart: () => void;
  onApproval: (change: Partial<Approval>) => void; onCopyApproval: () => void; onConfirm: () => void; onCancel: () => void;
}) {
  const action = rowAction(row);
  // The approval stays drawn while it folds away.
  const [shown, setShown] = useState(approval);
  if (approval && approval !== shown) setShown(approval);
  const status = approval ? {text: 'Waiting for approval', tone: 'wait' as const} : rowStatus(row, now, 'list');
  const trailing = approval ? null
    : action === 'open' && row.computerId ? <PillButton label="Open" size="sm" minWidth={92} onPress={() => onOpen(row.computerId!)}/>
    : action === 'connect' ? <PillButton label="Connect" size="sm" minWidth={92} variant={primary ? 'primary' : 'secondary'}
      busy={busy === `connect:${row.machine?.id}`} disabled={!!busy} onPress={onConnect}/>
    : action === 'restart' ? <PillButton label={restartShown ? 'Copied' : 'Restart'} icon={restartShown ? 'check' : 'copy'} size="sm" minWidth={104}
      variant="secondary" onPress={onRestart}/>
    : null;
  return <Tile>
    <ComputerLine name={row.name} status={status.text} tone={status.tone} trailing={trailing}/>
    <Opening open={restartShown}>
      <View style={[kit.excerpt, {marginTop: 6}]}>
        <Text style={[type(12, 'mono', ink.primary, 1.5), kit.strong]}>{RESTART_COMMAND}</Text>
        <Text style={type(12.5, 'regular', ink.secondary, 1.4)}>{`Run it on ${row.name}, or paste it to its agent.`}</Text>
      </View>
    </Opening>
    <Opening open={!!approval}>
      {shown ? <ApprovalBlock approval={approval ?? shown} busy={busy === 'approve'} onReveal={onReveal} onChange={onApproval}
        onCopy={onCopyApproval} onConfirm={onConfirm} onCancel={onCancel}/> : null}
    </Opening>
  </Tile>;
}

/** D, in the computer's own tile: the phone's code to hand to the agent there, or the computer's code to type. */
function ApprovalBlock({approval, busy, onReveal, onChange, onCopy, onConfirm, onCancel}: {
  approval: Approval; busy: boolean; onReveal: (field: React.ComponentRef<typeof TextInput> | null) => void;
  onChange: (change: Partial<Approval>) => void; onCopy: () => void; onConfirm: () => void; onCancel: () => void;
}) {
  const {name} = approval;
  const pin = useRef<React.ComponentRef<typeof TextInput>>(null);
  return <View>
    <Hairline style={{marginTop: 8, marginBottom: 10}}/>
    <View style={kit.px}>
      <Text style={type(14, 'medium', ink.primary, 1.35)}>{`Approve this phone on ${name}`}</Text>
      <Text style={[type(13, 'regular', ink.secondary, 1.35), {marginTop: 2}]}>It’s already set up. Its agent approves new phones with a one-time code.</Text>
    </View>
    {approval.mode === 'enter' ? <FadeIn key="enter">
      <View style={[ui.row, {gap: 8, marginTop: 10}]}>
        <TextInput ref={pin} onFocus={() => onReveal(pin.current)} value={approval.pin} autoFocus editable={!busy}
          onChangeText={value => onChange({pin: value.replace(/\D/g, '').slice(0, 6), error: ''})}
          placeholder="6-digit code" placeholderTextColor={ink.tertiary} keyboardType="number-pad" maxLength={6}
          accessibilityLabel="Approval code" style={[kit.field, kit.sixDigits, {flex: 1}]}/>
        <PillButton label="Confirm" minWidth={104} busy={busy} disabled={approval.pin.length !== 6} onPress={onConfirm}/>
      </View>
      {approval.error ? <Text accessibilityLiveRegion="polite" style={[type(13, 'regular', ink.del, 1.35), styles.tileNote]}>{approval.error}</Text> : null}
      <MinorActions actions={[{label: 'Use this phone’s code', onPress: () => onChange({mode: 'copy', error: ''})}, {label: 'Cancel', onPress: onCancel}]}/>
    </FadeIn> : <FadeIn key="copy">
      <View style={[kit.codeBar, {marginTop: 10}]} accessibilityLabel={`Code ${approval.code.split('').join(' ')}`}>
        <Text style={[type(22, 'mono', ink.primary, 1), {letterSpacing: 1.3}, kit.tabular]}>{spacedCode(approval.code)}</Text>
        <Text style={type(12, 'regular', ink.tertiary, 1.35)}>expires in 10 min</Text>
      </View>
      <PillButton label={approval.copied ? 'Copied' : 'Copy approval prompt'} icon={approval.copied ? 'check' : 'copy'} onPress={onCopy} style={{marginTop: 8}}/>
      {approval.copied ? <Waiting text={`Waiting for ${name} to approve…`}/>
        : <Text style={[type(13, 'regular', ink.secondary, 1.35), {textAlign: 'center', marginTop: 10}]}>{`Paste it into Codex or Claude Code on ${name}.`}</Text>}
      {approval.error ? <Text accessibilityLiveRegion="polite" style={[type(13, 'regular', ink.del, 1.35), styles.tileNote]}>{approval.error}</Text> : null}
      <MinorActions actions={[{label: 'Enter a code instead', onPress: () => onChange({mode: 'enter', copied: false, pin: '', error: ''})},
        {label: 'Cancel', onPress: onCancel}]}/>
    </FadeIn>}
  </View>;
}

/** E: what the device code belongs to. Nothing is approved before the fingerprint matches the computer's. */
function Review({inspection, busy, onDecide}: {inspection: RelayInspection; busy: string; onDecide: (approve: boolean) => void}) {
  const {quota} = inspection;
  const full = quota.used >= quota.limit;
  return <FadeIn style={kit.px}>
    <View style={[ui.row, {gap: 12, paddingTop: 4}]}>
      <View style={[kit.laptop, {width: 40, height: 40, borderRadius: 12}]}><Icon name="laptop" size={22} color={ink.secondary}/></View>
      <View style={{flex: 1, minWidth: 0}}>
        <Text accessibilityRole="header" numberOfLines={1} style={type(18, 'display', ink.primary, 1.2)}>{machineName(inspection)}</Text>
        <Text numberOfLines={1} style={type(13, 'regular', ink.secondary, 1.35)}>{[inspection.hostname, inspection.os, inspection.arch].filter(Boolean).join(' · ')}</Text>
      </View>
    </View>
    <Hairline style={{marginVertical: 10}}/>
    <Text style={type(13.5, 'medium', ink.primary, 1.35)}>Check that the computer shows the same fingerprint</Text>
    <View style={kit.fingerprint}>
      <Text selectable style={type(12.5, 'mono', ink.codeText, 1.5)}>{inspection.keyThumbprint}</Text>
    </View>
    <Text style={[type(12.5, 'regular', quota.overLimit || full ? ink.del : ink.tertiary, 1.4), kit.tabular, {marginTop: 8}]}>
      {quotaLine(quota)}{full ? ' · Unlink one or upgrade to add another' : ''}
    </Text>
    <View style={[ui.row, {gap: 8, marginTop: 12, marginBottom: 2}]}>
      <PillButton label="Decline" variant="secondary" disabled={!!busy} onPress={() => onDecide(false)} style={{flex: 1}}/>
      <PillButton label="Approve" busy={busy === 'decide'} disabled={full || !!busy} onPress={() => onDecide(true)} style={{flex: 1}}/>
    </View>
  </FadeIn>;
}

/** E: the camera takes only Taku Relay sign-in codes; the native side checks the link before it opens a review. */
function Scanner({onCancel}: {onCancel: () => void}) {
  const [permission, request] = useCameraPermissions();
  const [error, setError] = useState('');
  const handled = useRef(false);
  useEffect(() => { if (permission && !permission.granted && permission.canAskAgain) void request(); }, [permission, request]);
  return <FadeIn style={kit.px}>
    <View style={[ui.row, {gap: 8, minHeight: 40}]}>
      <Text style={[type(15, 'medium', ink.primary, 1.4), {flex: 1}]}>Scan its QR code</Text>
      <IconButton icon="close" size={36} label="Stop scanning" onPress={onCancel}/>
    </View>
    {permission?.granted ? <View style={styles.camera}>
      <CameraView style={StyleSheet.absoluteFill} facing="back" barcodeScannerSettings={{barcodeTypes: ['qr']}}
        onBarcodeScanned={({data}) => {
          if (handled.current) return;
          if (!data.startsWith('taku-relay:') || !relayPair.scan(data)) { setError('That QR code isn’t a Taku Relay sign-in code.'); return; }
          handled.current = true;
          onCancel();
        }}/>
    </View> : <Text style={[type(14, 'regular', ink.secondary, 1.45), {marginTop: 4, marginBottom: 6}]}>
      {permission && !permission.canAskAgain ? 'Allow camera access for Taku Agent in Settings to scan the code.' : 'Taku needs the camera to scan the code.'}
    </Text>}
    {error ? <Text accessibilityLiveRegion="polite" style={[type(13, 'regular', ink.del, 1.35), {marginTop: 8}]}>{error}</Text> : null}
  </FadeIn>;
}

const styles = stewardStyles(() => StyleSheet.create({
  scroll: {paddingHorizontal: 16},
  note: {marginTop: 10, marginHorizontal: 6},
  tileNote: {marginTop: 8, marginHorizontal: 6},
  camera: {marginTop: 6, marginBottom: 2, height: 280, borderRadius: 8, overflow: 'hidden', backgroundColor: '#000000'},
}));
