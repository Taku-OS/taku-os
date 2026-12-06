import React, {useCallback, useEffect, useRef, useState} from 'react';
import {Alert, AppState, StyleSheet, Text, TextInput, View} from 'react-native';
import {BridgeError} from './client.ts';
import {relayErrorText} from './errors.ts';
import {relayPair, requestNotifications, watchPairings, type RelayInspection, type RelayMachine, type RelayQuota} from './native.ts';
import {steward} from './store.ts';
import {Dot, PillButton, ink, type, ui} from './ui';

const describe = (error: unknown) => error instanceof BridgeError
  ? relayErrorText[error.code] ?? 'Taku Relay couldn’t complete the request. Try again.'
  : 'Taku Relay didn’t answer. Try again.';

function Quota({quota}: {quota: RelayQuota}) {
  const free = quota.effectivePlan === 'free';
  return <Text style={[type(13, 'regular', quota.overLimit ? ink.del : ink.secondary), {fontVariant: ['tabular-nums']}]}>
    {quota.used}/{quota.limit} computers · {free ? 'Free plan' : 'Paid plan'}
    {quota.overLimit ? ' · Over limit' : quota.upgradeRequired ? ' · Upgrade to add another computer' : ''}
  </Text>;
}

export function RelayPanel({onPaired}: {onPaired: (id: string) => void}) {
  const [code, setCode] = useState('');
  const [inspection, setInspection] = useState<RelayInspection | null>(null);
  const [signedIn, setSignedIn] = useState<boolean | null>(null);
  const [machines, setMachines] = useState<RelayMachine[]>([]);
  const [quota, setQuota] = useState<RelayQuota | null>(null);
  const [busy, setBusy] = useState('');
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [retryUntil, setRetryUntil] = useState(0);
  const [setup, setSetup] = useState<{id: string; code: string} | null>(null);
  const [rename, setRename] = useState<{id: string; name: string} | null>(null);
  const epoch = useRef(0);
  const request = useRef(false);
  const mounted = useRef(false);
  const pendingId = useRef('');
  const [pending, setPending] = useState(() => relayPair.pending());

  const fail = useCallback((failure: unknown) => {
    setError(describe(failure));
    if (!(failure instanceof BridgeError)) return;
    if (['ERR_NOT_SIGNED_IN', 'ERR_RELAY_SIGN_IN'].includes(failure.code)) {
      setSignedIn(false); setMachines([]); setInspection(null); setQuota(null); setSetup(null); setRename(null);
    }
    if (['SLOW_DOWN', 'RATE_LIMITED'].includes(failure.code)) {
      const retry = Number(failure.details?.retryAfter);
      setRetryUntil(Date.now() + Math.min(3600, retry > 0 ? retry : 60) * 1000);
    }
  }, []);

  const refresh = useCallback(async () => {
    const revision = ++epoch.current;
    const current = () => mounted.current && revision === epoch.current;
    try {
      const status = await relayPair.status();
      if (!current()) return;
      setSignedIn(status.signedIn);
      if (!status.signedIn) {
        setMachines([]); setInspection(null); setQuota(null); setSetup(null); setRename(null);
        return;
      }
      const result = await relayPair.machines();
      if (!current()) return;
      setMachines(result.machines); setQuota(result.quota);
    } catch (failure) { if (current()) fail(failure); }
  }, [fail]);

  useEffect(() => {
    mounted.current = true;
    queueMicrotask(() => { if (mounted.current) void refresh(); });
    const app = AppState.addEventListener('change', state => { if (state === 'active') void refresh(); });
    const changed = watchPairings(() => {
      // Confirmation handles belong to the native account generation.
      setInspection(null);
      setMachines([]);
      setQuota(null);
      setPending(relayPair.pending());
      void refresh();
    });
    const poll = setInterval(() => { if (AppState.currentState === 'active') void refresh(); }, 15_000);
    return () => { mounted.current = false; app.remove(); changed?.remove(); clearInterval(poll); };
  }, [refresh]);

  useEffect(() => {
    if (!retryUntil) return;
    const timer = setTimeout(() => setRetryUntil(0), Math.max(0, retryUntil - Date.now()));
    return () => clearTimeout(timer);
  }, [retryUntil]);

  const perform = useCallback(async (label: string, action: () => Promise<void>) => {
    if (request.current) return;
    request.current = true;
    setBusy(label); setError(''); setNotice('');
    try { await action(); }
    catch (failure) { if (mounted.current) fail(failure); }
    finally { request.current = false; if (mounted.current) setBusy(''); }
  }, [fail]);

  const inspect = useCallback((input: string) => perform('inspect', async () => {
    setInspection(null);
    const reviewed = await relayPair.inspect(input);
    if (mounted.current) setInspection(reviewed);
  }), [perform]);

  useEffect(() => {
    if (!pending || pending.id === pendingId.current || signedIn !== true || retryUntil || busy) return;
    pendingId.current = pending.id;
    queueMicrotask(() => {
      if (!mounted.current) return;
      setCode(pending.code);
      void inspect(pending.code);
    });
  }, [pending, signedIn, retryUntil, busy, inspect]);

  const decide = (approve: boolean) => {
    if (!inspection) return;
    void perform('decide', async () => {
      setInspection(null);
      await relayPair.decide(inspection.inspection, approve);
      if (pending) relayPair.clear(pending.id);
      setPending(null); setCode('');
      setNotice(approve ? 'Computer linked. Connect its shared projects when it is online.' : 'Pairing declined.');
      void refresh();
    });
  };

  const connect = (machine: RelayMachine, pairingCode?: string) => void perform('connect', async () => {
    if (machine.computerId) { onPaired(machine.computerId); return; }
    try {
      const computer = await relayPair.bind(machine.id, pairingCode);
      await steward.syncPairings();
      onPaired(computer.computerId);
      void requestNotifications();
    } catch (failure) {
      if (failure instanceof BridgeError && failure.code === 'STEWARD_PAIR_REQUIRED') {
        setSetup({id: machine.id, code: ''});
        return;
      }
      throw failure;
    }
  });

  const machineName = (machine: RelayMachine) => machine.displayName || machine.hostname || 'Computer';
  const unlink = (machine: RelayMachine) => Alert.alert(`Unlink ${machineName(machine)}?`,
    'This removes its Relay connection from your Taku account.',
    [{text: 'Cancel', style: 'cancel'}, {text: 'Unlink', style: 'destructive', onPress: () => {
      void perform('unlink', async () => {
        const result = await relayPair.unlink(machine.id);
        setNotice(result.revoked
          ? result.kicked ? 'Computer unlinked and disconnected.' : 'Computer unlinked. Relay hasn’t confirmed disconnection yet.'
          : 'The computer is still linked.');
        await steward.syncPairings();
        void refresh();
      });
    }}]);

  return <View style={{marginTop: 16, gap: 16}}>
    {signedIn === false
      ? <View style={[ui.card, {gap: 10}]}>
        <Text style={type(18, 'medium')}>Sign in to link a computer</Text>
        <PillButton label="Open Taku Credits" onPress={relayPair.login}/>
      </View>
      : inspection ? <View style={[ui.card, {gap: 10}]}>
        <Text accessibilityRole="header" style={type(21, 'display')}>{inspection.displayName || inspection.hostname}</Text>
        <Text style={type(14, 'regular', ink.secondary)}>{[inspection.hostname, inspection.os, inspection.arch].filter(Boolean).join(' · ')}</Text>
        <Text style={type(13, 'medium')}>Compare this fingerprint with the one on your computer</Text>
        <Text selectable style={type(12, 'mono', ink.secondary)}>{inspection.keyThumbprint}</Text>
        <Quota quota={inspection.quota}/>
        <View style={[ui.row, {gap: 8}]}>
          <PillButton label="Decline" variant="secondary" disabled={!!busy} onPress={() => decide(false)} style={{flex: 1}}/>
          <PillButton label="Approve" busy={busy === 'decide'} disabled={inspection.quota.used >= inspection.quota.limit || !!busy}
            onPress={() => decide(true)} style={{flex: 1}}/>
        </View>
      </View> : <View style={[ui.card, {gap: 10}]}>
        <Text style={type(17, 'medium')}>Link a computer</Text>
        <Text style={type(14, 'regular', ink.secondary)}>Enter the 8-character code shown by Taku Relay on your computer.</Text>
        <TextInput accessibilityLabel="Relay pairing code" value={code} onChangeText={setCode} autoCapitalize="characters"
          autoCorrect={false} maxLength={16} placeholder="XXXX-XXXX" placeholderTextColor={ink.tertiary} style={field.code}/>
        <PillButton label="Review pairing" onPress={() => { void inspect(code); }} busy={busy === 'inspect'}
          disabled={!!busy || !signedIn || !!retryUntil || code.replace(/[\s-]/g, '').length !== 8}/>
      </View>}
    {notice ? <Text accessibilityLiveRegion="polite" style={type(14, 'regular', ink.secondary)}>{notice}</Text> : null}
    {error ? <Text accessibilityLiveRegion="polite" style={type(14, 'regular', ink.del)}>{error}</Text> : null}
    {signedIn ? <View style={{gap: 10}}>
      <View style={[ui.row, {justifyContent: 'space-between'}]}>
        <Text accessibilityRole="header" style={type(17, 'medium')}>Linked computers</Text>
        <PillButton label="Refresh" icon="refresh" variant="outline" size="sm" onPress={() => { setError(''); void refresh(); }}/>
      </View>
      {quota ? <Quota quota={quota}/> : null}
      {machines.map(machine => {
        const online = machine.online && machine.status === 'active';
        const status = machine.status === 'revoked' ? 'Unlinked' : machine.status === 'suspended' ? 'Suspended' : online ? 'Online' : 'Offline';
        return <View key={machine.id} style={[ui.card, {gap: 10}]}>
          <View style={[ui.row, {gap: 8}]}>
            <Dot color={online ? ink.ok : ink.tertiary}/>
            <Text style={[type(17, 'medium'), {flex: 1}]}>{machineName(machine)}</Text>
            <Text style={type(13, 'regular', ink.secondary)}>{status}</Text>
          </View>
          {setup?.id === machine.id ? <>
            <Text style={type(13, 'regular', ink.secondary)}>Enter the separate 6-digit code from the computer’s Agent bridge to share projects.</Text>
            <TextInput accessibilityLabel="Agent bridge pairing code" keyboardType="number-pad" value={setup.code} style={field.code}
              onChangeText={value => setSetup({id: machine.id, code: value.replace(/\D/g, '').slice(0, 6)})}/>
            <PillButton label="Connect projects" size="sm" disabled={!!busy || setup.code.length !== 6} onPress={() => connect(machine, setup.code)}/>
          </> : null}
          {rename?.id === machine.id ? <>
            <TextInput accessibilityLabel="Computer name" value={rename.name} style={field.name} maxLength={120}
              onChangeText={name => setRename({id: machine.id, name})}/>
            <View style={[ui.row, {gap: 8}]}>
              <PillButton label="Cancel" variant="secondary" size="sm" onPress={() => setRename(null)}/>
              <PillButton label="Save name" size="sm" disabled={!!busy || !rename.name.trim()} onPress={() => {
                void perform('rename', async () => { await relayPair.rename(machine.id, rename.name.trim()); setRename(null); void refresh(); });
              }}/>
            </View>
          </> : null}
          {machine.status === 'active' ? <>
            <View style={[ui.row, {gap: 8, flexWrap: 'wrap'}]}>
              {setup?.id !== machine.id ? <PillButton label={machine.computerId ? 'Open projects' : 'Connect projects'} size="sm"
                disabled={!!busy || !online} onPress={() => connect(machine)}/> : null}
              {machine.computerId && machine.preview ? <PillButton label="Preview" size="sm" variant="secondary" disabled={!!busy || !online}
                onPress={() => { void perform('preview', async () => { await relayPair.preview(machine.id); }); }}/> : null}
            </View>
            <View style={[ui.row, {gap: 8}]}>
              <PillButton label="Rename" size="sm" variant="outline" disabled={!!busy} onPress={() => setRename({id: machine.id, name: machineName(machine)})}/>
              <PillButton label="Unlink" size="sm" variant="outline" disabled={!!busy} onPress={() => unlink(machine)}/>
            </View>
          </> : null}
        </View>;
      })}
    </View> : null}
  </View>;
}

const field = StyleSheet.create({
  code: {minHeight: 46, backgroundColor: '#F5F6F8', paddingHorizontal: 12, borderRadius: 10, ...type(18, 'mono')},
  name: {minHeight: 46, backgroundColor: '#F5F6F8', paddingHorizontal: 12, borderRadius: 10, ...type(16, 'regular')},
});
