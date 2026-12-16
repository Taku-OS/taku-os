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
import Svg, {Defs, LinearGradient, Rect, Stop} from 'react-native-svg';
import {VoiceEffect} from '../native/VoiceEffect';
import {chatText} from './chatText';
import {liveLightStyle} from './liveGlow';
import {formatCallDuration, liveVideoLabel, liveVideoSupported, nextVideoSource} from './liveVideo';
import {LiveHangupIcon, LiveMicOffIcon} from './LiveCallIcons';
import {LiveCallButton, SELECTED_INK} from './LiveCallButton';
import {GlassRim} from './ChatSurfaces';
import {ChromeIcon} from './ChromeIcon';
import {chatMetrics, chatType} from './chatTheme';
import {containsChinese} from '../theme';
import type {LiveTalkState, LiveTranscriptEntry} from './useLiveTalk';

const AUTO_SCROLL_THRESHOLD = 48;

interface LiveCallScreenProps {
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
}

/**
 * Fullscreen Live Talk screen (Spec B 2.2 & 2.6, Figma 297:447).
 *
 * - Dedicated opaque dark surface (no chat bubbles showing behind it).
 * - Top bar: left sidebar button, centered "Live Talk" + gray "Connecting…" or m:ss/h:mm:ss timer, right minimize.
 * - Body: pure voice transcript only (Agent left white, User right gray, chat body type, top fade, auto-scroll).
 * - Bottom: Figma 297:447 round glass buttons [ScreenShare, Mic, Red Hangup] + bottom voice-light-field only.
 */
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

  const lastEntry = transcript[transcript.length - 1];
  const scrollSignal = `${transcript.length}:${lastEntry?.id ?? ''}:${lastEntry?.text.length ?? 0}`;

  useEffect(() => {
    if (!followBottom.current || transcript.length === 0) return;
    const id = requestAnimationFrame(() => {
      listRef.current?.scrollToEnd({animated: true});
    });
    return () => cancelAnimationFrame(id);
  }, [scrollSignal, transcript.length]);

  const handleScroll = (event: NativeSyntheticEvent<NativeScrollEvent>) => {
    const {contentOffset, contentSize, layoutMeasurement} = event.nativeEvent;
    const distance = contentSize.height - (contentOffset.y + layoutMeasurement.height);
    followBottom.current = distance <= AUTO_SCROLL_THRESHOLD;
  };

  const liveLevel = !voice.muted || voice.playback.state === 'speaking' ? (voice.levels.at(-1) ?? 0) : 0;
  const videoSource = voice.video?.source ?? 'none';
  const videoSupported = liveVideoSupported(voice.provider, voice.lifecycle, voice.muted, videoSource, voice.capabilities);
  const videoActive = videoSource === 'screen' && (!!voice.video?.active || voice.video?.phase === 'switching');
  const muted = voice.muted;

  const chinese = language === 'zh';
  return (
    <View testID="live-call-screen" style={styles.root}>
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

      {/* Center pure transcript stream with progressive top fade */}
      <View style={styles.body}>
        <FlatList
          ref={listRef}
          testID="live-call-transcript"
          data={transcript}
          keyExtractor={item => `${item.role}:${item.id}`}
          onScroll={handleScroll}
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
        {/* Progressive top edge fade */}
        <View pointerEvents="none" style={styles.topFade}>
          <Svg width="100%" height="100%">
            <Defs>
              <LinearGradient id="live-top-fade" x1="0" y1="0" x2="0" y2="1">
                <Stop offset="0" stopColor={BACKGROUND} stopOpacity={0.96} />
                <Stop offset="0.55" stopColor={BACKGROUND} stopOpacity={0.55} />
                <Stop offset="1" stopColor={BACKGROUND} stopOpacity={0} />
              </LinearGradient>
            </Defs>
            <Rect width="100%" height="100%" fill="url(#live-top-fade)" />
          </Svg>
        </View>
      </View>

      {/* Figma 297:443: 50 dp round glass buttons 16 dp apart, [Share screen, Mic] left and the red hang-up right. */}
      <View style={[styles.controls, {paddingBottom: insetBottom + CONTROLS_BOTTOM}]}>
        <View style={styles.leftGroup}>
          <LiveCallButton
            testID="live-talk-video"
            label={ct(liveVideoLabel(videoSource, videoSupported))}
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
const BACKGROUND = '#0E0F12';
const INK = '#FFFFFF';
/** Figma 297:443: 50 dp buttons, 20 dp glyphs, the row 20 dp above the gesture area. */
const BUTTON = 50;
const ICON = 20;
const CONTROLS_BOTTOM = 20;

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
    justifyContent: 'flex-end',
    paddingHorizontal: chatMetrics.side,
    paddingTop: 48,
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
    color: 'rgba(255,255,255,0.92)',
    maxWidth: '88%',
  },
  userLine: {
    color: 'rgba(255,255,255,0.56)',
    textAlign: 'right',
    maxWidth: '88%',
  },
  topFade: {
    position: 'absolute',
    top: 0,
    left: 0,
    right: 0,
    height: 64,
  },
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
