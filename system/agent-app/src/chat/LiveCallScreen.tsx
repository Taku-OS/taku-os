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
import {
  LiveHangupIcon,
  LiveMenuIcon,
  LiveMicIcon,
  LiveMicOffIcon,
  LiveMinimizeIcon,
  LiveVideoIcon,
} from './LiveCallIcons';
import type {LiveTalkState, LiveTranscriptEntry} from './useLiveTalk';

const HANGUP_RED = '#F14E42';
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
 * - Body: pure voice transcript only (Agent left white, User right light gray, large type, top fade, auto-scroll).
 * - Bottom: Figma 297:447 glass pill buttons [ScreenShare, Mic, Red Hangup] + bottom voice-light-field only.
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

  return (
    <View testID="live-call-screen" style={styles.root}>
      {/* Spec B 2.6: fullscreen Live ONLY mounts the bottom voice-light-field; never screen-edge-glow. */}
      <View pointerEvents="none" style={StyleSheet.absoluteFill}>
        <VoiceEffect kind="light" target="live" level={liveLevel} style={liveLightStyle(screenWidth)} />
      </View>

      {/* Top header */}
      <View style={[styles.header, {paddingTop: insetTop + 8}]}>
        <Pressable
          testID="live-call-menu"
          accessibilityRole="button"
          accessibilityLabel={ct('openMenu')}
          onPress={onOpenSidebar}
          hitSlop={6}
          style={({pressed}) => [styles.headerBtn, pressed && styles.pressed]}>
          <LiveMenuIcon color="#FFFFFF" size={18} />
        </Pressable>

        <View style={styles.headerCenter} pointerEvents="none">
          <Text testID="live-call-title" style={styles.title} numberOfLines={1}>
            {ct('liveTalk')}
          </Text>
          <Text testID="live-call-timer" style={styles.subtitle} numberOfLines={1}>
            {subtitle}
          </Text>
        </View>

        <Pressable
          testID="live-call-minimize"
          accessibilityRole="button"
          accessibilityLabel={ct('liveMinimize')}
          onPress={onMinimize}
          hitSlop={6}
          style={({pressed}) => [styles.headerBtn, pressed && styles.pressed]}>
          <LiveMinimizeIcon color="#FFFFFF" size={19} />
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
              <Text style={item.role === 'user' ? styles.userLine : styles.agentLine}>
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
                <Stop offset="0" stopColor="#0E0F12" stopOpacity={0.96} />
                <Stop offset="0.55" stopColor="#0E0F12" stopOpacity={0.55} />
                <Stop offset="1" stopColor="#0E0F12" stopOpacity={0} />
              </LinearGradient>
            </Defs>
            <Rect width="100%" height="100%" fill="url(#live-top-fade)" />
          </Svg>
        </View>
      </View>

      {/* Bottom control bar: Figma 297:447 glass buttons [ScreenShare, Mic] on left, red Hangup on right */}
      <View style={[styles.controls, {paddingBottom: Math.max(insetBottom, 16) + 14}]}>
        <View style={styles.leftGroup}>
          <Pressable
            testID="live-talk-video"
            accessibilityRole="button"
            accessibilityLabel={ct(liveVideoLabel(videoSource, videoSupported))}
            accessibilityState={{disabled: !videoSupported, selected: videoActive}}
            disabled={!videoSupported}
            onPress={() => onToggleVideo(nextVideoSource(videoSource))}
            style={({pressed}) => [
              styles.glassPill,
              videoActive && styles.glassPillInverted,
              !videoSupported && styles.disabledBtn,
              pressed && videoSupported && styles.pressed,
            ]}>
            <LiveVideoIcon color={videoActive ? '#111214' : '#FFFFFF'} size={20} />
          </Pressable>

          <Pressable
            testID="live-talk-mic"
            accessibilityRole="button"
            accessibilityLabel={ct(muted ? 'liveMicResume' : 'liveMicPause')}
            accessibilityState={{selected: muted}}
            onPress={onToggleMic}
            style={({pressed}) => [
              styles.glassPill,
              muted && styles.glassPillInverted,
              pressed && styles.pressed,
            ]}>
            {muted ? <LiveMicOffIcon color="#111214" size={20} /> : <LiveMicIcon color="#FFFFFF" size={20} />}
          </Pressable>
        </View>

        <Pressable
          testID="live-talk-close"
          accessibilityRole="button"
          accessibilityLabel={ct('liveStop')}
          onPress={onHangup}
          style={({pressed}) => [styles.hangupPill, pressed && styles.pressed]}>
          <LiveHangupIcon color="#FFFFFF" size={22} />
        </Pressable>
      </View>
    </View>
  );
}

const styles = StyleSheet.create({
  root: {
    ...StyleSheet.absoluteFill,
    backgroundColor: '#0E0F12',
    zIndex: 40,
  },
  header: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    paddingHorizontal: 16,
    paddingBottom: 10,
  },
  headerBtn: {
    width: 40,
    height: 40,
    borderRadius: 20,
    alignItems: 'center',
    justifyContent: 'center',
    backgroundColor: 'rgba(255, 255, 255, 0.08)',
    borderWidth: 1,
    borderColor: 'rgba(255, 255, 255, 0.14)',
  },
  headerCenter: {
    alignItems: 'center',
    justifyContent: 'center',
    flex: 1,
    paddingHorizontal: 12,
  },
  title: {
    color: '#FFFFFF',
    fontSize: 17,
    lineHeight: 22,
    fontWeight: '600',
    letterSpacing: -0.2,
  },
  subtitle: {
    color: '#8E8E93',
    fontSize: 13,
    lineHeight: 17,
    fontWeight: '500',
    marginTop: 2,
    fontVariant: ['tabular-nums'],
  },
  body: {
    flex: 1,
    position: 'relative',
  },
  transcriptContent: {
    flexGrow: 1,
    justifyContent: 'flex-end',
    paddingHorizontal: 22,
    paddingTop: 56,
    paddingBottom: 24,
    gap: 18,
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
    color: '#FFFFFF',
    fontSize: 20,
    lineHeight: 30,
    fontWeight: '400',
    maxWidth: '90%',
  },
  userLine: {
    color: 'rgba(255, 255, 255, 0.52)',
    fontSize: 20,
    lineHeight: 30,
    fontWeight: '400',
    textAlign: 'right',
    maxWidth: '90%',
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
    paddingHorizontal: 24,
    paddingTop: 12,
  },
  leftGroup: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 12,
  },
  glassPill: {
    minWidth: 58,
    height: 48,
    paddingHorizontal: 18,
    borderRadius: 999,
    alignItems: 'center',
    justifyContent: 'center',
    backgroundColor: 'rgba(255, 255, 255, 0.08)',
    borderWidth: 1,
    borderColor: 'rgba(255, 255, 255, 0.20)',
  },
  glassPillInverted: {
    backgroundColor: '#FFFFFF',
    borderColor: '#FFFFFF',
  },
  disabledBtn: {
    opacity: 0.34,
  },
  hangupPill: {
    minWidth: 64,
    height: 48,
    paddingHorizontal: 20,
    borderRadius: 999,
    alignItems: 'center',
    justifyContent: 'center',
    backgroundColor: HANGUP_RED,
  },
  pressed: {
    opacity: 0.78,
  },
});
