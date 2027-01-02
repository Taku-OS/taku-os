import React, {useEffect, useMemo, useRef, useState} from 'react';
import {
  FlatList,
  Pressable,
  StyleSheet,
  Text,
  View,
  type NativeScrollEvent,
  type NativeSyntheticEvent,
} from 'react-native';
import {EdgeBlur} from '../native/EdgeBlur';
import {VoiceEffect} from '../native/VoiceEffect';
import {chatText} from './chatText';
import {livePresented} from './useLiveTalk';
import {liveLightStyle} from './liveGlow';
import {followsBottom, formatCallDuration, liveTranscriptView, liveVideoLabel, liveVideoSupported, nextVideoSource} from './liveVideo';
import {LiveHangupIcon, LiveMicOffIcon} from './LiveCallIcons';
import {LiveCallButton, SELECTED_INK} from './LiveCallButton';
import {LiveCallPrompt, type LivePromptActions} from './LiveCallPrompt';
import {GlassRim} from './ChatSurfaces';
import {ChromeIcon} from './ChromeIcon';
import {chatBlur, chatMetrics, chatType} from './chatTheme';
import {containsChinese} from '../theme';
import type {LiveTalkState, LiveTranscriptEntry} from './useLiveTalk';


interface LiveCallScreenProps extends LivePromptActions {
  voice: LiveTalkState;
  language: 'en' | 'zh';
  insetTop: number;
  insetBottom: number;
  screenWidth: number;
  onOpenSidebar: () => void;
  onMinimize: () => void;
  onToggleVideo: (next: 'none' | 'screen') => void;
  onToggleMic: () => void;
  onHangup: () => void;
  /** What waits for the user's answer, just above the call's controls. */
  prompt?: React.ReactNode;
}

