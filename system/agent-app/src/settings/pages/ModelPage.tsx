import React from 'react';
import {ListGroup, ListRow, SkeletonRow} from '../../design-system';
import {agyView, type AgyStatus} from '../../model/agyGemini';
import {Note, NotedGroup, Page, useOperation, useSettings} from '../kit';
import {useGatewayRead} from '../hooks';
import {CODEX, chatGptAccountPage, directCredential, modelName, runtimeName, type Connection, type RuntimeAccount, type RuntimeList} from '../model';

/** `composer/options/read` with no conversation: the catalog of the current connection (ChatGPT's while it is the connection). */
type Catalog = {models: {model: string; displayName?: string}[]};

/** One row of the model list: a model to select, or a link to sign in first. */
export type ModelChoice = {key: string; label: string; note?: string; selected: boolean; signIn?: boolean; disabled?: boolean; onPress: () => void};
/** The models of one connection (ChatGPT, Gemini, the runtime's own account or Magpie). */
export type ModelSection = {key: string; title: string; note?: string; empty?: string; choices: ModelChoice[]};

/**
 * The main assistant's model across every connection the active runtime can use, so a model is
 * chosen in one tap: what Agent › Model shows ([value]) and the sections of the Model page.
 */
export function useAssistantModel() {
  const {t, call, push, toast, system, refreshSystem} = useSettings();
  const {busy, run} = useOperation();
  const runtimes = useGatewayRead<RuntimeList>('runtime/list');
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
  const changed = () => { void runtimes.read(); void connection.read(); void agy.read(); void catalog.read(); refreshSystem(); toast(t('updated')); };
  const choose = (action: () => Promise<void>) => void run(async () => { await action(); changed(); });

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
  const value = activeId === CODEX ? codexValue
    : account.connectionMode === 'magpie' ? (account.magpieModel ? modelName(account.magpieModel, magpieModels, t) : undefined)
      : credential === 'subscription' ? t('subscription') : credential === 'api_key' ? t('runtimeApiKey') : undefined;

  const sections: ModelSection[] = [];
  if (activeId === CODEX) {
    const signedIn = chatGpt.value?.connected ?? system.connected;
    const chooseChatGpt = (model: string) => choose(async () => {
      if (!onChatGpt) await call('manageSystemAi', {operation: 'selectConnection', mode: 'openai', model: ''});
      await call('manageSystemAi', {operation: 'setAssistantModel', model});
    });
    sections.push({key: 'openai', title: t('chatGptSubscription'), choices: signedIn ? [
      {key: 'default', label: t('runtimeDefault'), note: onChatGpt ? undefined : t('chatGptModelsAfterSwitch'),
        selected: onChatGpt && !chosenCodexModel, onPress: () => chooseChatGpt('')},
      ...codexModels.map(model => ({key: model.model, label: model.displayName || model.model,
        selected: onChatGpt && chosenCodexModel === model.model, onPress: () => chooseChatGpt(model.model)})),
    ] : [{key: 'sign-in', label: t('signIn'), note: t('chatGptSignInFirst'), selected: false, signIn: true, onPress: () => push(chatGptAccountPage)}]});
    if (gemini && (gemini.canUse || gemini.active || gemini.canSignIn)) sections.push({key: 'gemini', title: t('geminiOption'),
      choices: gemini.canSignIn
        ? [{key: 'sign-in', label: t('signIn'), note: t('geminiSignInFirst'), selected: false, signIn: true, onPress: () => push({name: 'gemini'})}]
        : (agy.value?.models ?? []).map(model => ({key: model, label: model, note: model === agy.value?.defaultModel ? t('runtimeDefault') : undefined,
          selected: gemini.active && gemini.model === model, onPress: () => choose(async () => { await call('accounts/agyUse', {model}); })}))});
  } else if (active) {
    const name = runtimeName(active);
    sections.push({key: 'direct', title: t('directAccount', {name}), choices: [credential
      ? {key: 'default', label: t('runtimeDefault'), note: credential === 'subscription' ? t('directSubscriptionNote', {name}) : t('directKeyNote'),
        selected: account.connectionMode !== 'magpie', onPress: () => choose(async () => {
          await call('runtime/account/save', {id: active.id, connectionMode: 'direct', authKind: credential, magpieModel: '', baseUrl: account.baseUrl ?? ''});
        })}
      : {key: 'sign-in', label: t('signIn'), note: t('directMissingNote'), selected: false, signIn: true,
        onPress: () => push({name: 'runtime', params: {id: active.id}})}]});
  }
  sections.push({key: 'magpie', title: 'Magpie', empty: t('noMagpieModels'),
    choices: magpieModels.map(model => ({key: model.id, label: modelName(model.id, magpieModels, t), selected: selectedMagpie === model.id,
      onPress: () => choose(async () => {
        if (activeId === CODEX) await call('manageSystemAi', {operation: 'selectConnection', mode: 'magpie', model: model.id});
        else await call('runtime/account/save', {id: activeId, connectionMode: 'magpie', authKind: 'none', magpieModel: model.id, baseUrl: account.baseUrl ?? ''});
      })}))});

  const refresh = () => { void runtimes.read(); void connection.read(); void agy.read(); void catalog.read(); };
  return {value, magpieMissing, sections, busy, refresh, loading: !runtimes.value && !runtimes.failed};
}

/** Agent › Model: every model the assistant can use, grouped by connection; a tap selects it. */
export function ModelPage() {
  const {t} = useSettings();
  const model = useAssistantModel();
  if (!model) return null;
  return <Page title={t('agentModel')}>
    {model.magpieMissing ? <Note tone="destructive">{t('selectedUnavailable')}</Note> : null}
    {model.loading ? <ListGroup><SkeletonRow /><SkeletonRow /></ListGroup> : model.sections.map(section =>
      <NotedGroup key={section.key} title={section.title} note={section.note}>
        {section.choices.length ? section.choices.map(choice => <ListRow key={choice.key} type={choice.signIn ? 'nav' : 'select'}
          label={choice.label} note={choice.note} selected={choice.selected} disabled={model.busy || choice.disabled}
          onPress={() => { if (choice.signIn || !choice.selected) choice.onPress(); }} />)
          : <ListRow type="info" label={section.empty ?? t('noModelsYet')} />}
      </NotedGroup>)}
    <Note>{t('agentSwitchNote')}</Note>
  </Page>;
}
