import React from 'react';
import {ListGroup, ListRow, SkeletonRow} from '../../design-system';
import {agyView, type AgyStatus} from '../../model/agyGemini';
import {failureText, Note, NotedGroup, Page, useOperation, useSettings} from '../kit';
import {useGatewayRead} from '../hooks';
import {AGY, CODEX, activeRuntime, agyModelParams, agyRuntimeView, chatGptAccountPage, chatGptChoices, choicePressable, directCredential, goAccountParams, magpieAccountParams, modelName, runtimeMagpieModels, runtimeName, type AssistantCatalog, type Connection, type RuntimeAccount, type RuntimeList} from '../model';

/** One row of the model list: a model to select, or a link to sign in first. */
export type ModelChoice = {key: string; label: string; note?: string; selected: boolean; signIn?: boolean; reselect?: boolean; disabled?: boolean; onPress: () => void};
/** The models of one connection (ChatGPT, Gemini, the runtime's own account or Magpie). */
export type ModelSection = {key: string; title: string; note?: string; empty?: string; choices: ModelChoice[]};

/** The page's own `runtime/list` read, passed in so Agent and the Model page each read it once. */
type RuntimesRead = {value: RuntimeList | null; failed: boolean; read: () => Promise<unknown>};

/**
 * The main assistant's model across every connection the active runtime can use, so a model is
 * chosen in one tap: what Agent › Model shows ([value]) and the sections of the Model page.
 * [runtimes] is the calling page's `runtime/list` read, so the page and this agree on the runtime.
 */
