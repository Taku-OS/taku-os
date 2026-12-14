import React, {useCallback, useEffect, useRef, useState, type ReactNode} from 'react';
import {ActivityIndicator, Alert, AppState, Keyboard, Modal, Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import {useFocusEffect, useRouter} from 'expo-router';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import Svg, {Path} from 'react-native-svg';
import {callAgent} from '../native/agent';
import {engineName, engines, type AssistantConnection, type ChatEngineBinding, type Engine} from '../model/assistantConnection';
import {EnginePicker, readEngineChoices} from '../settings/EnginePicker';
import {chatColors, chatType, getChatAppearance, themedStyles} from './chatTheme';
import {containsChinese} from '../theme';

export type SwitchChatEngine = (binding: ChatEngineBinding, engine: Engine) => void;

async function readBinding(threadId: string) {
  const value = await callAgent<ChatEngineBinding>('manageSystemAi', {operation: 'readChatEngine', threadId});
  if (value.threadId !== threadId || !engines.includes(value.runtime) || (threadId && !value.revision))
    throw new Error('RUNTIME_CHANGED');
  return value;
}

/** Keyed by the visible conversation. A delayed response cannot rename or retarget another task. */
export function ChatEngineTitle({threadId, title, zh, busy, blocked, children, onChoose}: {
  threadId: string; title: string; zh: boolean; busy: boolean; blocked: boolean;
  children?: ReactNode; onChoose: SwitchChatEngine;
}) {
  const router = useRouter(), insets = useSafeAreaInsets();
  const [binding, setBinding] = useState<ChatEngineBinding | null>(null);
  const [menu, setMenu] = useState<{binding: ChatEngineBinding; choices: AssistantConnection} | null>(null);
  const [open, setOpen] = useState(false);
  const [failed, setFailed] = useState(false);
  const live = useRef(false);
  const light = getChatAppearance() === 'light';
  const palette = {ink: light ? '#171719' : '#F5F5F5', sub: light ? '#67676D' : '#B4B4BA',
    line: light ? '#E5E5E8' : '#38383D', soft: light ? '#F1F1F4' : '#353539'};
  useFocusEffect(useCallback(() => {
    live.current = true;
    let retired = false;
    const update = () => {
      if (!busy) void readBinding(threadId).then(value => {
        if (!retired) setBinding(value);
      }, () => { if (!retired) setBinding(null); });
    };
    update();
    const watcher = AppState.addEventListener('change', state => { if (state === 'active') update(); });
    return () => { retired = true; live.current = false; watcher.remove(); };
  }, [threadId, busy]));

  useEffect(() => {
    if (!open) return;
    let retired = false;
    let retry: ReturnType<typeof setTimeout> | undefined;
    async function load(attempt: number) {
      try {
        const [fresh, choices] = await Promise.all([readBinding(threadId), readEngineChoices()]);
        if (retired) return;
        setBinding(fresh);
        setMenu({binding: fresh, choices});
        if (attempt < 5 && choices.agy?.installed && choices.agy.state === 'checking')
          retry = setTimeout(() => void load(attempt + 1), 1800);
      } catch { if (!retired) setFailed(true); }
    }
    void load(0);
    return () => { retired = true; clearTimeout(retry); };
  }, [open, threadId]);

  const close = () => { setOpen(false); setMenu(null); setFailed(false); };
  const label = binding ? engineName(binding.runtime) : (zh ? '对话引擎' : 'Engine');
  const select = (engine: Engine, name: string) => {
    if (!menu || busy || blocked) return;
    const target = menu.binding;
    if (!threadId) { close(); onChoose(target, engine); return; }
    Alert.alert(zh ? '这条对话改用 ' + name + '？' : 'Use ' + name + ' in this chat?',
      zh ? '下次发送时会向新引擎提供近期对话摘录。草稿留在本机，其他对话和默认引擎不变。'
        : 'Your next message will share recent chat excerpts with this engine. Drafts stay on this device. Other chats and your default stay the same.',
      [{text: zh ? '取消' : 'Cancel', style: 'cancel'}, {text: zh ? '切换' : 'Switch', onPress: () => {
        if (!live.current) return;
        close();
        onChoose(target, engine);
      }}]);
  };
  const indicator = <View style={styles.indicator}>
    <Text numberOfLines={1} style={children ? styles.engine : styles.subtitle}>{label}</Text>
    <Svg width={12} height={12} viewBox="0 0 12 12">
      <Path d="M2.5 4.5 6 8l3.5-3.5" fill="none" stroke={chatColors.textSecondary} strokeWidth={1.5} strokeLinecap="round" strokeLinejoin="round"/>
    </Svg>
  </View>;
  return <>
    <Pressable testID="chat-engine" accessibilityRole="button" accessibilityState={{expanded: open, disabled: busy}}
      disabled={busy} accessibilityLabel={title + ', ' + label + (zh ? '，切换对话引擎' : ', switch chat engine')}
      onPress={() => { Keyboard.dismiss(); setOpen(true); }}
      style={({pressed}) => [styles.title, pressed && {opacity: 0.65}]}>
      {children ? <View style={styles.main}>{children}{indicator}</View>
        : <><Text testID="chat-title" numberOfLines={1} style={[chatType.bodyXlMedium(containsChinese(title)), {color: chatColors.textPrimary}]}>{title}</Text>
          {indicator}</>}
    </Pressable>
    {open && <Modal visible transparent animationType="slide" onRequestClose={close}>
      <View style={{flex: 1, justifyContent: 'flex-end', backgroundColor: 'rgba(0,0,0,.54)'}}>
        <Pressable style={{flex: 1}} onPress={close} accessibilityRole="button" accessibilityLabel={zh ? '关闭' : 'Close'}/>
        <View style={{backgroundColor: light ? '#FFFFFF' : '#242427', borderTopLeftRadius: 28, borderTopRightRadius: 28,
          paddingHorizontal: 20, paddingBottom: Math.max(18, insets.bottom), maxHeight: '82%'}}>
          <View style={{alignSelf: 'center', width: 36, height: 4, marginVertical: 14, borderRadius: 2, backgroundColor: palette.line}}/>
          <View style={{flexDirection: 'row', alignItems: 'center'}}>
            <Text style={{flex: 1, color: palette.ink, fontSize: 20, includeFontPadding: false, fontFamily: 'TakuChineseMedium'}}>
              {zh ? '此对话的引擎' : 'Engine for this chat'}
            </Text>
            <Pressable onPress={close} accessibilityRole="button" style={{padding: 12}}><Text style={{color: palette.ink}}>{zh ? '完成' : 'Done'}</Text></Pressable>
          </View>
          <Text numberOfLines={1} style={{fontSize: 14, color: palette.sub, marginBottom: 16}}>
            {children ? (zh ? 'TAKU 主对话' : 'TAKU main chat') : title}
          </Text>
          <ScrollView>
            {failed ? <Text style={{color: palette.sub}}>{zh ? '暂时无法读取引擎，请稍后重试。' : 'Cannot read engines. Try again later.'}</Text> :
              menu ? <EnginePicker connection={menu.choices} selected={menu.binding.runtime} palette={palette} zh={zh}
                busy={busy || blocked} onChoose={select} openAccounts={() => { close(); router.push('/system-ai?section=account'); }}/> :
                <ActivityIndicator color={palette.sub} style={{height: 120}}/>}
            <Text style={{fontSize: 14, color: palette.sub, paddingVertical: 16}}>{blocked
              ? (zh ? '请等任务、队列和待确认操作结束后再切换。' : 'Finish queued or running work and pending approvals before switching.')
              : (zh ? '仅影响这条对话，默认引擎不变。' : 'Only this chat changes. Your default stays the same.')}</Text>
          </ScrollView>
        </View>
      </View>
    </Modal>}
  </>;
}

const styles = themedStyles(() => StyleSheet.create({
  title: {position: 'absolute', left: 65, right: 65, minHeight: 46, justifyContent: 'center', alignItems: 'center'},
  indicator: {flexDirection: 'row', alignItems: 'center', gap: 4, flexShrink: 1},
  main: {flexDirection: 'row', alignItems: 'center', gap: 8},
  engine: {fontSize: 15, includeFontPadding: false, fontFamily: 'TakuChineseMedium', color: chatColors.textPrimary, flexShrink: 1},
  subtitle: {fontSize: 12, includeFontPadding: false, fontFamily: 'TakuChinese', color: chatColors.textSecondary},
}));
