import React from 'react';
import {Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import {chatText} from './chatText';
import {chatType} from './chatTheme';
import {SELECTED_INK} from './LiveCallButton';
import {liveCallPrompt} from './liveVideo';
import {containsChinese} from '../theme';
import type {LiveTalkState} from './useLiveTalk';

export interface LivePromptActions {
  /** The user's answer to `pendingConfirmation`. */
  onConfirm?: (confirmationId: string, approved: boolean) => void;
  onRetryVideo?: () => void;
}

/** What an open call asks of the user: approve a task it heard, or retry the screen share that failed. */
export function LiveCallPrompt({voice, language, onConfirm, onRetryVideo}: LivePromptActions & {voice: LiveTalkState; language: 'en' | 'zh'}) {
  const ct = chatText(language), chinese = language === 'zh';
  const prompt = liveCallPrompt(voice);
  if (!prompt || (prompt.kind === 'confirm' ? !onConfirm : !onRetryVideo)) return null;
  const text = prompt.kind === 'confirm' ? prompt.confirmation.text : ct(prompt.message);
  const button = (testID: string, label: string, primary: boolean, onPress: () => void) => (
    <Pressable testID={testID} accessibilityRole="button" onPress={onPress} hitSlop={4}
      style={({pressed}) => [styles.button, primary && styles.primary, pressed && styles.pressed]}>
      <Text style={[chatType.bodyMdMedium(chinese), primary ? styles.primaryInk : styles.ink]}>{label}</Text>
    </Pressable>
  );
  return (
    <View testID="live-call-prompt" accessibilityLiveRegion="polite" style={styles.card}>
      {/* All of what is approved can be read, however long it is. */}
      <ScrollView style={styles.text} nestedScrollEnabled>
        <Text style={[chatType.bodyMd(containsChinese(text)), styles.ink]}>{text}</Text>
      </ScrollView>
      <View style={styles.actions}>
        {prompt.kind === 'confirm' ? <>
          {button('live-confirm-decline', ct('liveDecline'), false, () => onConfirm?.(prompt.confirmation.id, false))}
          {button('live-confirm-approve', ct('confirm'), true, () => onConfirm?.(prompt.confirmation.id, true))}
        </> : button('live-video-retry', ct('retry'), true, () => onRetryVideo?.())}
      </View>
    </View>
  );
}

const styles = StyleSheet.create({
  card: {alignSelf: 'stretch', borderRadius: 20, padding: 14, gap: 12, backgroundColor: 'rgba(36,36,38,0.92)'},
  text: {maxHeight: 128, flexGrow: 0},
  actions: {flexDirection: 'row', justifyContent: 'flex-end', gap: 8},
  button: {minHeight: 40, paddingHorizontal: 18, borderRadius: 20, alignItems: 'center', justifyContent: 'center', backgroundColor: 'rgba(255,255,255,0.08)'},
  primary: {backgroundColor: '#FFFFFF'},
  ink: {color: '#FFFFFF'},
  primaryInk: {color: SELECTED_INK},
  pressed: {opacity: 0.72},
});
