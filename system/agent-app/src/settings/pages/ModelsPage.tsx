import React, {useState} from 'react';
import {ListGroup, ListRow, SkeletonRow} from '../../design-system';
import {agyView, type AgyStatus} from '../../model/agyGemini';
import {hasSettingsText} from '../../i18n/settings';
import {NotedGroup, Page, SelectSheet, useOperation, useSettings, type SelectOption} from '../kit';
import {useGatewayRead} from '../hooks';
import {
  CODEX, bindingView, boundGroup, compatible, directCredential, featureScenes, groupName, membersLine, modelName, sceneName,
  type Connection, type RuntimeAccount, type RuntimeList,
} from '../model';

type Receipt = {undo?: Record<string, unknown>};
type Sheet = {kind: 'runtime'} | {kind: 'assistant'} | {kind: 'scene'; scene: string} | null;

/**
 * Models: which agent runtime runs the assistant and which model it uses, the model group of each
 * feature, and which Taku features may use AI. Group editing and routing are in Developer.
 */
export function ModelsPage() {
  const {t, call, push, toast, system, refreshSystem} = useSettings();
  const {busy, run} = useOperation();
  const [sheet, setSheet] = useState<Sheet>(null);
  const runtimes = useGatewayRead<RuntimeList>('runtime/list');
  const connection = useGatewayRead<Connection>('manageSystemAi', {operation: 'readConnection'});
  const agy = useGatewayRead<AgyStatus>('accounts/agyRead');
  if (!system) return null;

  const active = runtimes.value?.runtimes.find(runtime => runtime.id === runtimes.value?.active);
  const activeId = runtimes.value?.active ?? CODEX;
  const gemini = agy.value ? agyView(agy.value) : null;
  const magpieModels = connection.value?.models ?? [];
  const account: RuntimeAccount = active?.account ?? {};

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
  const changed = () => { void runtimes.read(); void connection.read(); void agy.read(); refreshSystem(); toast(t('updated')); };

  // The main assistant's model service, as the active runtime reports it.
  const codexValue = gemini?.active ? t('geminiOption')
    : system.assistantMode === 'openai' ? (system.assistantModel ? `ChatGPT · ${system.assistantModel}` : t('chatGptSubscription'))
      : system.assistantMode === 'magpie' && connection.value?.model ? modelName(connection.value.model, magpieModels, t) : undefined;
  const selectedMagpie = activeId === CODEX ? (system.assistantMode === 'magpie' && !gemini?.active ? connection.value?.model : undefined)
    : account.connectionMode === 'magpie' ? account.magpieModel : undefined;
  const magpieMissing = !!selectedMagpie && connection.value !== null && !magpieModels.some(model => model.id === selectedMagpie);
  const credential = active && activeId !== CODEX ? directCredential(active) : null;
  const assistantValue = activeId === CODEX ? codexValue
    : account.connectionMode === 'magpie' ? (account.magpieModel ? modelName(account.magpieModel, magpieModels, t) : undefined)
      : credential === 'subscription' ? t('subscription') : credential === 'api_key' ? t('runtimeApiKey') : undefined;

  const runtimeOptions: SelectOption[] = (runtimes.value?.runtimes ?? []).filter(runtime => runtime.installed || runtime.id === CODEX).map(runtime => ({
    key: runtime.id, label: runtime.name || runtime.id, selected: runtime.id === activeId,
    onSelect: () => void run(async () => { await call('runtime/select', {id: runtime.id}); changed(); }),
  }));

  const assistantOptions: SelectOption[] = [];
  if (activeId === CODEX) {
    assistantOptions.push({key: 'openai', label: t('chatGptSubscription'), note: t('chatGptSubscriptionNote'),
      selected: system.assistantMode === 'openai' && !gemini?.active,
      onSelect: () => void run(async () => { await call('manageSystemAi', {operation: 'selectConnection', mode: 'openai', model: ''}); changed(); })});
    if (gemini && (gemini.canUse || gemini.active)) assistantOptions.push({key: 'gemini', label: t('geminiOption'), note: t('geminiOptionNote'),
      selected: gemini.active, onSelect: () => void run(async () => { await call('accounts/agyUse', {model: gemini.model}); changed(); })});
  } else if (active) {
    const name = active.name || active.id;
    assistantOptions.push({key: 'direct', label: t('directAccount', {name}),
      note: credential === 'subscription' ? t('directSubscriptionNote', {name}) : credential === 'api_key' ? t('directKeyNote') : t('directMissingNote'),
      disabled: !credential, selected: account.connectionMode !== 'magpie' && !!credential,
      onSelect: () => void run(async () => {
        await call('runtime/account/save', {id: active.id, connectionMode: 'direct', authKind: credential, magpieModel: '', baseUrl: account.baseUrl ?? ''});
        changed();
      })});
  }
  for (const model of magpieModels) {
    assistantOptions.push({key: `magpie:${model.id}`, label: modelName(model.id, magpieModels, t), note: t('magpieModelNote'),
      selected: selectedMagpie === model.id,
      onSelect: () => void run(async () => {
        if (activeId === CODEX) await call('manageSystemAi', {operation: 'selectConnection', mode: 'magpie', model: model.id});
        else await call('runtime/account/save', {id: activeId, connectionMode: 'magpie', authKind: 'none', magpieModel: model.id, baseUrl: account.baseUrl ?? ''});
        changed();
      })});
  }

  const sceneOptions = (scene: string): SelectOption[] => system.groups.filter(group => compatible(scene, group, system.models)).map(group => ({
    key: group.id, label: groupName(group, t), note: membersLine(group, system.models, t), selected: boundGroup(system, scene)?.id === group.id,
    onSelect: () => void run(() => withUndo('bindSystemAi', {scene, group: group.id})),
  }));

  return <Page title={t('models')}>
    <NotedGroup title={t('groupAgent')} note={t('mainAssistantNote')}>
      {runtimes.value ? <ListRow label={t('agentRuntime')} note={t('agentRuntimeNote')} value={active?.name} disabled={busy}
        onPress={() => setSheet({kind: 'runtime'})} /> : <SkeletonRow note />}
      <ListRow label={t('mainAssistant')} value={magpieMissing ? undefined : assistantValue ?? t('notSet')} disabled={busy}
        status={magpieMissing ? {tone: 'error', label: t('groupUnavailable')} : undefined}
        onPress={() => setSheet({kind: 'assistant'})} />
    </NotedGroup>
    <ListGroup title={t('groupFeatures')}>
      {featureScenes.map(scene => {
        const view = bindingView(system, scene, t);
        return <ListRow key={scene} label={sceneName(scene, t) ?? scene} value={view.unavailable ? undefined : view.value}
          status={view.unavailable ? {tone: 'error', label: view.value} : undefined} disabled={busy}
          onPress={() => setSheet({kind: 'scene', scene})} />;
      })}
    </ListGroup>
    <ListGroup title={t('groupAiAccess')}>
      {system.apps.map(app => {
        const label = hasSettingsText(`app.${app.id}`) ? t(`app.${app.id}` as 'app.ime') : app.name;
        const note = hasSettingsText(`app.${app.id}.note`) ? t(`app.${app.id}.note` as 'app.ime.note') : t('app.other.note');
        return <ListRow key={app.id} type="toggle" label={label} note={note} selected={app.enabled} disabled={busy}
          onValueChange={enabled => void run(() => withUndo('manageSystemAi', {operation: 'setApp', app: app.id, enabled}))} />;
      })}
    </ListGroup>
    <ListGroup>
      <ListRow label={t('advancedRouting')} onPress={() => push({name: 'routing'})} />
    </ListGroup>
    <SelectSheet visible={sheet?.kind === 'runtime'} title={t('agentRuntime')} note={t('mainAssistantNote')} options={runtimeOptions}
      onClose={() => setSheet(null)} />
    <SelectSheet visible={sheet?.kind === 'assistant'} title={t('mainAssistant')}
      note={magpieMissing ? t('selectedUnavailable') : t('mainAssistantNote')} options={assistantOptions}
      empty={t('noMagpieModels')} onClose={() => setSheet(null)} />
    <SelectSheet visible={sheet?.kind === 'scene'} title={sheet?.kind === 'scene' ? sceneName(sheet.scene, t) ?? sheet.scene : ''}
      options={sheet?.kind === 'scene' ? sceneOptions(sheet.scene) : []} empty={t('noCompatibleGroups')} onClose={() => setSheet(null)} />
  </Page>;
}
