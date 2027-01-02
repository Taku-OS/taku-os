import React from 'react';
import {Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import {chatType} from './chatTheme';
import {SELECTED_INK} from './LiveCallButton';
import {proposalChoices, proposalReason} from './proposalChoices';
import {proactiveTextFor} from '../i18n/proactive';
import {needsAnswer, type GrantReach, type ProposalView} from '../model/proactiveEvents';
import {containsChinese} from '../theme';

export interface LiveEventActions {
  /** The user moved on to the card [id]. */
  onShow: (id: string) => void;
  /** The user's answer to the card as it was drawn. */
  onConfirm: (shown: ProposalView, reach: GrantReach) => void;
  onDecline: (shown: ProposalView) => void;
  /** The user has seen why a run stopped. */
  onClear: (id: string) => void;
}

/**
 * What the event bus asks while a call is open, the same questions the chat's cards carry. One shows
 * at a time; the count moves to the next, so several never cover the call. Which one that is belongs to
 * the call, not to this view: the fullscreen and the floating call show the same one.
 */
export function LiveEventPrompt({views, shownId, now, language, onShow, onConfirm, onDecline, onClear}: LiveEventActions & {
  views: readonly ProposalView[]; shownId: string; now: number; language: 'en' | 'zh';
}) {
  const t = proactiveTextFor(language), chinese = language === 'zh';
  const waiting = views.filter(view => needsAnswer(view) && view.snoozedUntil <= now);
  // An answered card leaves the list: the first one left takes its place.
  const index = Math.max(0, waiting.findIndex(view => view.id === shownId)), view = waiting[index];
  if (!view) return null;
  const content = t.content(view, now), blocked = view.reason !== null, sending = view.phase === 'confirming' || view.phase === 'declining';
  const lines = [blocked ? proposalReason(view, language) : '', content.instructions, blocked ? '' : content.lines.join('\n'), [...t.terms(view.binding), ...content.facts].join(' · '),
    view.refused ? t('cardRefused') : ''].filter(Boolean);
  const button = (testID: string, label: string, primary: boolean, onPress: () => void) => (
    <Pressable key={testID} testID={testID} accessibilityRole="button" accessibilityLabel={`${label}: ${content.title}`} accessibilityState={{disabled: sending}}
      disabled={sending} onPress={onPress} hitSlop={4}
      style={({pressed}) => [styles.button, primary && styles.primary, (pressed || sending) && styles.pressed]}>
      <Text style={[chatType.bodyMdMedium(chinese), primary ? styles.primaryInk : styles.ink]}>{label}</Text>
    </Pressable>
  );
  return (
    <View testID="live-event-prompt" accessibilityLiveRegion="polite" style={styles.card}>
      <View style={styles.head}>
        <Text numberOfLines={1} style={[chatType.bodyMdMedium(containsChinese(content.title)), styles.ink, styles.title]}>
          {blocked ? `${content.title} · ${t('blockedTitle')}` : content.title}
        </Text>
        {waiting.length > 1 && <Pressable testID="live-event-next" accessibilityRole="button" accessibilityLabel={t('pendingItems', {n: index + 1, total: waiting.length})}
          onPress={() => onShow(waiting[(index + 1) % waiting.length].id)} hitSlop={12} style={({pressed}) => [styles.count, pressed && styles.pressed]}>
          <Text style={[chatType.bodyMd(chinese), styles.ink]}>{t('pendingItems', {n: index + 1, total: waiting.length})}</Text>
        </Pressable>}
      </View>
      {/* All of what is allowed can be read, however long it is; each card starts at its top. */}
      <ScrollView key={view.id} style={styles.text} nestedScrollEnabled persistentScrollbar>
        {lines.map((line, at) => <Text key={at} style={[chatType.bodyMd(containsChinese(line)), at === 0 ? styles.ink : styles.quiet]}>{line}</Text>)}
      </ScrollView>
      <View style={styles.actions}>
        {blocked ? button('live-event-clear', t('gotIt'), false, () => onClear(view.id))
          : button('live-event-decline', t(view.binding.cron ? 'notNow' : 'dismiss'), false, () => onDecline(view))}
        {proposalChoices(view).reverse().map(({reach, label}, at, all) =>
          button(reach === 'always' ? 'live-event-allow' : 'live-event-once', t(label), at === all.length - 1, () => onConfirm(view, reach)))}
      </View>
    </View>
  );
}

const styles = StyleSheet.create({
  card: {alignSelf: 'stretch', borderRadius: 20, padding: 14, gap: 12, backgroundColor: 'rgba(36,36,38,0.92)'},
  head: {flexDirection: 'row', alignItems: 'center', gap: 8},
  title: {flex: 1},
  count: {minHeight: 24, paddingHorizontal: 10, borderRadius: 12, justifyContent: 'center', backgroundColor: 'rgba(255,255,255,0.12)'},
  text: {maxHeight: 112, flexGrow: 0},
  actions: {flexDirection: 'row', flexWrap: 'wrap', justifyContent: 'flex-end', gap: 8},
  button: {minHeight: 40, paddingHorizontal: 16, borderRadius: 20, alignItems: 'center', justifyContent: 'center', backgroundColor: 'rgba(255,255,255,0.08)'},
  primary: {backgroundColor: '#FFFFFF'},
  ink: {color: '#FFFFFF'},
  quiet: {color: 'rgba(255,255,255,0.64)'},
  primaryInk: {color: SELECTED_INK},
  pressed: {opacity: 0.72},
});
