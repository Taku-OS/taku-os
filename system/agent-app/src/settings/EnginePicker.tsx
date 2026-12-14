import type {ConnectionText} from '../i18n/connections';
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
export function EnginePicker({connection, selected, scope, palette, text, busy, onChoose, openAccounts, openCodex}: {
  connection: AssistantConnection;
  selected?: Engine;
  scope: 'chat' | 'default';
  palette: EnginePalette;
  text: ConnectionText;
  busy: boolean;
  onChoose: (engine: Engine, name: string) => void;
  openAccounts: () => void;
  openCodex: () => void;
}) {
  return <View>{engineRows(connection, selected, scope).map(({engine, title, state, subtitle, checked, setup}) => {
    const sub = state === 'ready' ? (subtitle === 'Magpie' ? text('apiConnection') : subtitle)
      : state === 'needs_login' ? (setup === 'provisioned' ? text('signedOut') : text('providerLogin', {provider: subtitle}))
      : state === 'missing' || state === 'agy_missing' ? text('missing')
      : state === 'checking' ? text('checking') : text('unavailable');
    const select = () => {
      if (busy) return;
      if (setup === 'codex' && (checked || state !== 'ready')) { openCodex(); return; }
      if (state !== 'ready') {
        if (state === 'needs_login' && setup === 'google') { openAccounts(); return; }
        Alert.alert(title, text('kept', {status: sub}),
          [{text: text('ok')}]);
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