/** Immersive Live Talk (297:433). Keep the in-progress caption out of completed messages. */
export function LiveCallScreen({
  voice,
  language,
  insetTop,
  insetBottom,
  screenWidth,
  onOpenSidebar,
  onMinimize,
  onToggleVideo,
  onToggleMic,
  onHangup,
  onConfirm,
  onRetryVideo,
  prompt,
}: LiveCallScreenProps) {
  const ct = chatText(language);
  const [now, setNow] = useState(() => Date.now());
  const listRef = useRef<FlatList<LiveTranscriptEntry>>(null);
  const followBottom = useRef(true);

  const connectedAt = voice.connectedAt ?? 0;
  const connected = voice.lifecycle === 'active' && connectedAt > 0;

  useEffect(() => {
    if (!connected) return;
    const timer = setInterval(() => setNow(Date.now()), 500);
    return () => clearInterval(timer);
  }, [connected, connectedAt]);

  const subtitle = connected
    ? formatCallDuration(Math.max(0, Math.floor((now - connectedAt) / 1000)))
    : ct('liveConnecting');

  const transcript = useMemo<LiveTranscriptEntry[]>(() => {
    if (voice.transcript && voice.transcript.length > 0) return voice.transcript;
    const fallback: LiveTranscriptEntry[] = [];
    if (voice.output?.text?.trim()) {
      fallback.push({
        id: `out-${voice.output.responseId}`,
        role: 'assistant',
        text: voice.output.text.trim(),
        final: voice.output.final,
        at: connectedAt || 0,
      });
    }
    if (voice.input?.text?.trim()) {
      fallback.push({
        id: `in-${voice.input.itemId}`,
        role: 'user',
        text: voice.input.text.trim(),
        final: voice.input.final,
        at: connectedAt || 0,
      });
    }
    return fallback;
  }, [voice.transcript, voice.output, voice.input, connectedAt]);

  // Follow the rendered list, not the raw transcript: a caption finalized in place joins the
  // list without changing the transcript's length, last ID or text.
  const {partial, history, follow} = useMemo(() => liveTranscriptView(transcript), [transcript]);

  useEffect(() => {
    if (!followBottom.current || history.length === 0) return;
    const id = requestAnimationFrame(() => {
      listRef.current?.scrollToEnd({animated: true});
    });
    return () => cancelAnimationFrame(id);
  }, [follow, history.length]);

  const handleScroll = (event: NativeSyntheticEvent<NativeScrollEvent>) => {
    const {contentOffset, contentSize, layoutMeasurement} = event.nativeEvent;
    followBottom.current = followsBottom(contentSize.height, contentOffset.y, layoutMeasurement.height);
  };
  // A new or re-wrapped message lays out after the effect above; keep the end in view if following.
  const handleContentSize = () => {
    if (followBottom.current && history.length > 0) listRef.current?.scrollToEnd({animated: true});
  };

  const liveLevel = !voice.muted || voice.playback.state === 'speaking' ? (voice.levels.at(-1) ?? 0) : 0;
  const videoSource = voice.video?.source ?? 'none';
  const videoSupported = liveVideoSupported(voice);
  const videoActive = videoSource === 'screen' && (!!voice.video?.active || voice.video?.phase === 'switching');
  const muted = voice.muted;

  const chinese = language === 'zh';
  return (
    <View accessibilityViewIsModal testID="live-call-screen" style={styles.root} onLayout={() => livePresented(voice.sessionId)}>
      {/* Spec B 2.6: fullscreen Live ONLY mounts the bottom voice-light-field; never screen-edge-glow. */}
      <View pointerEvents="none" style={StyleSheet.absoluteFill}>
        <VoiceEffect kind="light" target="live" level={liveLevel} style={liveLightStyle(screenWidth)} />
      </View>

      {/* The chat's own title row (Single Chat Flow 1-0): 40 dp glass circles, centred title, the timer under it. */}
      <View style={[styles.header, {marginTop: insetTop}]}>
        <Pressable
          testID="live-call-menu"
          accessibilityRole="button"
          accessibilityLabel={ct('openMenu')}
          onPress={onOpenSidebar}
          hitSlop={4}
          style={({pressed}) => [styles.headerBtn, pressed && styles.pressed]}>
          <GlassRim radius={20} />
          <ChromeIcon name="burgerTitle" size={18} color={INK} />
        </Pressable>

        <View style={styles.headerCenter} pointerEvents="none">
          <Text testID="live-call-title" style={[chatType.bodyXlMedium(chinese), styles.title]} numberOfLines={1}>
            {ct('liveTalk')}
          </Text>
          <Text testID="live-call-timer" style={[chatType.bodyMd(chinese), styles.subtitle]} numberOfLines={1}>
            {subtitle}
          </Text>
        </View>

        <Pressable
          testID="live-call-minimize"
          accessibilityRole="button"
          accessibilityLabel={ct('liveMinimize')}
          onPress={onMinimize}
          hitSlop={4}
          style={({pressed}) => [styles.headerBtn, pressed && styles.pressed]}>
          <GlassRim radius={20} />
          <ChromeIcon name="collapse" size={18} color={INK} />
        </Pressable>
      </View>

      {/* Center pure transcript stream with native progressive top blur + fade (Spec B 2.2) */}
      <EdgeBlur
        style={styles.body}
        topSharp={TRANSCRIPT_TOP_INSET}
        topFull={0}
        sigma={chatBlur.chromeSigma}
        fade>
        <FlatList
          ref={listRef}
          testID="live-call-transcript"
          data={history}
          keyExtractor={item => `${item.role}:${item.id}`}
          onScroll={handleScroll}
          onContentSizeChange={handleContentSize}
          scrollEventThrottle={32}
          showsVerticalScrollIndicator={false}
          contentContainerStyle={styles.transcriptContent}
          renderItem={({item}) => (
            <View style={[styles.lineRow, item.role === 'user' ? styles.lineRowUser : styles.lineRowAgent]}>
              <Text style={[chatType.bodyLg(containsChinese(item.text)),
                item.role === 'user' ? styles.userLine : styles.agentLine]}>
                {item.text}
              </Text>
            </View>
          )}
        />
      </EdgeBlur>

      <View style={styles.capture}>
        <LiveCallPrompt voice={voice} language={language} onConfirm={onConfirm} onRetryVideo={onRetryVideo} />
        <VoiceEffect kind="wave" target="live" level={liveLevel} flat={muted} style={styles.wave} />
        {partial && <Text numberOfLines={3} style={[chatType.bodyMd(containsChinese(partial.text)), styles.caption]}>
          “{partial.text}”
        </Text>}
      </View>
      {prompt && <View style={styles.prompt}>{prompt}</View>}
      <View style={[styles.controls, {paddingBottom: insetBottom + CONTROLS_BOTTOM}]}>
        <View style={styles.leftGroup}>
          <LiveCallButton
            testID="live-talk-video"
            label={liveVideoLabel(voice, language)}
            size={BUTTON}
            selected={videoActive}
            disabled={!videoSupported}
            onPress={() => onToggleVideo(nextVideoSource(videoSource))}>
            <ChromeIcon name="video" size={ICON} color={videoActive ? SELECTED_INK : INK} />
          </LiveCallButton>
          <LiveCallButton
            testID="live-talk-mic"
            label={ct(muted ? 'liveMicResume' : 'liveMicPause')}
            size={BUTTON}
            selected={muted}
            onPress={onToggleMic}>
            {muted ? <LiveMicOffIcon color={SELECTED_INK} size={ICON} /> : <ChromeIcon name="micLive" size={ICON} color={INK} />}
          </LiveCallButton>
        </View>
        <LiveCallButton testID="live-talk-close" label={ct('liveStop')} size={BUTTON} kind="hangup" onPress={onHangup}>
          <LiveHangupIcon color="#FFFFFF" size={ICON} />
        </LiveCallButton>
      </View>
    </View>
  );
}

