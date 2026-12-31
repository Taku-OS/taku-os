import React, {useMemo} from 'react';
import {PanResponder, Pressable, StyleSheet, View} from 'react-native';
import {GlassRim} from './ChatSurfaces';
import {ChromeIcon} from './ChromeIcon';
import {chatMetrics, useChatAppearance} from './chatTheme';
import {LiveCallButton, SELECTED_INK} from './LiveCallButton';
import {LiveCallPrompt, type LivePromptActions} from './LiveCallPrompt';
import {VoiceEffect} from '../native/VoiceEffect';
import {chatText} from './chatText';
import {liveVideoLabel, liveVideoSupported, nextVideoSource} from './liveVideo';
import {LiveHangupIcon, LiveMicOffIcon} from './LiveCallIcons';
import {TakuBotAvatar} from './TakuBotAvatar';
import type {LiveTalkState} from './useLiveTalk';

interface LiveFloatingCardProps extends LivePromptActions {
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
 * - Translucent frosted glass capsule: left TakuBotAvatar, middle voice-waveform, right [ScreenShare, Mic, Hangup].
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
  onConfirm,
  onRetryVideo,
}: LiveFloatingCardProps) {
  const ct = chatText(language);
  const light = useChatAppearance() === 'light';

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
  const videoSupported = liveVideoSupported(voice);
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
        style={[styles.card, light && styles.onLight]}>
        <GlassRim radius={FLOATING_CARD_HEIGHT / 2} />
        <View style={styles.avatar}>
          <TakuBotAvatar state={speaking || voice.speech ? 'working' : 'idle'} size={AVATAR} badge={false} />
        </View>
        <VoiceEffect kind="wave" target="live" level={liveLevel} flat={muted && !speaking} style={styles.wave} />
        <View style={styles.actions}>
          <LiveCallButton
            testID="live-floating-video"
            label={liveVideoLabel(voice, language)}
            size={BUTTON}
            selected={videoActive}
            disabled={!videoSupported}
            onPress={event => { event.stopPropagation(); onToggleVideo(nextVideoSource(videoSource)); }}>
            <ChromeIcon name="video" size={ICON} color={videoActive ? SELECTED_INK : '#FFFFFF'} />
          </LiveCallButton>
          <LiveCallButton
            testID="live-floating-mic"
            label={ct(muted ? 'liveMicResume' : 'liveMicPause')}
            size={BUTTON}
            selected={muted}
            onPress={event => { event.stopPropagation(); onToggleMic(); }}>
            {muted ? <LiveMicOffIcon color={SELECTED_INK} size={ICON} /> : <ChromeIcon name="micLive" size={ICON} color="#FFFFFF" />}
          </LiveCallButton>
          <LiveCallButton
            testID="live-floating-close"
            label={ct('liveStop')}
            size={BUTTON}
            kind="hangup"
            onPress={event => { event.stopPropagation(); onHangup(); }}>
            <LiveHangupIcon color="#FFFFFF" size={ICON} />
          </LiveCallButton>
        </View>
        {/* The grabber sits on the card's lower edge, outside the row, so the row stays centred. */}
        <View pointerEvents="none" style={styles.grabber} />
      </Pressable>
      <LiveCallPrompt voice={voice} language={language} onConfirm={onConfirm} onRetryVideo={onRetryVideo} />
    </View>
  );
}

/**
 * The card's geometry (the Duo call card): a 72 dp capsule inset by the chat's side margin. The chat
 * draws the frosted backdrop of this same rect under it ([floatingCardGlass]).
 */
export const FLOATING_CARD_HEIGHT = 72;
const AVATAR = 32;
const BUTTON = 44;
const ICON = 18;

/** The rounded rect the chat's EdgeBlur frosts under the card, in the chat's coordinates. */
export function floatingCardGlass(top: number, screenWidth: number, sigma: number) {
  return {x: chatMetrics.side, y: top, width: screenWidth - chatMetrics.side * 2, height: FLOATING_CARD_HEIGHT,
    radius: FLOATING_CARD_HEIGHT / 2, sigma};
}

const styles = StyleSheet.create({
  wrap: {
    position: 'absolute',
    left: chatMetrics.side,
    right: chatMetrics.side,
    zIndex: 30,
    gap: 8,
  },
  // Let the blurred conversation show through while keeping white controls legible.
  card: {
    height: FLOATING_CARD_HEIGHT,
    borderRadius: FLOATING_CARD_HEIGHT / 2,
    overflow: 'hidden',
    backgroundColor: 'rgba(36,36,38,0.48)',
    flexDirection: 'row',
    alignItems: 'center',
    paddingLeft: (FLOATING_CARD_HEIGHT - AVATAR) / 2,
    paddingRight: (FLOATING_CARD_HEIGHT - BUTTON) / 2,
    gap: 10,
  },
  onLight: {backgroundColor: 'rgba(28,28,30,0.68)'},
  avatar: {borderRadius: AVATAR / 2, overflow: 'hidden'},
  wave: {
    flex: 1,
    height: 28,
  },
  actions: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 10,
  },
  grabber: {
    position: 'absolute',
    bottom: 5,
    left: '50%',
    marginLeft: -18,
    width: 36,
    height: 4,
    borderRadius: 2,
    backgroundColor: 'rgba(255,255,255,0.36)',
  },
});