export function useAssistantModel(runtimes: RuntimesRead) {
  const {t, call, push, toast, system, refreshSystem} = useSettings();
  const {busy, run} = useOperation();
  // Do not probe Codex or the Gemini provider to obtain a standalone agy catalog.
  const active = activeRuntime(runtimes.value);
  const codex = active?.id === CODEX;
  const connection = useGatewayRead<Connection>('manageSystemAi', active && active.id !== AGY ? {operation: 'readConnection'} : null);
  const agy = useGatewayRead<AgyStatus>('accounts/agyRead', codex ? {} : null);
  const chatGpt = useGatewayRead<{connected: boolean}>('manageSystemAi', codex ? {operation: 'readAccount'} : null);
  const catalog = useGatewayRead<AssistantCatalog>('composer/options/read', codex ? {threadId: ''} : null);
  if (!system) return null;

  const refresh = () => { void runtimes.read(); void connection.read(); void agy.read(); void catalog.read(); };
  // Every choice writes to the active runtime: offer none until runtime/list has named it.
  if (!active) {
    return {value: undefined, modelUnavailable: false, sections: [] as ModelSection[], busy, refresh,
      loading: !runtimes.value && !runtimes.failed, unresolved: true};
  }
  if (active.id === AGY) {
    const view = agyRuntimeView(active);
    const error = active.account?.subscription?.error;
    const note = error ? failureText(error, t) : view.connected && !view.selected
      ? t(view.models.length ? 'rtAgyModelUnavailable' : 'rtAgyModelsFailed') : undefined;
    const choices: ModelChoice[] = view.models.map(id => ({key: id, label: id, selected: id === view.selected,
      onPress: () => void run(async () => {
        try {
          await call('runtime/account/save', agyModelParams(id));
          toast(t('updated'));
        } finally {
          await runtimes.read();
          refreshSystem();
        }
      })}));
    if (!choices.length) choices.push({key: 'account', label: t(!active.installed ? 'rtInstall' : view.connected ? 'refreshStatus' : 'signIn'),
      selected: false, signIn: true, onPress: () => push({name: 'runtime', params: {id: AGY, from: 'agent'}})});
    return {value: view.selected, modelUnavailable: !!note, sections: [{key: AGY, title: runtimeName(active), choices, note}] as ModelSection[],
      busy, refresh, loading: false, unresolved: false};
  }
  const activeId = active.id;
  const gemini = agy.value ? agyView(agy.value) : null;
  const account: RuntimeAccount = active.account ?? {};
  const magpieModels = runtimeMagpieModels(account, connection.value?.models ?? [], t);
  const changed = () => { void runtimes.read(); void connection.read(); void agy.read(); void catalog.read(); refreshSystem(); toast(t('updated')); };
  const choose = (action: () => Promise<void>) => void run(async () => { await action(); changed(); });

  // ChatGPT's model for new conversations: the runtime default, or the one chosen here. Its catalog is listed while ChatGPT is the connection.
  const onChatGpt = system.assistantMode === 'openai' && !gemini?.active;
  const signedIn = chatGpt.value?.connected ?? system.connected;
  const codexModels = chatGptChoices(onChatGpt && signedIn ? catalog.value : null);
  const chatGptModel = codexModels.find(model => model.selected)?.label;
  // The main assistant's model service, as the active runtime reports it: the connection, then its model.
  const codexValue = gemini?.active ? `${t('rtAgyLegacy')} · ${gemini.model}`
    : system.assistantMode === 'openai' ? (chatGptModel ? `ChatGPT · ${chatGptModel}` : 'ChatGPT')
      : system.assistantMode === 'magpie' && connection.value?.model ? `Magpie · ${modelName(connection.value.model, magpieModels, t)}` : undefined;
  const selectedMagpie = activeId === CODEX ? (system.assistantMode === 'magpie' && !gemini?.active ? connection.value?.model : undefined)
    : account.connectionMode === 'magpie' ? account.magpieModel ?? '' : undefined;
  const modelUnavailable = !!selectedMagpie && connection.value !== null && !magpieModels.some(model => model.id === selectedMagpie);
  const credential = activeId !== CODEX ? directCredential(active) : null;
  const value = activeId === CODEX ? codexValue
    : account.connectionMode === 'magpie' ? (account.magpieModel || account.openCode ? modelName(account.magpieModel ?? '', magpieModels, t) : undefined)
      : account.openCode ? (account.authKind === 'subscription' ? `OpenCode Go · ${account.goModel}` : account.directModel)
      : credential === 'subscription' ? t('subscription') : credential === 'api_key' ? t('runtimeApiKey') : undefined;

  const sections: ModelSection[] = [];
  if (activeId === CODEX) {
    const chooseChatGpt = (model: string) => choose(async () => {
      if (!onChatGpt) await call('manageSystemAi', {operation: 'selectConnection', mode: 'openai', model: ''});
      await call('manageSystemAi', {operation: 'setAssistantModel', model});
    });
    const choices: ModelChoice[] = codexModels.map(({override, ...row}) => ({...row, onPress: () => chooseChatGpt(override)}));
    if (!signedIn) {
      choices.push({key: 'sign-in', label: t('signIn'), note: t('chatGptSignInFirst'), selected: false, signIn: true, onPress: () => push(chatGptAccountPage)});
    } else if (!onChatGpt) {
      choices.push({key: 'switch', label: t('switchToChatGpt'), note: t('chatGptModelsAfterSwitch'), selected: false, onPress: () => chooseChatGpt('')});
    }
    sections.push({key: 'openai', title: t('chatGptSubscription'), choices});
    if (gemini && (gemini.canUse || gemini.active || gemini.canSignIn)) sections.push({key: 'gemini', title: t('rtAgyLegacy'),
      choices: gemini.canSignIn
        ? [{key: 'sign-in', label: t('signIn'), note: t('geminiSignInFirst'), selected: false, signIn: true, onPress: () => push({name: 'gemini'})}]
        : (agy.value?.models ?? []).map(model => ({key: model, label: model, note: model === agy.value?.defaultModel ? t('runtimeDefault') : undefined,
          selected: gemini.active && gemini.model === model, onPress: () => choose(async () => { await call('accounts/agyUse', {model}); })}))});
  } else if (account.openCode) {
    const openAccount = () => push({name: 'runtime', params: {id: active.id, from: 'agent'}});
    const direct = account.connectionMode === 'direct';
    const go = account.goModels ?? [];
    sections.push({key: 'go', title: 'OpenCode Go', choices: go.length
      ? go.map(id => ({key: id, label: id, selected: direct && account.authKind === 'subscription' && account.goModel === id,
        onPress: () => choose(async () => { await call('runtime/account/save', goAccountParams(active.id, id)); })}))
      : [{key: 'login', label: t('signIn'), selected: false, signIn: true, onPress: openAccount}]});
    sections.push({key: 'key', title: t('runtimeApiKey'), choices: [account.keyMasked && account.directModel
      ? {key: 'api', label: account.directModel, selected: direct && account.authKind === 'api_key',
        onPress: () => choose(async () => {
          await call('runtime/account/save', {id: active.id, connectionMode: 'direct', authKind: 'api_key',
            directModel: account.directModel, baseUrl: account.baseUrl ?? ''});
        })}
      : {key: 'setup', label: t('rtAddDirect'), selected: false, signIn: true, onPress: openAccount}]});
  } else {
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
        else await call('runtime/account/save', magpieAccountParams(account, activeId, model.id));
      })}))});

  return {value, modelUnavailable, sections, busy, refresh, loading: false, unresolved: false};
}

/** Agent › Model: every model the assistant can use, grouped by connection; a tap selects it. */
export function ModelPage() {
  const {t, focused} = useSettings();
  const runtimes = useGatewayRead<RuntimeList>('runtime/list', focused ? {} : null, {intervalMs: 3000});
  const model = useAssistantModel(runtimes);
  if (!model) return null;
  return <Page title={t('agentModel')}>
    {model.modelUnavailable && runtimes.value?.active !== AGY ? <Note tone="destructive">{t('selectedUnavailable')}</Note> : null}
    {model.loading ? <ListGroup><SkeletonRow /><SkeletonRow /></ListGroup> : model.unresolved
      ? <ListGroup><ListRow type="action" label={t('retry')} note={t('unavailableTitle')} onPress={model.refresh} /></ListGroup>
      : model.sections.map(section =>
      <NotedGroup key={section.key} title={section.title} note={section.note}>
        {section.choices.length ? section.choices.map(choice => <ListRow key={choice.key} type={choice.signIn ? 'nav' : 'select'}
          label={choice.label} note={choice.note} selected={choice.selected} disabled={model.busy || choice.disabled}
          onPress={() => { if (choicePressable(choice)) choice.onPress(); }} />)
          : <ListRow type="info" label={section.empty ?? t('noModelsYet')} />}
      </NotedGroup>)}
    <Note>{t('agentSwitchNote')}</Note>
  </Page>;
}
