import React, {useState} from 'react';
import {ListGroup, ListRow, SkeletonRow} from '../../design-system';
import {agyView, type AgyStatus} from '../../model/agyGemini';
import {hasSettingsText} from '../../i18n/settings';
import {readCardImageFetch, saveCardImageFetch} from '../../native/cardImageFetch';
import {NotedGroup, Page, SelectSheet, useOperation, useSettings, type SelectOption} from '../kit';
import {useGatewayRead} from '../hooks';
import {
  CODEX, bindingView, boundGroup, chatGptAccountPage, compatible, directCredential, featureScenes, groupName, membersLine, modelName, runtimeEntry, runtimeName, sceneName,
  type Connection, type RuntimeAccount, type RuntimeList,
} from '../model';

type Receipt = {undo?: Record<string, unknown>};
type Via = 'openai' | 'gemini' | 'magpie';
type Sheet = {kind: 'runtime'} | {kind: 'assistant'} | {kind: 'assistantModel'; via: Via} | {kind: 'scene'; scene: string} | null;
/** `composer/options/read` with no conversation: the catalog of the current connection (ChatGPT's while it is the connection). */
type Catalog = {models: {model: string; displayName?: string}[]};

/**
 * Agent: the runtime (harness) that runs the assistant and the model it uses, the model group each
 * feature uses, and which Taku features may use AI. Group editing and routing are in Developer.
 */
