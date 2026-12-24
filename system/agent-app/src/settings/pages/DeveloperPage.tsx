import React, {useState} from 'react';
import {ListGroup, ListRow, SkeletonRow} from '../../design-system';
import {confirm, failureText, NotedGroup, Page, SelectSheet, useOperation, useOverlay, useSettings} from '../kit';
import {useGatewayRead} from '../hooks';
import {CODEX, bindingView, boundGroup, jevChoices, runtimeName, type Connection, type RuntimeList} from '../model';

type Jev = {enabled: boolean; selected: string; models: {id: string; name: string}[]};
type Receipt = {undo?: Record<string, unknown>};

/**
 * Developer: model routing and the Magpie gateway, Jev, ACP runtime bridges and the Codex runtime's
 * plugins, MCP and skills. Technical names stay as they are here.
 */
export function DeveloperPage() {
  const {t, call, push, route, toast, system, refreshSystem} = useSettings();
  const overlay = useOverlay();
  const {busy, run} = useOperation();
  const [jevSheet, setJevSheet] = useState(false);
  const connection = useGatewayRead<Connection>('manageSystemAi', {operation: 'readConnection'});
  const jev = useGatewayRead<Jev>('manageSystemAi', {operation: 'readJev'});
  const runtimes = useGatewayRead<RuntimeList>('runtime/list');
  if (!system) return null;

  const jevReady = !!jev.value?.enabled && !!boundGroup(system, 'jev');
  const bridges = (runtimes.value?.runtimes ?? []).filter(runtime => runtime.id !== CODEX);
  const gatewayStatus = connection.value
    ? {tone: connection.value.running ? 'active' as const : 'error' as const,
      label: `Magpie ${connection.value.version || ''} · ${connection.value.running ? t('gatewayReady') : t('gatewayUnavailable')}`.replace('  ', ' ')}
    : connection.failed ? {tone: 'error' as const, label: t('gatewayUnavailable')} : undefined;
  const testJev = () => confirm(overlay, t, {
    title: t('testJevTitle'), message: t('testJevBody'), confirmLabel: t('confirm'),
    onConfirm: () => void run(async () => {
      await call('manageSystemAi', {operation: 'testJev'});
      toast(t('testJevPassed'));
    }),
  });

  return <Page title={t('developer')}>
    <ListGroup title={t('groupModelRouting')}>
      <ListRow type="external" label={t('magpieProviders')} note={t('magpieProvidersNote')}
        onPress={() => void run(async () => { await call('openMagpieManagement'); }, problem => failureText(problem, t))} />
      <ListRow type="info" label={t('gateway')} status={gatewayStatus} />
      <ListRow label={t('advancedRouting')} value={String(system.groups.length)} onPress={() => push({name: 'routing'})} />
    </ListGroup>
    <ListGroup title={t('groupJev')}>
      {jev.value ? <ListRow type="toggle" label={t('enableJev')} note={t('enableJevNote')} selected={jev.value.enabled} disabled={busy}
        onValueChange={enabled => void run(async () => {
          await call('manageSystemAi', {operation: 'setJev', enabled});
          // Takes the place of a model choice's toast, whose Undo no longer applies.
          toast(t('updated'));
          await jev.read();
          refreshSystem();
        })} /> : jev.failed ? null : <SkeletonRow note />}
      {jev.failed ? <ListRow type="action" label={t('retry')} note={failureText(jev.error, t)} noteTone="destructive" disabled={busy}
        onPress={() => void run(jev.read)} /> : null}
      <ListRow label={t('jevModel')} value={bindingView(system, 'jev', t).value} disabled={busy || !jev.value}
        onPress={() => { refreshSystem(); setJevSheet(true); }} />
      <ListRow type="action" label={t('testJev')} disabled={busy || !jevReady} onPress={testJev} />
    </ListGroup>
    <ListGroup title={t('groupCustomRuntimes')}>
      {runtimes.value ? bridges.map(runtime => <ListRow key={runtime.id} label={runtimeName(runtime)}
        note={runtime.endpoint ? t('bridgeNote', {transport: runtime.transport || 'acp', endpoint: runtime.endpoint}) : runtime.id}
        status={runtime.id === runtimes.value?.active ? {tone: 'active', label: t('on')} : undefined}
        onPress={() => push({name: 'bridge', params: {id: runtime.id}})} />) : <SkeletonRow note />}
      <ListRow type="action" label={t('addBridge')} onPress={() => push({name: 'bridge', params: {}})} />
    </ListGroup>
    <NotedGroup title={t('groupExtensions')} note={t('extensionsNote')}>
      <ListRow label={t('codexPlugins')} onPress={() => route('/assistant-management?section=codex-plugins')} />
      <ListRow label={t('mcp')} onPress={() => route('/assistant-management?section=mcp')} />
      <ListRow label={t('skills')} onPress={() => route('/assistant-management?section=skills')} />
    </NotedGroup>
    <SelectSheet visible={jevSheet} title={t('jevModel')} empty={t('noCompatibleGroups')} onClose={() => setJevSheet(false)}
      options={jevChoices(system, t).map(({bind, ...choice}) => ({
        ...choice,
        onSelect: () => void run(async () => {
          const result = await call<Receipt>(bind.action, bind.params);
          refreshSystem();
          const receipt = result.undo;
          toast(t('updated'), 'success', receipt ? {label: t('undo'), onPress: () => void run(async () => {
            await call('restoreSystemAi', {undo: receipt});
            refreshSystem();
          })} : undefined);
        }),
      }))} />
  </Page>;
}
