import React from 'react';
import {Alert, Pressable, Text, View} from 'react-native';
import {callAgent} from '../native/agent';
import {engineRows, type AssistantConnection, type Engine} from '../model/assistantConnection';
import {colors} from '../theme';

export type EnginePalette = {ink: string; sub: string; line: string; soft: string};

/** Load provider status only when the list opens. The settings summary needs only the binding. */
export async function readEngineChoices(): Promise<AssistantConnection> {
  const connection = await callAgent<AssistantConnection>('manageSystemAi', {operation: 'readConnection'});
  if (connection.mode === 'openai') {
    const account = await callAgent<{connected: boolean}>('manageSystemAi', {operation: 'readAccount'}).catch(() => null);
    if (account) connection.chatgptConnected = account.connected;
  }
  return connection;
}

/** The parent supplies exactly one selection and one action. This list never writes either scope. */
export function EnginePicker({connection, selected, palette, zh, busy, onChoose, openAccounts, openCodex}: {
  connection: AssistantConnection;
  selected?: Engine;
  palette: EnginePalette;
  zh: boolean;
  busy: boolean;
  onChoose: (engine: Engine, name: string) => void;
  openAccounts: () => void;
  openCodex: () => void;
}) {
  return <View>{engineRows(connection, selected).map(({engine, title, state, subtitle, checked}) => {
    const sub = state === 'ready' ? (subtitle === 'Magpie' ? (zh ? 'API 连接' : 'API connection') : subtitle) : (state === 'needs_login' ?
      (engine === 'claude_acp' ? (zh ? '未登录' : 'Not signed in') : subtitle + (zh ? ' · 未登录' : ' · Sign in')) :
      state === 'missing' || state === 'agy_missing' ? (zh ? '未安装' : 'Not installed') :
      state === 'checking' ? (zh ? '检查中…' : 'Checking…') : (zh ? '暂不可用' : 'Unavailable'));
    const select = () => {
      if (busy) return;
      if (engine === 'codex' && (checked || state === 'needs_login')) { openCodex(); return; }
      if (state !== 'ready') {
        if (state === 'needs_login' && engine !== 'claude_acp') { openAccounts(); return; }
        Alert.alert(title, sub + (zh ? '。引擎设置保持不变。' : '. Your engine settings are unchanged.'),
          [{text: zh ? '知道了' : 'OK'}]);
        return;
      }
      if (!checked) onChoose(engine, title);
    };
    return <Pressable key={engine} testID={'engine-option-' + engine} accessibilityRole="radio"
      accessibilityLabel={title + ', ' + sub} accessibilityState={{checked, disabled: busy}}
      disabled={busy} onPress={select} style={({pressed}) => ({flexDirection: 'row', alignItems: 'center',
        minHeight: 72, borderRadius: 16, paddingHorizontal: 16, backgroundColor: pressed || checked ? palette.soft : 'transparent'})}>
      <View style={{flex: 1, gap: 4, paddingVertical: 12}}>
        <Text style={{fontFamily: 'TakuChineseMedium', fontSize: 16, includeFontPadding: false, color: palette.ink}}>{title}</Text>
        <Text style={{fontFamily: 'TakuChinese', fontSize: 13, includeFontPadding: false, color: palette.sub}}>{sub}</Text>
      </View>
      {checked ? <Text style={{color: colors.brand, fontSize: 22, fontWeight: '600'}}>✓</Text> : null}
    </Pressable>;
  })}</View>;
}