export function AgentPage() {
  const {t, call, push, toast, system, refreshSystem, preview} = useSettings();
  // Photos in cards (`taku_card_image_fetch`): whether Interactive cards may fetch a public photo from its page.
  const [cardPhotos, setCardPhotos] = useState(() => preview || readCardImageFetch());
  const {busy, run} = useOperation();
  const [sheet, setSheet] = useState<Sheet>(null);
  const runtimes = useGatewayRead<RuntimeList>('runtime/list', {}, {intervalMs: 1500,
    follow: list => sheet?.kind === 'runtime' && list.runtimes.some(r => runtimeEntry(r, r.id === list.active, t).poll)});
  const connection = useGatewayRead<Connection>('manageSystemAi', {operation: 'readConnection'});
  const agy = useGatewayRead<AgyStatus>('accounts/agyRead');
  const chatGpt = useGatewayRead<{connected: boolean}>('manageSystemAi', {operation: 'readAccount'});
  const catalog = useGatewayRead<Catalog>('composer/options/read', {threadId: ''});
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
  const changed = () => { void runtimes.read(); void connection.read(); void agy.read(); void catalog.read(); refreshSystem(); toast(t('updated')); };

  // ChatGPT's model for new conversations: the runtime default, or the one chosen here. Its catalog is listed while ChatGPT is the connection.
  const onChatGpt = system.assistantMode === 'openai' && !gemini?.active;
  const codexModels = onChatGpt ? catalog.value?.models ?? [] : [];
  const codexModelName = (id: string) => codexModels.find(model => model.model === id)?.displayName || id;
  const chosenCodexModel = connection.value?.defaultModel || null;
  const chatGptModel = chosenCodexModel ? codexModelName(chosenCodexModel) : t('runtimeDefault');
  // The main assistant's model service, as the active runtime reports it: the connection, then its model.
  const codexValue = gemini?.active ? `${t('geminiOption')} · ${gemini.model}`
    : system.assistantMode === 'openai' ? `ChatGPT · ${chatGptModel}`
      : system.assistantMode === 'magpie' && connection.value?.model ? `Magpie · ${modelName(connection.value.model, magpieModels, t)}` : undefined;
  const selectedMagpie = activeId === CODEX ? (system.assistantMode === 'magpie' && !gemini?.active ? connection.value?.model : undefined)
    : account.connectionMode === 'magpie' ? account.magpieModel : undefined;
  const magpieMissing = !!selectedMagpie && connection.value !== null && !magpieModels.some(model => model.id === selectedMagpie);
  const credential = active && activeId !== CODEX ? directCredential(active) : null;
  const assistantValue = activeId === CODEX ? codexValue
    : account.connectionMode === 'magpie' ? (account.magpieModel ? modelName(account.magpieModel, magpieModels, t) : undefined)
      : credential === 'subscription' ? t('subscription') : credential === 'api_key' ? t('runtimeApiKey') : undefined;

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
        void run(async () => { await call('runtime/select', {id: runtime.id}); changed(); });
      },
    };
  });

  // Step 1: the connection. ChatGPT, Gemini and Magpie go on to their models; a runtime's own account has only its default.
  const openModels = (via: Via) => setSheet({kind: 'assistantModel', via});
  const assistantOptions: SelectOption[] = [];
  if (activeId === CODEX) {
    const signedIn = chatGpt.value?.connected ?? system.connected;
    assistantOptions.push({key: 'openai', label: t('chatGptSubscription'), note: signedIn ? t('chatGptSubscriptionNote') : t('chatGptSignInFirst'),
      selected: system.assistantMode === 'openai' && !gemini?.active, next: true,
      onSelect: () => { if (signedIn) openModels('openai'); else { setSheet(null); push(chatGptAccountPage); } }});
    if (gemini && (gemini.canUse || gemini.active || gemini.canSignIn)) assistantOptions.push({key: 'gemini', label: t('geminiOption'),
      note: gemini.canSignIn ? t('geminiSignInFirst') : t('geminiOptionNote'), selected: gemini.active, next: true,
      onSelect: () => { if (gemini.canSignIn) { setSheet(null); push({name: 'gemini'}); } else openModels('gemini'); }});
  } else if (active) {
    const name = runtimeName(active);
    assistantOptions.push({key: 'direct', label: t('directAccount', {name}),
      note: credential === 'subscription' ? t('directSubscriptionNote', {name}) : credential === 'api_key' ? t('directKeyNote') : t('directMissingNote'),
      selected: account.connectionMode !== 'magpie' && !!credential,
      onSelect: () => {
        if (!credential) { setSheet(null); push({name: 'runtime', params: {id: active.id}}); return; }
        void run(async () => {
          await call('runtime/account/save', {id: active.id, connectionMode: 'direct', authKind: credential, magpieModel: '', baseUrl: account.baseUrl ?? ''});
          changed();
        });
      }});
  }
  assistantOptions.push({key: 'magpie', label: 'Magpie',
    note: magpieModels.length ? t('magpieModelCount', {count: String(magpieModels.length)}) : t('noMagpieModels'),
    disabled: !magpieModels.length, selected: !!selectedMagpie, next: true, onSelect: () => openModels('magpie')});

  // Step 2: the chosen connection's models.
  const modelOptions = (via: Via): SelectOption[] => {
    if (via === 'openai') {
      const choose = (model: string) => void run(async () => {
        if (!onChatGpt) await call('manageSystemAi', {operation: 'selectConnection', mode: 'openai', model: ''});
        await call('manageSystemAi', {operation: 'setAssistantModel', model});
        changed();
      });
      return [
        {key: 'default', label: t('runtimeDefault'), note: onChatGpt ? undefined : t('chatGptModelsAfterSwitch'),
          selected: onChatGpt && !chosenCodexModel, onSelect: () => choose('')},
        ...codexModels.map(model => ({key: model.model, label: model.displayName || model.model, selected: onChatGpt && chosenCodexModel === model.model,
          onSelect: () => choose(model.model)})),
      ];
    }
    if (via === 'gemini') return (agy.value?.models ?? []).map(model => ({key: model, label: model,
      note: model === agy.value?.defaultModel ? t('runtimeDefault') : undefined, selected: !!gemini?.active && gemini.model === model,
      onSelect: () => void run(async () => { await call('accounts/agyUse', {model}); changed(); })}));
    return magpieModels.map(model => ({key: model.id, label: modelName(model.id, magpieModels, t), note: t('magpieModelNote'),
      selected: selectedMagpie === model.id,
      onSelect: () => void run(async () => {
        if (activeId === CODEX) await call('manageSystemAi', {operation: 'selectConnection', mode: 'magpie', model: model.id});
        else await call('runtime/account/save', {id: activeId, connectionMode: 'magpie', authKind: 'none', magpieModel: model.id, baseUrl: account.baseUrl ?? ''});
        changed();
      })}));
  };
  const viaName = (via: Via) => via === 'openai' ? t('chatGptSubscription') : via === 'gemini' ? t('geminiOption') : 'Magpie';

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
      <ListRow label={t('agentModel')} value={magpieMissing ? undefined : assistantValue ?? t('notSet')} disabled={busy}
        status={magpieMissing ? {tone: 'error', label: t('groupUnavailable')} : undefined}
        onPress={() => setSheet({kind: 'assistant'})} />
    </NotedGroup>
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
    <SelectSheet visible={sheet?.kind === 'assistant'} title={t('assistantConnection')}
      note={magpieMissing ? t('selectedUnavailable') : t('assistantConnectionNote')} options={assistantOptions} onClose={() => setSheet(null)} />
    <SelectSheet visible={sheet?.kind === 'assistantModel'} title={sheet?.kind === 'assistantModel' ? t('assistantModelTitle', {connection: viaName(sheet.via)}) : ''}
      note={t('agentSwitchNote')} options={sheet?.kind === 'assistantModel' ? modelOptions(sheet.via) : []}
      empty={sheet?.kind === 'assistantModel' && sheet.via === 'magpie' ? t('noMagpieModels') : t('noModelsYet')} onClose={() => setSheet(null)} />
    <SelectSheet visible={sheet?.kind === 'scene'} title={sheet?.kind === 'scene' ? sceneName(sheet.scene, t) ?? sheet.scene : ''}
      options={sheet?.kind === 'scene' ? sceneOptions(sheet.scene) : []} empty={t('noCompatibleGroups')} onClose={() => setSheet(null)} />
  </Page>;
}
