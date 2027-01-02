import React, {useState} from 'react';
import {ListGroup, ListRow, SkeletonRow} from '../../design-system';
import {hasSettingsText} from '../../i18n/settings';
import {readCardImageFetch, saveCardImageFetch} from '../../native/cardImageFetch';
import {confirm, failureText, NotedGroup, Page, SelectSheet, useOperation, useOverlay, useSettings, type SelectOption} from '../kit';
import {useGatewayRead} from '../hooks';
import {useAgySwitch} from '../useAgySwitch';
import {AGY, CODEX, agyRuntimeView, bindingView, boundGroup, compatible, featureScenes, groupName, membersLine, runtimeEntry, runtimeName, sceneName, type AgentRuntime, type RuntimeList} from '../model';
import {acceptsUpdateQuote, runtimeUpdateInFlight, runtimeUpdateView, updateScheduleNote} from '../runtimeUpdates';
import {useAssistantModel} from './ModelPage';

type Receipt = {undo?: Record<string, unknown>};
type Sheet = {kind: 'runtime'} | {kind: 'scene'; scene: string} | null;

/**
 * Agent: the runtime (harness) that runs the assistant and the model it uses (chosen on the Model
 * page), the model group each feature uses, and which Taku features may use AI. Group editing and
 * routing are in Developer.
 */
export function AgentPage() {
  const {t, call, push, toast, system, refreshSystem, preview, focused} = useSettings();
  // Photos in cards (`taku_card_image_fetch`): whether Interactive cards may fetch a public photo from its page.
  const [cardPhotos, setCardPhotos] = useState(() => preview || readCardImageFetch());
  const {busy, run} = useOperation();
  const [sheet, setSheet] = useState<Sheet>(null);
  // The Agent and background updater can start a check while the last snapshot is idle.
  const runtimes = useGatewayRead<RuntimeList>('runtime/list', focused ? {} : null, {
    intervalMs: preview ? 0 : 1500, idleIntervalMs: 3000,
    follow: list => list.runtimes.some(runtimeUpdateInFlight)
      || (sheet?.kind === 'runtime' && list.runtimes.some(r => runtimeEntry(r, r.id === list.active, t).poll))});
  const model = useAssistantModel(runtimes);
  const selectAgy = useAgySwitch(run, () => void runtimes.read());
  if (!system || !model) return null;

  const active = runtimes.value?.runtimes.find(runtime => runtime.id === runtimes.value?.active);
  const activeId = runtimes.value?.active ?? CODEX;

  const withUndo = async (action: 'bindSystemAi' | 'manageSystemAi', params: Record<string, unknown>) => {
    const result = await call<Receipt>(action, params);
    refreshSystem();
    const receipt = result.undo;
    toast(t('updated'), 'success', receipt ? {label: t('undo'), onPress: () => void run(async () => {
      await call('restoreSystemAi', {undo: receipt});
      refreshSystem();
      toast(t('undone'));
    })} : undefined);
  };
  const changed = () => { model.refresh(); refreshSystem(); toast(t('updated')); };

  const runtimeOptions: SelectOption[] = (runtimes.value?.runtimes ?? []).map(runtime => {
    const selected = runtime.id === activeId;
    const entry = runtimeEntry(runtime, selected, t);
    const setup = entry.target !== 'select';
    return {
      key: runtime.id, label: runtimeName(runtime), selected, next: setup, note: entry.note,
      navigation: setup && !selected, download: entry.download,
      onSelect: () => {
        if (entry.target !== 'select') {
          push({name: entry.target, params: {id: runtime.id, from: 'agent'}});
          return;
        }
        if (runtime.id === AGY) {
          const modelId = agyRuntimeView(runtime).selected;
          if (modelId) selectAgy(modelId);
          return;
        }
        void run(async () => { await call('runtime/select', {id: runtime.id}); changed(); });
      },
    };
  });

  const sceneOptions = (scene: string): SelectOption[] => system.groups.filter(group => compatible(scene, group, system.models)).map(group => ({
    key: group.id, label: groupName(group, t), note: membersLine(group, system.models, t), selected: boundGroup(system, scene)?.id === group.id,
    onSelect: () => void run(() => withUndo('bindSystemAi', {scene, group: group.id})),
  }));

  return <Page title={t('agent')}>
    <NotedGroup note={t('agentSwitchNote')}>
      {runtimes.value ? <ListRow label={t('agentRuntime')} note={t('agentRuntimeNote')} value={active && runtimeName(active)} disabled={busy}
        onPress={() => { void runtimes.read(); setSheet({kind: 'runtime'}); }} /> : runtimes.failed
        ? <ListRow type="action" label={t('retry')} note={t('unavailableTitle')} onPress={() => void runtimes.read()} />
        : <SkeletonRow note />}
      <ListRow label={t('agentModel')} value={model.modelUnavailable || model.unresolved ? undefined : model.value ?? t('notSet')} disabled={busy}
        status={model.modelUnavailable ? {tone: 'error', label: t('groupUnavailable')} : undefined}
        onPress={() => push({name: 'model'})} />
    </NotedGroup>
    {typeof runtimes.value?.autoUpdate === 'boolean'
      ? <RuntimeUpdates list={runtimes.value} failed={runtimes.failed} refresh={runtimes.read} /> : null}
    <ListGroup title={t('groupFeatureModels')}>
      {featureScenes.map(scene => {
        const view = bindingView(system, scene, t);
        return <ListRow key={scene} label={sceneName(scene, t) ?? scene} value={view.unavailable ? undefined : view.value}
          status={view.unavailable ? {tone: 'error', label: view.value} : undefined} disabled={busy}
          onPress={() => setSheet({kind: 'scene', scene})} />;
      })}
    </ListGroup>
    <ListGroup title={t('groupAiAccess')}>
      {system.apps.flatMap(app => {
        const label = hasSettingsText(`app.${app.id}`) ? t(`app.${app.id}` as 'app.ime') : app.name;
        const note = hasSettingsText(`app.${app.id}.note`) ? t(`app.${app.id}.note` as 'app.ime.note') : t('app.other.note');
        const row = <ListRow key={app.id} type="toggle" label={label} note={note} selected={app.enabled} disabled={busy}
          onValueChange={enabled => void run(() => withUndo('manageSystemAi', {operation: 'setApp', app: app.id, enabled}))} />;
        if (app.id !== 'agent-ui') return [row];
        // Photos in cards sits under Interactive cards, the only feature it affects. Separate rows, so the group divides them.
        return [row, <ListRow key="card-photos" type="toggle" label={t('cardPhotos')} note={t('cardPhotosNote')} selected={cardPhotos}
          onValueChange={value => {
            const saved = saveCardImageFetch(value);
            if (saved === null) toast(t('cardPhotosFailed'), 'error'); else setCardPhotos(saved);
          }} />];
      })}
    </ListGroup>
    <ListGroup>
      <ListRow label={t('advancedRouting')} onPress={() => push({name: 'routing'})} />
    </ListGroup>
    <SelectSheet visible={sheet?.kind === 'runtime'} title={t('agentRuntime')} note={t('agentSwitchNote')} options={runtimeOptions}
      onClose={() => setSheet(null)} />
    <SelectSheet visible={sheet?.kind === 'scene'} title={sheet?.kind === 'scene' ? sceneName(sheet.scene, t) ?? sheet.scene : ''}
      options={sheet?.kind === 'scene' ? sceneOptions(sheet.scene) : []} empty={t('noCompatibleGroups')} onClose={() => setSheet(null)} />
  </Page>;
}

