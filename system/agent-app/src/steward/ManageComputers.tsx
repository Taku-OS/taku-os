/**
 * Manage computers: every computer on the Taku account plus any this phone paired on its own, each
 * a tile that opens in place into its actions. Two ways to let go of a computer, deliberately apart:
 * Disconnect drops only this phone's pairing and can be undone for five seconds; Unlink removes it
 * from the account for every device and stops Taku Relay there, so it asks first.
 */
import React, {useCallback, useEffect, useRef, useState} from 'react';
import {Animated, AppState, Modal, Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import {AccountChip, ActionRow, ComputerLine, Hairline, Opening, PageHead, SectionHead, Tile, Tray} from './ComputerKit';
import {useReducedMotion} from '../hooks/useReducedMotion';
import {Chevron, FadeIn} from './Motion';
import {relayPair} from './native.ts';
import {panelFeedbackBottom} from './presentation.ts';
import {
  bindRetry, computerRows, deferDisconnect, DISCONNECT_UNDO_MS, manageActions, quotaLine, rowStatus, type ComputerRow, type ManageAction,
} from './relayFlow.ts';
import {NameDialog, SPRING, Toast, UndoBar, useNow, type UndoMessage} from './SessionCards';
import {steward, useProjectsOverview} from './store.ts';
import {IconButton, PillButton, ink, type, ui} from './ui';
import {stewardStyles} from './palette.ts';
import {useForegroundSignal, type RelayAccount} from './useRelayAccount.ts';

export function ManageComputers({relay, bottomInset, onClose, onFolders, onApprove, onDisconnectError}: {
  relay: RelayAccount; bottomInset: number; onClose: () => void;
  onFolders: (computerId: string) => void;
  onDisconnectError: (text: string) => void;
  /** A computer whose bridge hasn't paired this phone: approve it on the computer list. */
  onApprove: (machineId: string) => void;
}) {
  const overview = useProjectsOverview();
  const now = useNow();
  const foreground = useForegroundSignal();
  const {refresh, fail} = relay;
  const [busy, setBusy] = useState('');
  const [toast, setToast] = useState<{id: number; value: string} | null>(null);
  const say = (value: string) => setToast({id: Date.now(), value});

  // Disconnect: the pairing goes after the Undo bar, or at once when the page closes.
  const [undo, setUndo] = useState<UndoMessage | null>(null);
  const [leaving, setLeaving] = useState<ReadonlySet<string>>(() => new Set());
  const disconnects = useRef(new Map<string, ReturnType<typeof deferDisconnect>>());
  useEffect(() => () => { for (const pending of disconnects.current.values()) pending.flush(); }, []);

  const paired = overview.computers.filter(computer => !leaving.has(computer.computerId));
  const rows = computerRows(relay.machines ?? [], paired, id => overview.live[id]?.online !== false);
  const account = rows.filter(row => row.machine);
  const phoneOnly = rows.filter(row => !row.machine);
  // The first connected computer starts open, once the account has loaded; after that the user decides.
  const [chosen, setChosen] = useState<string | null | undefined>(undefined);
  const open = chosen === undefined ? rows.find(row => row.state === 'connected')?.key ?? null : chosen;
  const setOpen = (update: (current: string | null) => string | null) => setChosen(update(open));
  const [renaming, setRenaming] = useState<{row: ComputerRow; error: string} | null>(null);
  const [unlinking, setUnlinking] = useState<ComputerRow | null>(null);
  const shared = useSharedCounts(paired.map(computer => computer.computerId));

  const perform = useCallback(async (label: string, action: () => Promise<void>, onError: (text: string) => void = say) => {
    if (busy) return;
    setBusy(label);
    try { await action(); }
    catch (failure) { if (foreground && !foreground.aborted) onError(fail(failure)); }
    finally { setBusy(''); }
  }, [busy, fail, foreground]);

  const disconnect = (row: ComputerRow) => {
    const computerId = row.computerId;
    const version = overview.computers.find(c => c.computerId === computerId)?.version;
    if (!computerId || !version || disconnects.current.has(computerId)) return;
    const pending = deferDisconnect(
      () => steward.removeComputer(computerId, version),
      () => onDisconnectError('Couldn’t disconnect the computer. Try again.'),
      () => {
        disconnects.current.delete(computerId);
        setLeaving(current => without(current, computerId));
        setUndo(current => current?.undo === undoDisconnect ? null : current);
      },
      change => AppState.addEventListener('change', change),
    );
    const undoDisconnect = () => {
      if (!pending.cancel()) return;
      disconnects.current.delete(computerId);
      setLeaving(current => without(current, computerId));
    };
    disconnects.current.set(computerId, pending);
    setLeaving(current => new Set([...current, computerId]));
    setUndo(disconnectedUndo(row.name, undoDisconnect));
  };

  const connect = (row: ComputerRow) => {
    const machine = row.machine;
    // Still inside its Undo window: Connect takes the disconnect back.
    const waiting = machine?.computerId ? disconnects.current.get(machine.computerId) : undefined;
    if (waiting && machine?.computerId) {
      if (!waiting.cancel()) return;
      disconnects.current.delete(machine.computerId);
      setLeaving(current => without(current, machine.computerId!));
      setUndo(null);
      return;
    }
    if (!machine || !foreground) return;
    void perform(`connect:${machine.id}`, async () => {
      try {
        await relayPair.bind(machine.id, undefined, foreground);
        await steward.syncPairings();
        if (foreground.aborted) return;
        say(`${row.name} is connected`);
        void refresh();
      } catch (failure) {
        if (foreground.aborted) return;
        if (bindRetry(failure) !== 'needsCode') throw failure;
        onApprove(machine.id);
      }
    });
  };

  const run = (row: ComputerRow, action: ManageAction) => {
    if (action === 'folders' && row.computerId) onFolders(row.computerId);
    if (action === 'rename') setRenaming({row, error: ''});
    if (action === 'unlink') setUnlinking(row);
    if (action === 'disconnect') disconnect(row);
    if (action === 'preview' && row.machine) {
      const id = row.machine.id;
      void perform(`preview:${id}`, async () => { await relayPair.preview(id); });
    }
  };

  const rename = (name: string) => {
    const target = renaming?.row.machine;
    if (!target) return;
    void perform('rename', async () => {
      await relayPair.rename(target.id, name);
      setRenaming(null);
      say('Renamed');
      await Promise.all([refresh(), steward.syncPairings()]);
    }, error => setRenaming(current => current ? {...current, error} : current));
  };

  const unlink = () => {
    const row = unlinking;
    const machine = row?.machine;
    if (!row || !machine) return;
    void perform('unlink', async () => {
      const result = await relayPair.unlink(machine.id);
      setUnlinking(null);
      say(!result.revoked ? `${row.name} is still on your Taku account` : result.kicked
        ? `${row.name} unlinked from your Taku account` : `${row.name} unlinked; Taku Relay hasn’t confirmed it’s offline yet`);
      await Promise.all([refresh(), steward.syncPairings()]);
    });
  };

  const tile = (row: ComputerRow) => {
    const status = rowStatus(row, now, 'manage');
    const actions = manageActions(row);
    const expanded = open === row.key && actions.length > 0;
    const trailing = row.state === 'online' && !row.computerId
      ? <PillButton label="Connect" variant="secondary" size="sm" minWidth={92} busy={busy === `connect:${row.machine?.id}`} disabled={!!busy}
        onPress={() => connect(row)}/>
      : actions.length ? <Chevron open={expanded} color={ink.tertiary} size={18}/> : null;
    return <Tile key={row.key}>
      <ComputerLine name={row.name} status={status.text} tone={status.tone} trailing={trailing} expanded={expanded}
        onPress={actions.length ? () => setOpen(current => current === row.key ? null : row.key) : undefined}/>
      <Opening open={expanded}>
        <Hairline style={{marginTop: 8, marginBottom: 2}}/>
        {actions.map((action, index) => <React.Fragment key={action}>
          {action === 'disconnect' && index > 0 ? <Hairline style={{marginVertical: 6}}/> : null}
          <ManageRow row={row} action={action} shared={row.computerId ? shared[row.computerId] : undefined} busy={busy}
            onPress={() => run(row, action)}/>
        </React.Fragment>)}
      </Opening>
    </Tile>;
  };

  const feedback = panelFeedbackBottom(bottomInset, !!undo);
  return <View style={{flex: 1}}>
    <PageHead title="Computers" right={<IconButton icon="close" label="Close" onPress={onClose}/>}/>
    <ScrollView style={{flex: 1}} contentContainerStyle={[styles.scroll, {paddingBottom: bottomInset + 24}]}>
      <FadeIn>
        {relay.signedIn === false ? <View style={[ui.card, {marginTop: 12}]}>
          <Text style={type(16, 'medium', ink.primary, 1.45)}>Sign in to see your computers</Text>
          <PillButton label="Sign in with Taku" icon="spark" onPress={relayPair.signIn} style={{marginTop: 14}}/>
        </View> : <>
          <AccountChip account={relay.account}/>
          <SectionHead title="On your account" count={relay.machines ? account.length : undefined}
            right={relay.quota ? quotaLine(relay.quota) : undefined} rightTone={relay.quota?.overLimit ? ink.del : undefined}/>
          {account.length ? <Tray>{account.map(tile)}</Tray>
            : <Text style={[type(14, 'regular', ink.secondary, 1.45), styles.empty]}>
              {relay.machines ? 'No computers on your Taku account yet.' : relay.error || 'Checking your Taku account…'}
            </Text>}
        </>}
        {phoneOnly.length ? <>
          <SectionHead title="On this phone only" count={phoneOnly.length}/>
          <Tray>{phoneOnly.map(tile)}</Tray>
        </> : null}
      </FadeIn>
    </ScrollView>
    <UndoBar message={undo} bottom={feedback.undo} onHide={() => setUndo(null)}
      onUndo={() => { const current = undo; setUndo(null); current?.undo(); }}/>
    <Toast text={toast} bottom={feedback.toast}/>
    <NameDialog visible={!!renaming} title="Rename computer" subtitle="The name every device on your Taku account shows"
      initial={renaming?.row.name ?? ''} label="Computer name" maxLength={120} busy={busy === 'rename'} error={renaming?.error}
      onSave={rename} onClose={() => setRenaming(null)}/>
    <UnlinkDialog row={unlinking} busy={busy === 'unlink'} onCancel={() => setUnlinking(null)} onConfirm={unlink}/>
  </View>;
}

const disconnectedUndo = (name: string, undo: () => void): UndoMessage =>
  ({id: Date.now(), text: `Disconnected from ${name}`, duration: DISCONNECT_UNDO_MS, undo});

const without = (set: ReadonlySet<string>, id: string): ReadonlySet<string> => new Set([...set].filter(value => value !== id));

function ManageRow({row, action, shared, busy, onPress}: {
  row: ComputerRow; action: ManageAction; shared: number | undefined; busy: string; onPress: () => void;
}) {
  if (action === 'folders') return <ActionRow icon="folder" title="Shared folders" value={shared === undefined ? undefined : String(shared)} chevron onPress={onPress}/>;
  if (action === 'rename') return <ActionRow icon="pencil" title="Rename" chevron onPress={onPress}/>;
  if (action === 'preview') return <ActionRow icon="arrowUpRight" title="Preview" detail="Open the web preview it shares through Taku Relay"
    disabled={busy === `preview:${row.machine?.id}`} onPress={onPress}/>;
  if (action === 'disconnect') return <ActionRow icon="link" title="Disconnect from My projects" onPress={onPress}
    detail={row.machine ? 'Stops following it on this phone. It stays on your account.' : 'Stops following it on this phone.'}/>;
  return <ActionRow icon="unlink" title="Unlink from Taku account" detail="Removes it for every device." danger onPress={onPress}/>;
}

/** How many folders each paired computer shares, read once when the page opens. */
function useSharedCounts(computerIds: string[]): Record<string, number> {
  const [counts, setCounts] = useState<Record<string, number>>({});
  const key = computerIds.join('\n');
  useEffect(() => {
    let active = true;
    for (const id of key ? key.split('\n') : []) {
      steward.projects(id).then(projects => {
        if (active) setCounts(current => ({...current, [id]: projects.filter(project => project.shared).length}));
      }, () => {});
    }
    return () => { active = false; };
  }, [key]);
  return counts;
}

/** Unlink asks first: it reaches past this phone to every device and service using the computer. */
function UnlinkDialog({row, busy, onCancel, onConfirm}: {row: ComputerRow | null; busy: boolean; onCancel: () => void; onConfirm: () => void}) {
  const [show] = useState(() => new Animated.Value(0));
  const [shown, setShown] = useState(row);
  if (row && row !== shown) setShown(row);
  const reduced = useReducedMotion();
  useEffect(() => {
    if (!row) return;
    show.setValue(0);
    Animated.timing(show, {toValue: 1, duration: reduced ? 0 : 260, easing: SPRING, useNativeDriver: true}).start();
  }, [row, show, reduced]);
  const name = (row ?? shown)?.name ?? '';
  return <Modal visible={!!row} transparent animationType="none" onRequestClose={onCancel} statusBarTranslucent navigationBarTranslucent>
    <Animated.View style={[StyleSheet.absoluteFill, {backgroundColor: ink.scrim, opacity: show}]}>
      <Pressable style={StyleSheet.absoluteFill} onPress={busy ? undefined : onCancel} accessibilityLabel="Cancel"/>
    </Animated.View>
    <Animated.View accessibilityViewIsModal accessibilityRole="alert" style={[styles.dialog, {opacity: show,
      transform: [{translateY: show.interpolate({inputRange: [0, 1], outputRange: [10, 0]})}, {scale: show.interpolate({inputRange: [0, 1], outputRange: [0.97, 1]})}]}]}>
      <Text accessibilityRole="header" style={type(21, 'display', ink.primary, 1.2)}>{`Unlink ${name}?`}</Text>
      <Text style={[type(13, 'regular', ink.secondary, 1.35), {marginTop: 4}]}>From your Taku account, on every device</Text>
      <View style={{marginTop: 14, gap: 8}}>
        {[`Taku Relay stops on ${name}. Every phone, preview and service that reaches it through Relay disconnects now.`,
          'Sessions and files stay on the computer.',
          'To use it again, set it up from the start.'].map(line => <View key={line} style={[ui.row, {alignItems: 'flex-start', gap: 10}]}>
          <View style={styles.bullet}/>
          <Text style={[type(13.5, 'regular', ink.secondary, 1.45), {flex: 1}]}>{line}</Text>
        </View>)}
      </View>
      <View style={[ui.row, {gap: 8, marginTop: 18}]}>
        <PillButton label="Cancel" variant="secondary" disabled={busy} onPress={onCancel} style={{flex: 1}}/>
        <PillButton label="Unlink" variant="danger" busy={busy} onPress={onConfirm} style={{flex: 1}}/>
      </View>
    </Animated.View>
  </Modal>;
}

const styles = stewardStyles(() => StyleSheet.create({
  scroll: {paddingHorizontal: 16},
  empty: {marginTop: 4, marginHorizontal: 6},
  dialog: {position: 'absolute', left: 22, right: 22, top: '24%', paddingTop: 20, paddingHorizontal: 18, paddingBottom: 16, borderRadius: 28,
    backgroundColor: ink.tile, shadowColor: '#14202D', shadowOpacity: 0.35, shadowRadius: 30, shadowOffset: {width: 0, height: 18}, elevation: 18},
  bullet: {width: 4, height: 4, borderRadius: 2, marginTop: 8.5, marginLeft: 2, backgroundColor: ink.secondary, opacity: 0.55},
}));
