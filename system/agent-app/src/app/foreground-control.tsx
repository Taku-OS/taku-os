import React, {useCallback, useEffect, useState} from 'react';
import {ActivityIndicator, Pressable, ScrollView, StyleSheet, Switch, Text, TextInput, View} from 'react-native';
import {SafeAreaView} from 'react-native-safe-area-context';
import {useRouter} from 'expo-router';
import {useLocales} from 'expo-localization';
import {callAgent} from '../native/agent';
import {colors} from '../theme';

type Settings = {revision: string; deniedPackages: string[]; defaultDeniedPackages: string[]; retentionDays: number};
type Status = {active: boolean; reason: string; settings: Settings};
type Entry = {at: number; action: string; packageName: string; outcome: string; caller: string; threadId: string; screenshotHash: string};
const call = <T,>(operation: string, args: Record<string, unknown> = {}) => callAgent<T>('foreground', {operation, args});

export default function ForegroundControlSettings() {
  const router = useRouter();
  const zh = useLocales()[0]?.languageCode === 'zh';
  const [status, setStatus] = useState<Status | null>(null);
  const [entries, setEntries] = useState<Entry[]>([]);
  const [busy, setBusy] = useState(true);
  const [error, setError] = useState('');
  const [packageName, setPackageName] = useState('');
  const refresh = useCallback(async () => {
    setBusy(true); setError('');
    try {
      const [current, audit] = await Promise.all([call<Status>('status'), call<{entries: Entry[]}>('audit', {limit: 100})]);
      setStatus(current); setEntries(audit.entries.slice().reverse());
    } catch (failure) { setError(String(failure)); }
    finally { setBusy(false); }
  }, []);
  useEffect(() => {
    let current = true;
    void Promise.all([call<Status>('status'), call<{entries: Entry[]}>('audit', {limit: 100})])
      .then(([value, audit]) => { if (current) { setStatus(value); setEntries(audit.entries.slice().reverse()); } })
      .catch(failure => { if (current) setError(String(failure)); })
      .finally(() => { if (current) setBusy(false); });
    return () => { current = false; };
  }, []);
  const change = async (next: string[]) => {
    setBusy(true); setError('');
    try { setStatus(await call<Status>('status', {deniedPackages: next, revision: status?.settings.revision})); setPackageName(''); }
    catch (failure) { setError(String(failure)); }
    finally { setBusy(false); }
  };
  const labels = status ? [...new Set([...status.settings.defaultDeniedPackages, ...status.settings.deniedPackages])].sort() : [];
  return <SafeAreaView style={styles.page}>
    <View style={styles.header}>
      <Pressable accessibilityRole="button" onPress={() => router.back()}><Text style={styles.link}>{zh ? '返回' : 'Back'}</Text></Pressable>
      <Text style={styles.title}>{zh ? '主畫面控制' : 'Foreground control'}</Text>
      <Pressable accessibilityRole="button" disabled={busy} onPress={() => void refresh()}><Text style={styles.link}>{zh ? '重新整理' : 'Refresh'}</Text></Pressable>
    </View>
    <ScrollView contentContainerStyle={styles.content}>
      {busy && <ActivityIndicator color={colors.ink}/>}
      {!!error && <Text accessibilityRole="alert" style={styles.error}>{error}</Text>}
      {status && <>
        <Text style={styles.heading}>{zh ? '目前狀態' : 'Current state'}</Text>
        <Text style={styles.body}>{status.active ? (zh ? '正在控制主畫面' : 'Controlling the foreground app') : (zh ? '未控制主畫面' : 'Not controlling the foreground app')}</Text>
        {status.active && <Pressable accessibilityRole="button" disabled={busy} style={styles.button} onPress={() => {
          setBusy(true);
          void call('stop').then(refresh).catch(failure => {setError(String(failure)); setBusy(false);});
        }}><Text style={styles.buttonLabel}>{zh ? '停止並接管' : 'Stop and take over'}</Text></Pressable>}
        <Text style={styles.heading}>{zh ? '禁止控制的敏感 App' : 'Sensitive apps excluded from control'}</Text>
        <Text style={styles.body}>{zh ? '開啟的項目會阻擋觀察與操作。移除限制後，Agent 可以在你要求時操作該 App；鎖屏與安全視窗仍保持保護。' : 'Enabled entries block observation and input. Removing an entry lets the Agent use that app when requested. Lock screens and secure windows remain protected.'}</Text>
        <View style={styles.add}>
          <TextInput style={styles.input} value={packageName} onChangeText={setPackageName} autoCapitalize="none" autoCorrect={false} placeholder={zh ? 'App 套件名稱' : 'App package name'} accessibilityLabel={zh ? '新增敏感 App' : 'Add sensitive app'}/>
          <Pressable accessibilityRole="button" disabled={busy || !packageName.trim()} onPress={() => void change([...new Set([...status.settings.deniedPackages, packageName.trim()])])}><Text style={styles.link}>{zh ? '新增' : 'Add'}</Text></Pressable>
        </View>
        {labels.map(name => <View key={name} style={styles.row}>
          <Text style={styles.package}>{name}</Text>
          <Switch accessibilityLabel={name} disabled={busy} value={status.settings.deniedPackages.includes(name)}
            trackColor={{true: colors.brand, false: colors.switchOff}}
            onValueChange={blocked => void change(blocked ? [...status.settings.deniedPackages, name] : status.settings.deniedPackages.filter(value => value !== name))}/>
        </View>)}
        <Text style={styles.heading}>{zh ? '最近七天操作紀錄' : 'Activity from the last seven days'}</Text>
        <Text style={styles.body}>{zh ? '僅保留截圖雜湊，不保存截圖、輸入文字或畫面文字。' : 'Only screenshot hashes are kept. Screenshots, typed text and screen text are not stored.'}</Text>
        {!entries.length && <Text style={styles.body}>{zh ? '尚無操作紀錄' : 'No activity recorded'}</Text>}
        {entries.map((entry, index) => <View style={styles.audit} key={`${entry.at}-${index}`}>
          <Text style={styles.body}>{new Date(entry.at).toLocaleString()} · {entry.action} · {entry.outcome}</Text>
          <Text style={styles.package}>{entry.packageName}</Text>
          <Text selectable style={styles.detail}>{entry.threadId || entry.caller}</Text>
        </View>)}
      </>}
    </ScrollView>
  </SafeAreaView>;
}
const styles = StyleSheet.create({
  page: {flex: 1, backgroundColor: colors.white},
  header: {padding: 20, gap: 16, flexDirection: 'row', alignItems: 'center'},
  title: {flex: 1, fontSize: 20, fontWeight: '600', color: colors.ink},
  content: {padding: 24, paddingBottom: 60, gap: 12},
  heading: {fontSize: 18, fontWeight: '600', color: colors.ink, marginTop: 20},
  body: {fontSize: 14, lineHeight: 22, color: colors.ink},
  link: {fontSize: 14, color: colors.ink, paddingVertical: 10},
  error: {color: '#B52642'},
  row: {flexDirection: 'row', alignItems: 'center', gap: 16, paddingVertical: 8},
  package: {flex: 1, fontSize: 13, color: colors.ink},
  add: {flexDirection: 'row', alignItems: 'center', gap: 12},
  input: {flex: 1, padding: 12, borderWidth: 1, borderColor: colors.switchOff, borderRadius: 8, color: colors.ink},
  button: {backgroundColor: colors.ink, padding: 16, borderRadius: 12, alignSelf: 'flex-start'},
  buttonLabel: {color: colors.white},
  audit: {paddingVertical: 12, borderBottomWidth: 1, borderColor: colors.switchOff},
  detail: {fontSize: 11, color: colors.secondary},
});
