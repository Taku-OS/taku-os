import React, {useMemo} from 'react';
import {PanResponder, Pressable, StyleSheet, View} from 'react-native';
import {VoiceEffect} from '../native/VoiceEffect';
import {chatText} from './chatText';
import {liveVideoLabel, liveVideoSupported, nextVideoSource} from './liveVideo';
import {LiveHangupIcon, LiveMicIcon, LiveMicOffIcon, LiveVideoIcon} from './LiveCallIcons';
import {TakuBotAvatar} from './TakuBotAvatar';
import type {LiveTalkState} from './useLiveTalk';

const HANGUP_RED = '#F14E42';

interface LiveFloatingCardProps {
  voice: LiveTalkState;
  language: 'en' | 'zh';
  top: number;
  onExpand: () => void;
  onToggleVideo: (next: 'none' | 'screen') => void;
  onToggleMic: () => void;
  onHangup: () => void;
}

/**
 * In-chat floating glass call card shown when Live Talk is minimized or while viewing another thread (Spec B 2.3).
 *
 * - Dark glass pill: left TakuBotAvatar, middle voice-waveform, right [ScreenShare, Mic, Hangup].
 * - Bottom horizontal grabber bar: tap card or drag down to expand back to fullscreen Live.
 * - Zero text status: button state is communicated strictly via button inversion.
 */
export function LiveFloatingCard({
  voice,
  language,
  top,
  onExpand,
  onToggleVideo,
  onToggleMic,
  onHangup,
}: LiveFloatingCardProps) {
  const ct = chatText(language);

  const panResponder = useMemo(
    () =>
      PanResponder.create({
        onMoveShouldSetPanResponder: (_evt, gesture) => gesture.dy > 12 && Math.abs(gesture.dy) > Math.abs(gesture.dx),
        onPanResponderRelease: (_evt, gesture) => {
          if (gesture.dy > 24) onExpand();
        },
      }),
    [onExpand],
  );

  const videoSource = voice.video?.source ?? 'none';
  const videoSupported = liveVideoSupported(voice.provider, voice.lifecycle, voice.muted, videoSource, voice.capabilities);
  const videoActive = videoSource === 'screen' && (!!voice.video?.active || voice.video?.phase === 'switching');
  const muted = voice.muted;
  const speaking = voice.playback.state === 'speaking';
  const liveLevel = !muted || speaking ? (voice.levels.at(-1) ?? 0) : 0;

  return (
    <View testID="live-floating-card" style={[styles.wrap, {top}]} pointerEvents="box-none" {...panResponder.panHandlers}>
      <Pressable
        accessibilityRole="button"
        accessibilityLabel={ct('liveExpand')}
        onPress={onExpand}
        style={styles.card}>
        <View style={styles.row}>
          <View style={styles.left}>
            <TakuBotAvatar state={speaking || voice.speech ? 'working' : 'idle'} size={36} badge={false} />
            <VoiceEffect
              kind="wave"
              target="live"
              level={liveLevel}
              flat={muted && !speaking}
              style={styles.wave}
            />
          </View>

          <View style={styles.actions}>
            <Pressable
              testID="live-floating-video"
              accessibilityRole="button"
              accessibilityLabel={ct(liveVideoLabel(videoSource, videoSupported))}
              accessibilityState={{disabled: !videoSupported, selected: videoActive}}
              disabled={!videoSupported}
              onPress={event => {
                event.stopPropagation();
                onToggleVideo(nextVideoSource(videoSource));
              }}
              style={({pressed}) => [
                styles.circleBtn,
                videoActive && styles.circleBtnInverted,
                !videoSupported && styles.disabledBtn,
                pressed && videoSupported && styles.pressed,
              ]}>
              <LiveVideoIcon color={videoActive ? '#111214' : '#FFFFFF'} size={17} />
            </Pressable>

            <Pressable
              testID="live-floating-mic"
              accessibilityRole="button"
              accessibilityLabel={ct(muted ? 'liveMicResume' : 'liveMicPause')}
              accessibilityState={{selected: muted}}
              onPress={event => {
                event.stopPropagation();
                onToggleMic();
              }}
              style={({pressed}) => [
                styles.circleBtn,
                muted && styles.circleBtnInverted,
                pressed && styles.pressed,
              ]}>
              {muted ? <LiveMicOffIcon color="#111214" size={17} /> : <LiveMicIcon color="#FFFFFF" size={17} />}
            </Pressable>

            <Pressable
              testID="live-floating-close"
              accessibilityRole="button"
              accessibilityLabel={ct('liveStop')}
              onPress={event => {
                event.stopPropagation();
                onHangup();
              }}
              style={({pressed}) => [styles.hangupBtn, pressed && styles.pressed]}>
              <LiveHangupIcon color="#FFFFFF" size={18} />
            </Pressable>
          </View>
        </View>

        <View style={styles.grabberRow}>
          <View style={styles.grabber} />
        </View>
      </Pressable>
    </View>
  );
}

const styles = StyleSheet.create({
  wrap: {
    position: 'absolute',
    left: 14,
    right: 14,
    zIndex: 30,
  },
  card: {
    borderRadius: 24,
    backgroundColor: 'rgba(20, 21, 25, 0.97)',
    borderWidth: 1,
    borderColor: 'rgba(255, 255, 255, 0.14)',
    paddingTop: 10,
    paddingHorizontal: 12,
    paddingBottom: 6,
    shadowColor: '#000000',
    shadowOpacity: 0.32,
    shadowRadius: 16,
    shadowOffset: {width: 0, height: 6},
    elevation: 10,
  },
  row: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    gap: 10,
  },
  left: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 10,
    flex: 1,
  },
  wave: {
    width: 64,
    height: 26,
  },
  actions: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
  },
  circleBtn: {
    width: 38,
    height: 38,
    borderRadius: 19,
    alignItems: 'center',
    justifyContent: 'center',
    backgroundColor: 'rgba(255, 255, 255, 0.10)',
    borderWidth: 1,
    borderColor: 'rgba(255, 255, 255, 0.18)',
  },
  circleBtnInverted: {
    backgroundColor: '#FFFFFF',
    borderColor: '#FFFFFF',
  },
  disabledBtn: {
    opacity: 0.34,
  },
  hangupBtn: {
    width: 38,
    height: 38,
    borderRadius: 19,
    alignItems: 'center',
    justifyContent: 'center',
    backgroundColor: HANGUP_RED,
  },
  pressed: {
    opacity: 0.78,
  },
  grabberRow: {
    alignItems: 'center',
    paddingTop: 6,
    paddingBottom: 2,
  },
  grabber: {
    width: 36,
    height: 4,
    borderRadius: 2,
    backgroundColor: 'rgba(255, 255, 255, 0.28)',
  },
});
