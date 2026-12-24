import React, {useState} from 'react';
import {ListGroup, ListRow, SkeletonRow} from '../../design-system';
import {confirm, failureText, NotedGroup, Page, SelectSheet, useOperation, useOverlay, useSettings} from '../kit';
import {useGatewayRead} from '../hooks';
import {CODEX, bindingView, boundGroup, jevChoices, runtimeName, type Connection, type RuntimeList} from '../model';

type Receipt = {undo?: Record<string, unknown>};

/**
 * Developer: model routing and the Magpie gateway, Jev, ACP runtime bridges and the Codex runtime's
 * plugins, MCP and skills. Technical names stay as they are here.
 */
export function DeveloperPage() {
  const {t, call, push, route, toast, system, refreshSystem, showSystem} = useSettings();
  const overlay = useOverlay();
  const {busy, run} = useOperation();
  // Jev's switch is an operation of its own, so that a test or a slow catalog never holds it up.
  const switching = useOperation();
  const catalog = useOperation();
  const [jevSheet, setJevSheet] = useState(false);
  const connection = useGatewayRead<Connection>('manageSystemAi', {operation: 'readConnection'});
  const jev = useGatewayRead<unknown>('manageSystemAi', {operation: 'readJev'});
  const runtimes = useGatewayRead<RuntimeList>('runtime/list');
  if (!system) return null;

  // The switch is this phone's own setting, known whether or not Magpie's catalog (`readJev`) answers.
  const jevEnabled = system.jevEnabled;
  const jevReady = jevEnabled && !!boundGroup(system, 'jev');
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
      <ListRow type="toggle" label={t('enableJev')} note={t('enableJevNote')} selected={jevEnabled}
        disabled={switching.busy || (busy && !jevEnabled)}
        onValueChange={enabled => void switching.run(async () => {
          const written = await call<{enabled: boolean}>('manageSystemAi', {operation: 'setJev', enabled});
          showSystem({jevEnabled: written.enabled});
          // Takes the place of a model choice's toast, whose Undo no longer applies.
          toast(t('updated'));
          void jev.read();
        })} />
      {jev.failed ? <ListRow type="action" label={t('retry')} note={failureText(jev.error, t)} noteTone="destructive" disabled={catalog.busy}
        onPress={() => void catalog.run(jev.read)} /> : null}
      <ListRow label={t('jevModel')} value={bindingView(system, 'jev', t).value} disabled={busy || switching.busy || !jev.value}
        onPress={() => { refreshSystem(); setJevSheet(true); }} />
      <ListRow type="action" label={t('testJev')} disabled={busy || switching.busy || !jevReady} onPress={testJev} />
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