/** Live Talk is always dark: Main/Surface over the black canvas. */
const BACKGROUND = 'rgba(7,8,10,0.82)';
const INK = '#FFFFFF';
/** Figma 297:443: 50 dp buttons, 20 dp glyphs, the row 20 dp above the gesture area. */
const BUTTON = 50;
const ICON = 20;
const CONTROLS_BOTTOM = 20;
// The blur starts at the list edge below the header. Only scrolled content should enter it.
const TRANSCRIPT_TOP_INSET = 48;

const styles = StyleSheet.create({
  root: {
    ...StyleSheet.absoluteFill,
    backgroundColor: BACKGROUND,
    zIndex: 40,
  },
  header: {
    height: chatMetrics.header,
    paddingHorizontal: chatMetrics.side,
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
  },
  headerBtn: {
    width: 40,
    height: 40,
    borderRadius: 20,
    alignItems: 'center',
    justifyContent: 'center',
    backgroundColor: 'rgba(32,32,32,0.64)',
  },
  headerCenter: {
    position: 'absolute',
    left: 64,
    right: 64,
    alignItems: 'center',
  },
  title: {
    color: INK,
    textAlign: 'center',
  },
  subtitle: {
    color: 'rgba(255,255,255,0.56)',
    fontVariant: ['tabular-nums'],
  },
  body: {
    flex: 1,
    position: 'relative',
  },
  transcriptContent: {
    flexGrow: 1,
    justifyContent: 'flex-start',
    paddingHorizontal: chatMetrics.side,
    paddingTop: TRANSCRIPT_TOP_INSET,
    paddingBottom: 24,
    gap: 16,
  },
  lineRow: {
    width: '100%',
  },
  lineRowAgent: {
    alignItems: 'flex-start',
  },
  lineRowUser: {
    alignItems: 'flex-end',
  },
  agentLine: {
    backgroundColor: 'rgba(255,255,255,0.08)', paddingHorizontal: 12, paddingVertical: 10, borderRadius: 16,
    color: INK,
    maxWidth: '88%',
  },
  userLine: {
    color: SELECTED_INK, backgroundColor: 'rgba(255,255,255,0.84)',
    paddingHorizontal: 12, paddingVertical: 10, borderRadius: 16,
    maxWidth: '88%',
  },
  capture: {alignItems: 'center', paddingHorizontal: 24, gap: 20, paddingBottom: 16},
  wave: {width: 66, height: 28},
  caption: {textAlign: 'center', color: INK},
  prompt: {paddingHorizontal: chatMetrics.side},
  controls: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    paddingHorizontal: chatMetrics.side,
    paddingTop: 12,
  },
  leftGroup: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 16,
  },
  pressed: {
    opacity: 0.7,
  },
});
