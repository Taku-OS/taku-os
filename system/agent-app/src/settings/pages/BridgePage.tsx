import React, {useEffect, useRef, useState} from 'react';
import {View} from 'react-native';
import {Button, ListGroup, ListRow, SkeletonRow, TakuText, TextField, space} from '../../design-system';
import {holdSecureScreen} from '../../native/agent';
import type {SecretFieldHandle} from '../../native/SecretField';
import {confirm, FormCard, Note, Page, SecretInput, useOperation, useOverlay, useSettings} from '../kit';
import {useGatewayRead} from '../hooks';
import {validBridgeId, runtimeName, type AgentRuntime, type RuntimeList} from '../model';

type TestResult = {ok: boolean; version?: string; latencyMs?: number; message?: string};

/**
 * An ACP runtime bridge: Claude Code, DSH or any ACP server reached over loopback or TLS. Its ID,
 * name, endpoint and optional bearer token (typed into a native field, never read back); Test, and
 * Remove for bridges that are not built in and do not run the assistant.
 */
export function BridgePage({params}: {params: Record<string, string>}) {
  const {t} = useSettings();
  const list = useGatewayRead<RuntimeList>('runtime/list');
  const runtime = params.id ? list.value?.runtimes.find(item => item.id === params.id) : undefined;
  if (params.id && !runtime) {
    return <Page title={t('bridgeTitle')}><ListGroup>{list.failed ? <ListRow type="info" label={t('unavailableTitle')} /> : <SkeletonRow note />}</ListGroup></Page>;
  }
  return <BridgeForm key={runtime?.id ?? 'new'} runtime={runtime} active={!!runtime && runtime.id === list.value?.active} />;
}

function BridgeForm({runtime, active}: {runtime?: AgentRuntime; active: boolean}) {
  const {t, call, back, toast} = useSettings();
  const overlay = useOverlay();
  const {busy, run} = useOperation();
  const create = !runtime;
  const [id, setId] = useState(runtime?.id ?? 'acp:');
  const [name, setName] = useState(runtime?.name ?? '');
  const [endpoint, setEndpoint] = useState(runtime?.endpoint ?? '');
  const [error, setError] = useState('');
  const token = useRef<SecretFieldHandle>(null);
  // The bearer token must not reach screenshots or the recents preview.
  useEffect(() => holdSecureScreen(), []);

  const save = () => {
    const bridgeId = id.trim(), target = endpoint.trim();
    if (create && !validBridgeId(bridgeId)) { setError(t('bridgeErrorId')); return; }
    if (!target) { setError(t('bridgeErrorEndpoint')); return; }
    const params = {id: bridgeId, name: name.trim() || bridgeId, transport: runtime?.transport || 'acp_tcp', command: runtime?.command ?? '',
      endpoint: target, useMagpie: runtime?.useMagpie ?? false, tlsPin: ''};
    void run(async () => {
      const field = token.current;
      try {
        if (!field) throw new Error('SECRET_EMPTY');
        await field.submit('runtime/configure', params);
      } catch (problem) {
        // No token typed: keep the saved one.
        if (!(problem instanceof Error && problem.message === 'SECRET_EMPTY')) throw problem;
        await call('runtime/configure', params);
      }
      toast(t('runtimeSaved'));
      back();
    });
  };
  const test = () => void run(async () => {
    const result = await call<TestResult>('runtime/test', {id: runtime?.id ?? id.trim()});
    toast(result.ok ? t('bridgeTestPassed', {version: result.version || '—', latency: result.latencyMs ?? 0})
      : t('bridgeTestFailed', {message: result.message || '—'}), result.ok ? 'success' : 'error');
  });
  const remove = () => confirm(overlay, t, {
    title: t('bridgeRemoveTitle', {name: runtime?.name || id}), message: t('bridgeRemoveBody'), confirmLabel: t('bridgeRemove'), destructive: true,
    onConfirm: () => void run(async () => {
      await call('runtime/remove', {id: runtime?.id ?? id});
      toast(t('updated'));
      back();
    }),
  });
  const capabilities = Object.entries(runtime?.capabilities ?? {}).filter(([, on]) => on).map(([name]) => name);

  return <Page title={create ? t('addBridge') : runtimeName(runtime)}>
    {!runtime?.account?.magpieOnly && !runtime?.account?.openCode ? <FormCard>
      <TextField label={t('bridgeId')} value={id} onChangeText={value => { setId(value); setError(''); }} disabled={!create}
        autoCapitalize="none" autoCorrect={false} />
      <TextField label={t('bridgeName')} value={runtime?.builtIn ? runtimeName(runtime) : name} onChangeText={setName} disabled={!!runtime?.builtIn} />
      <TextField label={t('bridgeEndpoint')} value={endpoint} onChangeText={value => { setEndpoint(value); setError(''); }}
        placeholder={t('bridgeEndpointPlaceholder')} autoCapitalize="none" autoCorrect={false} keyboardType="url" />
      <View style={{gap: space.small}}>
        <TakuText variant="caption/12-compact" color="secondary">
          {`${t('bridgeToken')} · ${runtime?.hasToken ? t('bridgeTokenSaved') : t('bridgeTokenOptional')}`}
        </TakuText>
        <SecretInput fieldRef={token} placeholder={t('bridgeToken')} />
      </View>
      {error ? <TakuText variant="caption/12-compact" color="destructive">{error}</TakuText> : null}
      <Button label={t('bridgeSave')} hierarchy="primary" fill disabled={busy} onPress={save} style={{flexBasis: 'auto'}} />
    </FormCard> : null}
    {runtime ? <ListGroup>
      {capabilities.length ? <ListRow type="info" label={t('capabilities')} note={capabilities.join(' · ')} /> : null}
      <ListRow type="action" label={t('bridgeTest')} disabled={busy} onPress={test} />
      {!runtime.builtIn ? <ListRow type="destructive" label={t('bridgeRemove')} disabled={busy || active} onPress={remove} /> : null}
    </ListGroup> : null}
    {active && !runtime?.builtIn ? <Note>{t('bridgeActive')}</Note> : null}
  </Page>;
}
