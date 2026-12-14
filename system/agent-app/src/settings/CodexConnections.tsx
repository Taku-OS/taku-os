import React, {useCallback, useEffect, useRef, useState} from 'react';
import {ActivityIndicator, Alert, Pressable, StyleSheet, Text, TextInput, View} from 'react-native';
import {callAgent} from '../native/agent';
import {SecretField, type SecretFieldHandle} from '../native/SecretField';
import {Action, ChatGptAccount, Copy, danger, useSecureScreen, type AccountPalette} from './AccountSettings';
import {readEngineChoices} from './EnginePicker';
import {colors} from '../theme';
import type {AccountText} from '../i18n/accounts';
import {activeService, choicesFor, keyMetadata, type ConnectionSnapshot, type KeyKind, type Protocol, type Service, type ServiceForm} from '../model/codexConnections';

type Props = {palette: AccountPalette; zh: boolean; t: AccountText; onChanged: () => void; onManage: () => void};
type Page = 'menu' | 'account' | 'custom' | 'openai' | 'endpoint' | 'key' | 'models';

const errors: Record<string, [string, string]> = {
  INVALID_BASE_URL: ['请输入 HTTPS API 根地址，不要带用户名、密钥、查询参数或接口名。', 'Enter an HTTPS base URL without credentials, query parameters or a method path.'],
  INVALID_MODEL_ID: ['请检查模型 ID。', 'Check the model ID.'],
  INVALID_CREDENTIAL: ['请填写完整的 API Key，不要带空格。', 'Enter the complete API key without spaces.'],
  SECRET_EMPTY: ['请填写 API Key。', 'Enter an API key.'],
  MODEL_DISCOVERY_FAILED: ['读取模型失败，请核对地址、Key 和网络。自定义服务也可以手填模型 ID。', 'Check the address, key and network. You can enter a custom model ID manually.'],
  MODEL_CATALOG_TOO_LARGE: ['模型过多，请指定模型 ID 或使用高级管理。', 'Specify a model ID or use advanced management.'],
  NO_MODELS_FOUND: ['没有找到可用模型。请核对 Key 的模型权限。', 'No models found. Check model access for this key.'],
  SETTINGS_CHANGED: ['配置已变化，请刷新后重试。', 'Settings changed. Refresh and retry.'],
  MODEL_SERVICE_UNAVAILABLE: ['无法连接本机模型服务，请刷新重试。', 'The on-device model service is unavailable. Try refreshing.'],
};

function ModelRows({choices, busy, palette, onSelect}: {
  choices: ReturnType<typeof choicesFor>; busy: boolean; palette: AccountPalette;
  onSelect: (id: string, label: string) => void;
}) {
  return <>{choices.map(choice =>
    <Pressable key={choice.id} accessibilityRole="radio" accessibilityState={{checked: choice.active}}
      style={[styles.row, {backgroundColor: choice.active ? palette.soft : palette.card}]}
      disabled={busy || choice.active} onPress={() => onSelect(choice.id, choice.label)}>
      <View style={styles.info}><Copy color={palette.ink} medium size={16}>{choice.label}</Copy></View>
      <Text style={{color: choice.active ? colors.brand : palette.sub, fontSize: 22}}>{choice.active ? '✓' : '›'}</Text>
    </Pressable>)}</>;
}

