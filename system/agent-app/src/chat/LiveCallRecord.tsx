import React from 'react';
import {Modal, Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import type {LiveCallRecord} from '../model/session';
import {getChatAppearance} from './chatTheme';
import {chatText} from './chatText';
import {formatCallDuration} from './liveVideo';
import {LiveCloseIcon, LiveWaveformIcon} from './LiveCallIcons';

function abnormalEndLabel(endReason: string, ct: ReturnType<typeof chatText>): string | null {
  if (endReason === 'idle_timeout') return ct('liveAutoEnded');
  if (endReason === 'call_interrupted') return ct('liveCallInterrupted');
  return null;
}

/**
 * Centered compact voice-call record row inside chat timeline (Spec B 2.8).
 * Shows waveform icon + title · mm:ss (+ · abnormal reason if idle_timeout / call_interrupted).
 */
export function LiveCallRecordRow({
  record,
  language,
  onPress,
}: {
  record: LiveCallRecord;
  language: 'en' | 'zh';
  onPress: (record: LiveCallRecord) => void;
}) {
  const ct = chatText(language);
  const dark = getChatAppearance() === 'dark';
  const title = record.title.trim() || ct('liveVoiceCallDefault');
  const duration = formatCallDuration(record.durationSec, true);
  const suffix = abnormalEndLabel(record.endReason, ct);
  const summary = suffix ? `${title} · ${duration} · ${suffix}` : `${title} · ${duration}`;

  return (
    <View style={styles.rowWrap}>
      <Pressable
        testID={`live-call-record-${record.callId}`}
        accessibilityRole="button"
        accessibilityLabel={summary}
        onPress={() => onPress(record)}
        style={({pressed}) => [
          styles.rowPill,
          dark ? styles.rowPillDark : styles.rowPillLight,
          pressed && styles.pressed,
        ]}>
        <LiveWaveformIcon color={dark ? '#9B9DA5' : '#6D6F78'} size={15} />
        <Text
          numberOfLines={1}
          style={[styles.rowText, dark ? styles.rowTextDark : styles.rowTextLight]}>
          {summary}
        </Text>
      </Pressable>
    </View>
  );
}

/**
 * Bottom sheet displaying full Live Talk call details & transcript bubbles (Spec B 2.8).
 * - Top-left close button, centered "语音聊天 · mm:ss" / "Voice chat · mm:ss".
 * - Title row, then scrollable Agent left-dark / User right-light transcript bubbles.
 */
export function LiveCallDetailSheet({
  record,
  language,
  insetBottom,
  onClose,
}: {
  record: LiveCallRecord | null;
  language: 'en' | 'zh';
  insetBottom: number;
  onClose: () => void;
}) {
  if (!record) return null;
  const ct = chatText(language);
  const dark = getChatAppearance() === 'dark';
  const title = record.title.trim() || ct('liveVoiceCallDefault');
  const duration = formatCallDuration(record.durationSec, true);
  const reason = abnormalEndLabel(record.endReason, ct);

  return (
    <Modal visible transparent animationType="slide" onRequestClose={onClose} statusBarTranslucent>
      <View style={styles.backdrop}>
        <Pressable style={StyleSheet.absoluteFill} onPress={onClose} accessibilityLabel={ct('closeSheet')} />
        <View
          testID="live-call-detail-sheet"
          style={[
            styles.sheet,
            dark ? styles.sheetDark : styles.sheetLight,
            {paddingBottom: Math.max(insetBottom, 16) + 12},
          ]}>
          {/* Header */}
          <View style={styles.sheetHeader}>
            <Pressable
              testID="live-call-detail-close"
              accessibilityRole="button"
              accessibilityLabel={ct('closeSheet')}
              onPress={onClose}
              hitSlop={8}
              style={({pressed}) => [
                styles.closeBtn,
                dark ? styles.closeBtnDark : styles.closeBtnLight,
                pressed && styles.pressed,
              ]}>
              <LiveCloseIcon color={dark ? '#FFFFFF' : '#18191C'} size={15} />
            </Pressable>
            <Text style={[styles.headerLabel, dark ? styles.headerLabelDark : styles.headerLabelLight]}>
              {`${ct('liveVoiceChatHeader')} · ${duration}`}
            </Text>
            <View style={styles.headerSpacer} />
          </View>

          {/* Title row */}
          <View style={styles.titleBlock}>
            <Text style={[styles.detailTitle, dark ? styles.detailTitleDark : styles.detailTitleLight]}>
              {title}
            </Text>
            {!!reason && (
              <Text style={[styles.reasonBadge, dark ? styles.reasonDark : styles.reasonLight]}>
                {reason}
              </Text>
            )}
          </View>

          {/* Transcript bubbles */}
          <ScrollView
            testID="live-call-detail-transcript"
            style={styles.scroll}
            contentContainerStyle={styles.transcriptList}
            showsVerticalScrollIndicator={false}>
            {record.transcript.length === 0 ? (
              <Text style={[styles.emptyText, dark ? styles.rowTextDark : styles.rowTextLight]}>
                {ct('liveEmptyTranscript')}
              </Text>
            ) : (
              record.transcript.map((entry, idx) => {
                const isUser = entry.role === 'user';
                return (
                  <View
                    key={`${idx}-${entry.at}`}
                    style={[styles.bubbleRow, isUser ? styles.bubbleRowUser : styles.bubbleRowAgent]}>
                    <View
                      style={[
                        styles.bubble,
                        isUser
                          ? (dark ? styles.userBubbleDark : styles.userBubbleLight)
                          : (dark ? styles.agentBubbleDark : styles.agentBubbleLight),
                      ]}>
                      <Text style={[styles.bubbleText, dark ? styles.bubbleTextDark : styles.bubbleTextLight]}>
                        {entry.text}
                      </Text>
                    </View>
                  </View>
                );
              })
            )}
          </ScrollView>
        </View>
      </View>
    </Modal>
  );
}

const styles = StyleSheet.create({
  rowWrap: {
    width: '100%',
    alignItems: 'center',
    paddingVertical: 8,
  },
  rowPill: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 7,
    maxWidth: '90%',
    paddingHorizontal: 14,
    paddingVertical: 8,
    borderRadius: 999,
    borderWidth: 1,
  },
  rowPillDark: {
    backgroundColor: 'rgba(255, 255, 255, 0.06)',
    borderColor: 'rgba(255, 255, 255, 0.10)',
  },
  rowPillLight: {
    backgroundColor: 'rgba(0, 0, 0, 0.045)',
    borderColor: 'rgba(0, 0, 0, 0.08)',
  },
  rowText: {
    fontSize: 13,
    lineHeight: 18,
    fontWeight: '500',
    flexShrink: 1,
  },
  rowTextDark: {
    color: '#B2B4BC',
  },
  rowTextLight: {
    color: '#5C5E66',
  },
  pressed: {
    opacity: 0.72,
  },
  backdrop: {
    flex: 1,
    backgroundColor: 'rgba(0, 0, 0, 0.56)',
    justifyContent: 'flex-end',
  },
  sheet: {
    maxHeight: '84%',
    minHeight: '42%',
    borderTopLeftRadius: 24,
    borderTopRightRadius: 24,
    paddingTop: 14,
    paddingHorizontal: 18,
  },
  sheetDark: {
    backgroundColor: '#16171B',
  },
  sheetLight: {
    backgroundColor: '#FFFFFF',
  },
  sheetHeader: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    marginBottom: 14,
  },
  closeBtn: {
    width: 32,
    height: 32,
    borderRadius: 16,
    alignItems: 'center',
    justifyContent: 'center',
  },
  closeBtnDark: {
    backgroundColor: 'rgba(255, 255, 255, 0.10)',
  },
  closeBtnLight: {
    backgroundColor: 'rgba(0, 0, 0, 0.06)',
  },
  headerLabel: {
    fontSize: 14,
    lineHeight: 19,
    fontWeight: '600',
    fontVariant: ['tabular-nums'],
  },
  headerLabelDark: {
    color: '#A0A2AA',
  },
  headerLabelLight: {
    color: '#6B6D75',
  },
  headerSpacer: {
    width: 32,
  },
  titleBlock: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
    marginBottom: 14,
    paddingHorizontal: 2,
  },
  detailTitle: {
    fontSize: 18,
    lineHeight: 24,
    fontWeight: '600',
    flexShrink: 1,
  },
  detailTitleDark: {
    color: '#FFFFFF',
  },
  detailTitleLight: {
    color: '#151619',
  },
  reasonBadge: {
    fontSize: 12,
    lineHeight: 16,
    paddingHorizontal: 8,
    paddingVertical: 3,
    borderRadius: 999,
    overflow: 'hidden',
  },
  reasonDark: {
    color: '#F5B5B0',
    backgroundColor: 'rgba(241, 78, 66, 0.18)',
  },
  reasonLight: {
    color: '#B83228',
    backgroundColor: 'rgba(241, 78, 66, 0.12)',
  },
  scroll: {
    flexGrow: 0,
  },
  transcriptList: {
    gap: 10,
    paddingBottom: 16,
  },
  emptyText: {
    textAlign: 'center',
    paddingVertical: 32,
    fontSize: 14,
  },
  bubbleRow: {
    width: '100%',
  },
  bubbleRowAgent: {
    alignItems: 'flex-start',
  },
  bubbleRowUser: {
    alignItems: 'flex-end',
  },
  bubble: {
    maxWidth: '84%',
    paddingHorizontal: 14,
    paddingVertical: 10,
    borderRadius: 18,
  },
  agentBubbleDark: {
    backgroundColor: '#25262C',
    borderBottomLeftRadius: 6,
  },
  userBubbleDark: {
    backgroundColor: '#3A3C44',
    borderBottomRightRadius: 6,
  },
  agentBubbleLight: {
    backgroundColor: '#F2F3F6',
    borderBottomLeftRadius: 6,
  },
  userBubbleLight: {
    backgroundColor: '#E2E4EB',
    borderBottomRightRadius: 6,
  },
  bubbleText: {
    fontSize: 15,
    lineHeight: 22,
  },
  bubbleTextDark: {
    color: '#F3F4F7',
  },
  bubbleTextLight: {
    color: '#18191C',
  },
});