/** Installed versions, the next verified offer and the switch all come from the same broker read. */
function RuntimeUpdates({list, failed, refresh}: {list: RuntimeList; failed: boolean; refresh: () => Promise<void>}) {
  const {t, call, language} = useSettings();
  const overlay = useOverlay();
  const {busy, run, mounted} = useOperation();
  const [autoFailure, setAutoFailure] = useState<{enabled: boolean; problem: unknown} | null>(null);
  // A successful external change also retires the old refusal, even if the switch changes back.
  if (autoFailure && autoFailure.enabled === list.autoUpdate) setAutoFailure(null);
  const autoError = autoFailure ? failureText(autoFailure.problem, t) : null;
  const checking = list.runtimes.some(runtime => runtime.update?.state === 'checking');
  const change = (operation: () => Promise<unknown>, onFailure?: (problem: unknown) => null) => void run(async () => {
    try { await operation(); } finally { await refresh(); }
  }, onFailure);
  const setAuto = (enabled: boolean) => change(async () => {
    await call('runtime/update/auto', {enabled});
    if (mounted.current) setAutoFailure(null);
  }, problem => {
    // Keep the recovery advice beside the switch across polls, even at large font sizes.
    if (mounted.current) setAutoFailure({enabled, problem});
    return null;
  });
  const install = (runtime: AgentRuntime, message?: string) => {
    const {version, quote} = runtime.update ?? {};
    if (!version || !quote || !message) return;
    confirm(overlay, t, {
      title: t('rtUpdateTitle', {name: runtimeName(runtime), version}),
      message, confirmLabel: t('rtUpdateInstall'),
      onConfirm: () => change(async () => {
        const current = await call<AgentRuntime>('runtime/read', {id: runtime.id});
        if (!acceptsUpdateQuote(runtime, current)) throw new Error('RUNTIME_UPDATE_CHANGED');
        // The Broker checks the original offer atomically with enqueueing.
        await call('runtime/update', {id: runtime.id, quote});
      }),
    });
  };

  return <ListGroup title={t('rtUpdates')}>
    <ListRow type="toggle" label={t('rtUpdateAuto')} note={autoError ?? t('rtUpdateAutoNote')}
      noteTone={autoError ? 'destructive' : 'secondary'}
      selected={list.autoUpdate} disabled={busy || failed} onValueChange={setAuto} />
    {failed ? <ListRow type="action" label={t('retry')} note={t('unavailableTitle')} onPress={() => void refresh()} />
      : <ListRow type="action" label={t(checking ? 'rtUpdateChecking' : 'rtUpdateCheck')} disabled={busy || checking}
        note={checking ? undefined : updateScheduleNote(list, t, language)}
        onPress={() => change(() => call('runtime/update/check'))} />}
    {list.runtimes.map(runtime => {
      const view = runtimeUpdateView(runtime, t);
      if (!view) return null;
      // Keep the spoken label in sync as an Update button becomes a read-only progress row.
      const name = runtimeName(runtime);
      return <ListRow key={runtime.id} label={name} accessibilityLabel={[name, view.note, view.action].filter(Boolean).join(', ')}
        note={view.note} noteTone={view.error ? 'destructive' : 'secondary'}
        type={view.action ? 'nav' : 'info'} value={view.action} download={!!view.action}
        disabled={!!view.action && (busy || failed || checking)} onPress={view.action ? () => install(runtime, view.confirmation) : undefined} />;
    })}
  </ListGroup>;
}
