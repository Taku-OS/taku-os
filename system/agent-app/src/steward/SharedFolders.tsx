/**
 * Shared folders: which project folders on a paired computer this phone can follow. Shown right
 * after a computer connects and from Manage computers; each switch writes to the computer's bridge
 * and flips back when the bridge refuses it.
 */
import React, {useCallback, useEffect, useState} from 'react';
import {ActivityIndicator, StyleSheet, Text, View} from 'react-native';
import {providerName, type BridgeProject, type Provider} from './contract.ts';
import {Icon, ProviderTile} from './icons';
import {steward, useSteward} from './store.ts';
import {Dot, PillButton, Toggle, ink, type, ui} from './ui';
import {stewardStyles} from './palette.ts';

const ALL = '*all*';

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
  if (!signedIn) return detail || 'Finishing setup on the computer';
  return projects === null ? 'Signed in' : `Signed in · ${projects === 1 ? '1 project' : `${projects} projects`}`;
}

export function SharedFolders({computerId, onAddAnother, onDone}: {computerId: string; onAddAnother: () => void; onDone: () => void}) {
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
    catch { setProjects(current => current?.map(p => p.id === project.id ? {...p, shared: !shared} : p) ?? null); setError('That change didn’t reach the computer.'); }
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
    if (failed) { setError('Some changes didn’t reach the computer.'); load(); }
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

const styles = stewardStyles(() => StyleSheet.create({
  laptop: {width: 48, height: 48, borderRadius: 14, backgroundColor: ink.code, alignItems: 'center', justifyContent: 'center'},
  checks: {marginTop: 14, borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: ink.rule},
  check: {flexDirection: 'row', alignItems: 'center', gap: 10, minHeight: 48, paddingVertical: 8, borderBottomWidth: StyleSheet.hairlineWidth, borderBottomColor: ink.rule},
  okTile: {width: 24, height: 24, borderRadius: 7, backgroundColor: ink.okFill, alignItems: 'center', justifyContent: 'center'},
}));
