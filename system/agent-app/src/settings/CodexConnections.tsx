import React, {useCallback, useEffect, useRef, useState} from 'react';
import {ActivityIndicator, Alert, Pressable, StyleSheet, Text, TextInput, View} from 'react-native';
import {callAgent} from '../native/agent';
import {SecretField, type SecretFieldHandle} from '../native/SecretField';
import {Action, ChatGptAccount, Copy, danger, useSecureScreen, type AccountPalette} from './AccountSettings';
import {codexConnections} from '../model/assistantConnection';
import {readEngineChoices} from './EnginePicker';
import {colors} from '../theme';
import {connectionErrorKey, type ConnectionKey, type ConnectionText} from '../i18n/connections';
import type {AccountText} from '../i18n/accounts';
import {activeService, choicesFor, keyMetadata, type ConnectionSnapshot, type KeyKind, type Protocol, type Service, type ServiceForm} from '../model/codexConnections';

type Props = {palette: AccountPalette; text: ConnectionText; t: AccountText; onChanged: () => void; onManage: () => void};
type Page = 'menu' | 'account' | 'custom' | 'openai' | 'endpoint' | 'key' | 'models';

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

export function CodexConnections({palette: p, text, t, onChanged, onManage}: Props) {
  const [page, setPage] = useState<Page>('menu');
  const [snapshot, setSnapshot] = useState<ConnectionSnapshot>();
  const [error, setError] = useState<ConnectionKey | ''>('');
  const [notice, setNotice] = useState<ConnectionKey | ''>('');
  const [busy, setBusy] = useState(false);
  const [serviceId, setServiceId] = useState('');
  const [query, setQuery] = useState('');
  const [form, setForm] = useState<ServiceForm>({kind: 'custom', baseUrl: '', protocol: 'chat', model: ''});
  const field = useRef<SecretFieldHandle>(null);
  const mounted = useRef(false), working = useRef(false);
  useSecureScreen(page === 'key' || page === 'endpoint');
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
      if (mounted.current) setError(connectionErrorKey(err));
    } finally { working.current = false; if (mounted.current) setBusy(false); }
  }, []);
  useEffect(() => {
    mounted.current = true;
    // Read the native settings owner when entering this full-screen view.
    void run(load);
    return () => { mounted.current = false; };
  }, [load, run]);
  const go = (next: Page) => { setPage(next); setError(''); setNotice(''); setQuery(''); };
  const connections = snapshot ? codexConnections(snapshot.connection) : [];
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
    Alert.alert(text('switchCodex'),
      text('switchCodexBody', {label}),
      [{text: text('cancel'), style: 'cancel'}, {text: text('switchAction'), onPress: () => void run(async () => {
        await callAgent('manageSystemAi', {operation: 'selectCodexConnection', mode: model ? 'magpie' : 'openai', model});
        await load(); onChanged();
        go(model ? 'menu' : 'account');
        setNotice('changedCodex');
      })}]);
  };
  const save = () => void run(async () => {
    if (!field.current) throw new Error('SECRET_EMPTY');
    const result = await field.current.submit<{id: string; discovered: boolean}>('accounts/saveModelService', keyMetadata(form));
    if (!mounted.current) return;
    setServiceId(result.id); go('models');
    setNotice(result.discovered ? 'savedModelList' : 'savedManual');
    await load(); onChanged();
  });
  const input = (id: string, placeholder: string, value: string, update: (s: string) => void) =>
    <TextInput testID={'codex-' + id} accessibilityLabel={placeholder} editable={!busy} autoCapitalize="none" autoCorrect={false}
      maxLength={id === 'url' ? 512 : 180} value={value} onChangeText={update} autoComplete="off"
      style={[styles.input, {color: p.ink, backgroundColor: p.soft}]} placeholder={placeholder} placeholderTextColor={p.sub}/>;
  const matches = chosen && snapshot ? choicesFor(chosen, snapshot.connection, query) : [];
  return <View style={styles.stack}>
    {page !== 'menu' && <Pressable accessibilityRole="button" disabled={busy} onPress={() => go('menu')} style={styles.back}>
      <Copy color={p.sub}>{text('methods')}</Copy>
    </Pressable>}
    {page === 'menu' && <>
      <Copy color={p.sub}>{text('sharedRoute')}</Copy>
      {connections.includes('chatgpt') && row('account', text('officialAccount'), snapshot?.connection.chatgptConnected === false ? text('chatGptLogin') : 'ChatGPT',
        () => go('account'), activeKind === 'account')}
      {connections.includes('openai_api') && row('openai', text('officialKey'), text('billing'), () => open('openai'), activeKind === 'openai')}
      {connections.includes('custom_api') && row('custom', text('customApi'), text('customHint'), () => open('custom'), activeKind === 'custom')}
      {selected && typeof selected !== 'string' && <Copy color={p.sub}>{selected.host} · {selected.activeModel.slice(selected.id.length + 1)}</Copy>}
      <View style={{height: StyleSheet.hairlineWidth, backgroundColor: p.line}}/>
      {row('advanced', text('advanced'), text('advancedHint'), onManage, activeKind === 'advanced')}
    </>}
    {page === 'account' && (activeKind === 'account' ?
      <ChatGptAccount palette={p} t={t} onChanged={onChanged}/> :
      <Action palette={p} disabled={busy} primary label={text('useChatGpt')} onPress={() => activate('', 'ChatGPT')}/>)}
    {(page === 'openai' || page === 'custom') && <>
      <Copy color={p.ink} size={18} medium>{page === 'openai' ? text('officialKey') : text('customApi')}</Copy>
      {snapshot?.services.filter(s => s.kind === page).map(s => row(s.id, s.host,
        text(s.protocol) + ' · ' + s.id.slice(-6),
        () => {setServiceId(s.id); go('models');}, !!s.activeModel))}
      <Action palette={p} label={text('addConnection')} disabled={busy} onPress={() => begin(page)}/>
    </>}
    {page === 'endpoint' && <>
      <Copy color={p.ink} size={18} medium>{text('customApi')}</Copy>
      <Copy color={p.sub}>{text('baseHint')}</Copy>
      {input('url','https://api.example.com/v1',form.baseUrl,baseUrl => setForm({...form, baseUrl}))}
      <Copy color={p.ink} medium>{text('protocol')}</Copy>
      <View style={{flexDirection:'row', gap: 8}}>
        {(['chat','responses'] as Protocol[]).map(protocol => <View key={protocol} style={{flex: 1}}>
          <Action palette={p} primary={form.protocol === protocol} label={text(protocol)}
            onPress={() => setForm({...form, protocol})}/>
        </View>)}
      </View>
      <Copy color={p.ink} medium>{text('modelId')}</Copy>
      {input('model',text('discoverHint'),form.model,model => setForm({...form, model}))}
      <Action primary palette={p} label={text('next')} disabled={!form.baseUrl.trim()} onPress={() => {
        try {keyMetadata(form); go('key');}
        catch (problem) { setError(connectionErrorKey(problem)); }
      }}/>
    </>}
    {page === 'key' && <>
      <Copy color={p.ink} medium size={18}>{form.kind === 'openai' ? text('officialKey') : text('customApi')}</Copy>
      <Copy color={p.sub}>{text('trustEndpoint')}</Copy>
      <Copy color={p.ink} medium>{form.kind === 'openai' ? 'https://api.openai.com/v1' : form.baseUrl.trim()}</Copy>
      {form.kind === 'custom' && <Action palette={p} disabled={busy} label={text('editEndpoint')} onPress={() => go('endpoint')}/>}
      <SecretField ref={field} key={form.kind + form.baseUrl + form.protocol} placeholder={text('keyField')}
        textColor={p.ink} placeholderColor={p.sub} onSubmitEditing={save} style={[styles.input,{backgroundColor:p.soft}]}/>
      <Copy color={p.sub}>{form.model.trim() ? text('manualHint') :
        text('saveHint')}</Copy>
      <Action primary disabled={busy} palette={p} label={form.model.trim() ? text('save') : text('fetchModels')} onPress={save}/>
    </>}
    {page === 'models' && <>
      <Copy color={p.ink} size={18} medium>{chosen?.host ?? text('pickModel')}</Copy>
      {chosen && snapshot && choicesFor(chosen, snapshot.connection, '').length > 8 &&
        input('search',text('findModel'),query,setQuery)}
      {!matches.length && !busy && <Copy color={p.sub}>{text('noMatches')}</Copy>}
      <ModelRows palette={p} choices={matches} busy={busy} onSelect={(id,label) => activate(id, (chosen?.host ?? '') + ' · ' + label)}/>
    </>}
    {busy && <ActivityIndicator color={colors.brand}/>}
    {!!error && <Copy color={danger}>{text(error)}</Copy>}
    {!!notice && !error && <Copy color={p.sub}>{text(notice)}</Copy>}
    {page !== 'endpoint' && page !== 'key' && <Action disabled={busy} palette={p} label={text('refresh')} onPress={() => void run(load)}/>}
  </View>;
}

const styles = StyleSheet.create({
  stack: {gap: 14}, info: {flex: 1, gap: 5}, back: {paddingVertical: 8},
  row: {minHeight: 68, borderRadius: 14, paddingHorizontal: 14, paddingVertical: 12, flexDirection: 'row', alignItems: 'center', gap: 8},
  input: {height: 52, paddingHorizontal: 14, borderRadius: 12, fontSize: 15},
});
