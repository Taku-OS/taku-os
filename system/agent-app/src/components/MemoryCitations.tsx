import React, {useCallback, useEffect, useRef, useState} from 'react';
import {Alert, AppState, KeyboardAvoidingView, Modal, Pressable, ScrollView, StyleSheet, TextInput, View} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import Svg, {Path} from 'react-native-svg';
import {content, main, radii, spacing} from '../feed/feedTokens';
import {toneColor, useCardTheme, usePalette} from '../feed/cardTheme';
import {FeedButton, FeedPressable, FeedText} from '../feed/feedVisual';
import type {Language} from '../i18n';
import type {MainReply} from '../model/genui';
import {callAgent} from '../native/agent';

type Entry = {index: number; kind: 'explicit' | 'chat'; source: string; seenAt: string; body: string};
type Write = 'edit' | 'stop' | 'forget';
type Receipt = {state: 'applied' | 'unavailable' | 'invalid'};
const changes = new Set<(id: string) => void>();

/** History contains references only. Fetch the quote on open and release it on close or background. */
export function MemoryCitations({reply, language}: {reply: MainReply; language: Language}) {
  const {bottom} = useSafeAreaInsets();
  const zh = language === 'zh', colors = usePalette(), theme = useCardTheme();
  const {threadId, turnId, memoryCitations: refs} = reply.provenance;
  const [count, setCount] = useState<number>();
  const [entries, setEntries] = useState<Entry[]>();
  const [open, setOpen] = useState(false);
  const [editing, setEditing] = useState<number>();
  const [draft, setDraft] = useState('');
  const [note, setNote] = useState('');
  const [busy, setBusy] = useState(false);
  const generation = useRef(0);
  const writing = useRef(false);
  const own = useRef<(id: string) => void>(null);
  const unavailable = zh ? '记忆已不可用' : 'Memory no longer available';
  const retry = zh ? '无法读取记忆，点此重试' : 'Cannot read memory. Tap to retry';
  const cancel = zh ? '取消' : 'Cancel';
  const title = zh ? '回答依据' : 'Memory sources';
  const details = useCallback((action: string) => ({
    threadId, turnId, replyId: reply.id, replyRevision: reply.revision, action,
  }), [threadId, turnId, reply.id, reply.revision]);

  const close = useCallback(() => {
    generation.current++;
    setOpen(false); setEntries(undefined); setEditing(undefined); setDraft(''); setNote('');
  }, []);
  const load = useCallback((show: boolean) => {
    const ticket = ++generation.current;
    return callAgent<{items: Entry[]}>('memoryCitation', details(show ? 'read' : 'check')).then(({items}) => {
      if (ticket !== generation.current) return;
      setCount(items.length);
      if (show) setEntries(items);
    }, () => {
      if (ticket !== generation.current) return;
      setCount(undefined);
      if (show) setNote(retry);
    });
  }, [details, retry]);
  const inspect = () => {
    setOpen(true); setEntries(undefined); setNote('');
    void load(true);
  };
  const invalidate = useCallback(() => { generation.current++; }, []);
  useEffect(() => {
    const changed = (id: string) => {
      if (refs?.some(ref => ref.id === id)) { close(); void load(false); }
    };
    own.current = changed;
    changes.add(changed);
    const subscription = AppState.addEventListener('change', state => {
      if (state === 'active') void load(false);
      else close();
    });
    void load(false);
    return () => { invalidate(); changes.delete(changed); subscription.remove(); };
  }, [refs, close, load, invalidate]);

  const write = async (index: number, action: Write) => {
    const ref = refs?.[index];
    if (!ref || writing.current) return;
    writing.current = true;
    setBusy(true);
    const ticket = ++generation.current;
    try {
      const receipt = await callAgent<Receipt>('memoryCitation', {...details(action), index,
        ...(action === 'edit' ? {replacement: draft.trim()} : {})});
      if (receipt.state === 'invalid') {
        if (generation.current === ticket) setNote(zh ? '请使用单行文字，不要包含密码或验证码。' : 'Use one line without passwords or verification codes.');
        return;
      }
      if (generation.current === ticket) {
        setDraft(''); setEditing(undefined);
        setEntries(items => items?.filter(item => item.index !== index));
        setCount((entries?.length ?? 1) - 1);
        setNote(receipt.state === 'unavailable' ? unavailable : action === 'edit'
          ? zh ? '已更正。下次回答会使用新版，这条旧引用已失效。' : 'Updated for future answers. The previous quote is no longer available.'
          : action === 'stop' ? zh ? '已停止使用，原文仍保存在本机。' : 'No longer shared. The original is still on this device.'
          : zh ? '已忘记这条记忆。' : 'Memory forgotten.');
      }
      for (const notify of changes) if (notify !== own.current) notify(ref.id);
    } catch {
      if (generation.current === ticket) {
        setEntries(undefined); setEditing(undefined); setDraft('');
        setNote(zh ? '未能确认修改结果，点此重新读取。' : 'Could not confirm the change. Tap to reload.');
      }
    } finally { writing.current = false; setBusy(false); }
  };
  const confirm = (item: Entry, action: 'stop' | 'forget') => {
    const forget = action === 'forget';
    const label = forget ? zh ? '忘记' : 'Forget' : zh ? '停止使用' : 'Stop using';
    Alert.alert(zh ? label + '这条记忆？' : label + ' this memory?', forget
      ? zh ? '记忆原文会被删除，聊天记录仍会保留。' : 'This deletes the saved memory. Your conversation will remain.'
      : zh ? '原文保留在本机，Taku 将不再引用它。' : 'Keep it on this device and withdraw permission to use it.',
    [{text: cancel, style: 'cancel'}, {text: label, style: 'destructive', onPress: () => void write(item.index, action)}]);
  };
  const caption = count === 0 ? unavailable : count === undefined ? title
    : zh ? '参考了 ' + count + ' 条记忆' : count === 1 ? 'Used 1 memory' : 'Used ' + count + ' memories';
  const tint = toneColor('tertiary', theme);
  return <>
    <View style={styles.link}>
      <FeedPressable label={caption} onPress={inspect}>
        <View style={styles.row}>
          <Svg width={15} height={15} viewBox="0 0 20 20">
            <Path d="M5 3h10a1 1 0 0 1 1 1v13l-6-4-6 4V4a1 1 0 0 1 1-1Z" fill="none" stroke={tint} strokeWidth={1.6} strokeLinejoin="round"/>
          </Svg>
          <FeedText text={caption} variant="body-sm-medium" tone="tertiary"/>
          <FeedText text="›" tone="tertiary"/>
        </View>
      </FeedPressable>
    </View>
    <Modal visible={open} animationType="slide" transparent onRequestClose={close}>
      <KeyboardAvoidingView behavior="padding" style={styles.overlay}>
        <Pressable accessibilityLabel={cancel} onPress={close} style={StyleSheet.absoluteFill}/>
        <View style={[styles.sheet, {paddingBottom: bottom + spacing[16], backgroundColor: theme === 'dark' ? main.foreground : main.surface}]}>
          <View style={styles.heading}>
            <FeedText text={title} variant="body-xl-medium" flex={1}/>
            <FeedButton label={zh ? '关闭' : 'Close'} size="md" onPress={close}/>
          </View>
          <ScrollView keyboardShouldPersistTaps="handled" contentContainerStyle={styles.list}>
            {!entries && !note && <FeedText text={zh ? '正在读取原文…' : 'Reading memory…'} tone="secondary"/>}
            {!!note && (entries ? <FeedText text={note} tone="secondary"/> :
              <FeedPressable label={note} onPress={inspect}><FeedText text={note} tone="link"/></FeedPressable>)}
            {entries && !entries.length && !note && <FeedText text={unavailable} tone="secondary"/>}
            {entries?.map(item => {
              const saved = item.kind === 'explicit';
              const origin = !saved ? zh ? '聊天记忆' : 'Chat memory' : item.source === 'manual'
                ? zh ? '手动保存' : 'Saved manually' : zh ? '在聊天中指定保存' : 'Saved in chat';
              return <View key={item.index} style={[styles.quote, {backgroundColor: colors.inset}]}>
                <FeedText text={origin + ' · ' + item.seenAt} tone="tertiary" variant="body-sm"/>
                {editing === item.index ? <>
                  <TextInput accessibilityLabel={zh ? '更正记忆' : 'Edit memory'} value={draft} onChangeText={setDraft}
                    maxLength={500} editable={!busy} multiline autoFocus style={[styles.input, {color: colors.ink, borderColor: colors.outline}]}/>
                  <View style={styles.actions}>
                    <FeedButton label={cancel} size="md" disabled={busy} onPress={() => {setEditing(undefined); setDraft(''); setNote('');}}/>
                    <FeedButton label={zh ? '保存更正' : 'Save changes'} variant="primary" size="md"
                      busy={busy} disabled={!draft.trim() || draft.trim() === item.body} onPress={() => void write(item.index, 'edit')}/>
                  </View>
                </> : <>
                  <FeedText text={item.body} variant="body-lg" selectable/>
                  {editing === undefined && <View style={styles.actions}>
                    <FeedButton label={zh ? '更正' : 'Edit'} size="md" disabled={busy}
                      onPress={() => {setEditing(item.index); setDraft(item.body); setNote('');}}/>
                    {saved && <FeedButton label={zh ? '停止使用' : 'Stop using'} size="md" disabled={busy} onPress={() => confirm(item, 'stop')}/>}
                    <FeedButton label={zh ? '忘记' : 'Forget'} size="md" disabled={busy} onPress={() => confirm(item, 'forget')}/>
                  </View>}
                </>}
              </View>;
            })}
          </ScrollView>
        </View>
      </KeyboardAvoidingView>
    </Modal>
  </>;
}

const styles = StyleSheet.create({
  link: {alignSelf: 'flex-start'},
  row: {flexDirection: 'row', alignItems: 'center', minHeight: 36, gap: spacing[6], paddingHorizontal: spacing[4]},
  overlay: {flex: 1, justifyContent: 'flex-end', backgroundColor: content[600]},
  sheet: {borderTopLeftRadius: radii['3xl'], borderTopRightRadius: radii['3xl'], maxHeight: '86%', padding: spacing[16], gap: spacing[16]},
  heading: {flexDirection: 'row', alignItems: 'center', gap: spacing[8]},
  list: {gap: spacing[12]},
  quote: {padding: spacing[16], gap: spacing[12], borderRadius: radii.xl},
  input: {fontSize: 16, minHeight: 74, borderWidth: 1, borderRadius: radii.lg, padding: spacing[12], textAlignVertical: 'top'},
  actions: {flexDirection: 'row', flexWrap: 'wrap', gap: spacing[8]},
});