export function CodexConnections({palette: p, zh, t, onChanged, onManage}: Props) {
  const [page, setPage] = useState<Page>('menu');
  const [snapshot, setSnapshot] = useState<ConnectionSnapshot>();
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [busy, setBusy] = useState(false);
  const [serviceId, setServiceId] = useState('');
  const [query, setQuery] = useState('');
  const [form, setForm] = useState<ServiceForm>({kind: 'custom', baseUrl: '', protocol: 'chat', model: ''});
  const field = useRef<SecretFieldHandle>(null);
  const mounted = useRef(false), working = useRef(false);
  useSecureScreen(page === 'key' || page === 'endpoint');
  const copy = useCallback((cn: string, en: string) => zh ? cn : en, [zh]);
  const load = useCallback(async () => {
    const [connection, data] = await Promise.all([readEngineChoices(),
      callAgent<{services: Service[]}>('accounts/modelServices')]);
    if (mounted.current) setSnapshot({connection, services: data.services});
  }, []);
  const run = useCallback(async (fn: () => Promise<void>) => {
    if (!mounted.current || working.current) return;
    working.current = true; setBusy(true); setError(''); setNotice('');
    try { await fn(); }
    catch (err) {
      const code = err instanceof Error ? err.message : '';
      const pair = errors[code] ?? errors[(err as {code?: string})?.code ?? ''];
      if (mounted.current) setError(pair ? copy(...pair) :
        /running|queued|BUSY/.test(code) ? copy('请等待任务和队列结束后切换。', 'Finish running and queued work before switching.') :
          copy('操作未确认，请刷新检查连接。', 'Could not confirm the change. Refresh to check your connection.'));
    } finally { working.current = false; if (mounted.current) setBusy(false); }
  }, [copy]);
  useEffect(() => {
    mounted.current = true;
    // Read the native settings owner when entering this full-screen view.
    void run(load);
    return () => { mounted.current = false; };
  }, [load, run]);
  const go = (next: Page) => { setPage(next); setError(''); setNotice(''); setQuery(''); };
  const selected = snapshot && activeService(snapshot);
  const activeKind = typeof selected === 'string' ? selected : selected?.kind;
  const chosen = snapshot?.services.find(s => s.id === serviceId);
  const row = (id: string, label: string, hint: string, onPress: () => void, active = false) =>
    <Pressable key={id} testID={'codex-' + id} onPress={onPress} disabled={busy} accessibilityRole="button"
      accessibilityState={{selected: active, disabled: busy}} style={({pressed}) => [styles.row, {backgroundColor: active || pressed ? p.soft : p.card}]}>
      <View style={styles.info}>
        <Copy color={p.ink} medium size={16}>{label}</Copy>
        {!!hint && <Copy color={p.sub} size={13}>{hint}</Copy>}
      </View>
      <Text style={{color: active ? colors.brand : p.sub, fontSize: 22}}>{active ? '✓' : '›'}</Text>
    </Pressable>;
  const begin = (kind: KeyKind) => {
    setForm({kind, baseUrl: '', model: '', protocol: kind === 'openai' ? 'responses' : 'chat'});
    go(kind === 'openai' ? 'key' : 'endpoint');
  };
  const open = (kind: KeyKind) => snapshot?.services.some(s => s.kind === kind) ? go(kind) : begin(kind);
  const activate = (model: string, label: string) => {
    Alert.alert(copy('切换 Codex 连接？', 'Switch Codex connection?'),
      copy('所有 Codex 对话将使用 ' + label + '。其他引擎的对话不受影响。', 'All Codex chats will use ' + label + '. Chats on other engines are unaffected.'),
      [{text: copy('取消','Cancel'), style: 'cancel'}, {text: copy('切换','Switch'), onPress: () => void run(async () => {
        await callAgent('manageSystemAi', {operation: 'selectCodexConnection', mode: model ? 'magpie' : 'openai', model});
        await load(); onChanged();
        go(model ? 'menu' : 'account');
        setNotice(copy('已切换 Codex 连接。', 'Codex connection updated.'));
      })}]);
  };
  const save = () => void run(async () => {
    if (!field.current) throw new Error('SECRET_EMPTY');
    const result = await field.current.submit<{id: string; discovered: boolean}>('accounts/saveModelService', keyMetadata(form));
    if (!mounted.current) return;
    setServiceId(result.id); go('models');
    setNotice(result.discovered ? copy('已保存。请选择要用于 Codex 的模型。', 'Saved. Choose a model for Codex.') :
      copy('已保存手填的模型 ID，尚未验证上游可用性。', 'Saved the manual model ID. Upstream availability is unverified.'));
    await load(); onChanged();
  });
  const input = (id: string, placeholder: string, value: string, update: (s: string) => void) =>
    <TextInput testID={'codex-' + id} accessibilityLabel={placeholder} editable={!busy} autoCapitalize="none" autoCorrect={false}
      maxLength={id === 'url' ? 512 : 180} value={value} onChangeText={update} autoComplete="off"
      style={[styles.input, {color: p.ink, backgroundColor: p.soft}]} placeholder={placeholder} placeholderTextColor={p.sub}/>;
  const matches = chosen && snapshot ? choicesFor(chosen, snapshot.connection, query) : [];
  return <View style={styles.stack}>
    {page !== 'menu' && <Pressable accessibilityRole="button" disabled={busy} onPress={() => go('menu')} style={styles.back}>
      <Copy color={p.sub}>{copy('‹  连接方式', '‹  Connection methods')}</Copy>
    </Pressable>}
    {page === 'menu' && <>
      <Copy color={p.sub}>{copy('所有 Codex 对话共用一个连接。切换连接不会更换对话引擎。', 'All Codex chats share one connection. Changing it keeps each chat on its current engine.')}</Copy>
      {row('account', copy('官方账号','Official account'), snapshot?.connection.chatgptConnected === false ? copy('ChatGPT · 未登录','ChatGPT · Sign in') : 'ChatGPT',
        () => go('account'), activeKind === 'account')}
      {row('openai', copy('官方 API Key','Official API key'), copy('使用 OpenAI API 额度','Billed to your OpenAI API account'), () => open('openai'), activeKind === 'openai')}
      {row('custom', copy('自定义 API','Custom API'), copy('兼容 OpenAI 的服务地址与密钥','OpenAI-compatible base URL and API key'), () => open('custom'), activeKind === 'custom')}
      {selected && typeof selected !== 'string' && <Copy color={p.sub}>{selected.host} · {selected.activeModel.slice(selected.id.length + 1)}</Copy>}
      <View style={{height: StyleSheet.hairlineWidth, backgroundColor: p.line}}/>
      {row('advanced', copy('高级管理','Advanced'), copy('模型服务商、密钥和路由组','Providers, keys and routing groups'), onManage, activeKind === 'advanced')}
    </>}
    {page === 'account' && (activeKind === 'account' ?
      <ChatGptAccount palette={p} t={t} onChanged={onChanged}/> :
      <Action palette={p} disabled={busy} primary label={copy('使用 ChatGPT 账号','Use ChatGPT account')} onPress={() => activate('', 'ChatGPT')}/>)}
    {(page === 'openai' || page === 'custom') && <>
      <Copy color={p.ink} size={18} medium>{page === 'openai' ? copy('官方 API Key','Official API key') : copy('自定义 API','Custom API')}</Copy>
      {snapshot?.services.filter(s => s.kind === page).map(s => row(s.id, s.host,
        (s.protocol === 'chat' ? 'Chat Completions' : 'Responses') + ' · ' + s.id.slice(-6),
        () => {setServiceId(s.id); go('models');}, !!s.activeModel))}
      <Action palette={p} label={copy('添加连接','Add connection')} disabled={busy} onPress={() => begin(page)}/>
    </>}
    {page === 'endpoint' && <>
      <Copy color={p.ink} size={18} medium>{copy('自定义 API','Custom API')}</Copy>
      <Copy color={p.sub}>{copy('填写 HTTPS 根地址，保留 /v1 等版本路径。请勿在地址中填写密钥。', 'Use the HTTPS base URL including any version path, such as /v1. Leave keys out of the URL.')}</Copy>
      {input('url','https://api.example.com/v1',form.baseUrl,baseUrl => setForm({...form, baseUrl}))}
      <Copy color={p.ink} medium>{copy('接口协议','API format')}</Copy>
      <View style={{flexDirection:'row', gap: 8}}>
        {(['chat','responses'] as Protocol[]).map(protocol => <View key={protocol} style={{flex: 1}}>
          <Action palette={p} primary={form.protocol === protocol} label={protocol === 'chat' ? 'Chat Completions' : 'Responses'}
            onPress={() => setForm({...form, protocol})}/>
        </View>)}
      </View>
      <Copy color={p.ink} medium>{copy('模型 ID（选填）','Model ID (optional)')}</Copy>
      {input('model',copy('留空自动获取模型列表','Leave blank to fetch models'),form.model,model => setForm({...form, model}))}
      <Action primary palette={p} label={copy('下一步','Next')} disabled={!form.baseUrl.trim()} onPress={() => {
        try {keyMetadata(form); go('key');}
        catch (problem) {const pair = errors[(problem as Error).message]; setError(copy(...pair));}
      }}/>
    </>}
    {page === 'key' && <>
      <Copy color={p.ink} medium size={18}>{form.kind === 'openai' ? copy('官方 API Key','Official API key') : copy('自定义 API','Custom API')}</Copy>
      <Copy color={p.sub}>{copy('密钥将用于以下服务。只连接你信任的地址。','The key will be used for the following service. Only connect to a trusted endpoint.')}</Copy>
      <Copy color={p.ink} medium>{form.kind === 'openai' ? 'https://api.openai.com/v1' : form.baseUrl.trim()}</Copy>
      {form.kind === 'custom' && <Action palette={p} disabled={busy} label={copy('修改地址或协议','Edit address or protocol')} onPress={() => go('endpoint')}/>}
      <SecretField ref={field} key={form.kind + form.baseUrl + form.protocol} placeholder="API Key"
        textColor={p.ink} placeholderColor={p.sub} onSubmitEditing={save} style={[styles.input,{backgroundColor:p.soft}]}/>
      <Copy color={p.sub}>{form.model.trim() ? copy('将保存指定的模型 ID，不会发送测试请求。','Saves the specified model ID without a test request.') :
        copy('保存时会向该服务获取模型列表，不发送对话。','Saving fetches the model list without sending chat content.')}</Copy>
      <Action primary disabled={busy} palette={p} label={form.model.trim() ? copy('保存','Save') : copy('保存并获取模型','Save and fetch models')} onPress={save}/>
    </>}
    {page === 'models' && <>
      <Copy color={p.ink} size={18} medium>{chosen?.host ?? copy('选择模型','Choose a model')}</Copy>
      {chosen && snapshot && choicesFor(chosen, snapshot.connection, '').length > 8 &&
        input('search',copy('搜索模型','Find a model'),query,setQuery)}
      {!matches.length && !busy && <Copy color={p.sub}>{copy('没有匹配的模型，请刷新或检查模型服务。','No matching models. Refresh or check the provider.')}</Copy>}
      <ModelRows palette={p} choices={matches} busy={busy} onSelect={(id,label) => activate(id, (chosen?.host ?? '') + ' · ' + label)}/>
    </>}
    {busy && <ActivityIndicator color={colors.brand}/>}
    {!!error && <Copy color={danger}>{error}</Copy>}
    {!!notice && !error && <Copy color={p.sub}>{notice}</Copy>}
    {page !== 'endpoint' && page !== 'key' && <Action disabled={busy} palette={p} label={copy('刷新','Refresh')} onPress={() => void run(load)}/>}
  </View>;
}

const styles = StyleSheet.create({
  stack: {gap: 14}, info: {flex: 1, gap: 5}, back: {paddingVertical: 8},
  row: {minHeight: 68, borderRadius: 14, paddingHorizontal: 14, paddingVertical: 12, flexDirection: 'row', alignItems: 'center', gap: 8},
  input: {height: 52, paddingHorizontal: 14, borderRadius: 12, fontSize: 15},
});
