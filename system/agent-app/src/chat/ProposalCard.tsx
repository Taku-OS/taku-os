/**
 * What the event bus asks the user, in the conversation's stream: an event wants to start a turn
 * here, a schedule wants to run by itself, or its run stopped because it needs the user. Nothing runs
 * until the user says so. The card names the source that woke it, says what the event carried in the
 * event's own words (plain text, never instructions), and offers Confirm, Dismiss and Later. A
 * schedule's card shows its whole instructions, its times and what its runs may do, and offers to
 * allow it from now on, or only the run that is due. Later only folds the card on this device until it is due again. After a
 * Confirm the card follows the queued job until its reply is in the conversation, or why it stopped. It shares the Task card's shell and status
 * words, so both read as one family in the stream.
 */
import React, {useEffect, useState} from 'react';
import {Animated, Platform, Pressable, StyleSheet, Text, View} from 'react-native';
import * as Haptics from 'expo-haptics';
import {Icon} from '../components/Icon';
import {chatColors, chatMotion, chatType, themedStyles} from './chatTheme';
import {chatText} from './chatText';
import {sourceIcon} from './proactiveSource';
import {proactiveTextFor} from '../i18n/proactive';
import {clip, isSnoozed, localClock, needsAnswer, type GrantReach, type ProposalView} from '../model/proactiveEvents';
import {proposalChoices, proposalReason} from './proposalChoices';
import {containsChinese} from '../theme';

/** A proposal that closes within this long says when. */
const CLOSING_SOON_MS = 2 * 3_600_000;

export interface ProposalCardProps {
  language: 'en' | 'zh';
  view: ProposalView;
  /** The conversation it would wake, when that is not the page it shows on; '' on that conversation's own page. */
  conversation: string;
  now: number;
  /** Resolve false when the bus did not take the choice; the card then says so and stays open. */
  onConfirm: (reach: GrantReach) => Promise<boolean>;
  onDismiss: () => Promise<boolean>;
  /** Folds the card until later; false when it closes too soon to come back to. */
  onLater: () => boolean;
  /** Unfolds a folded card. */
  onShow: () => void;
  /** Removes the card of a run that failed or was blocked. */
  onClear: () => void;
  /** Opens the conversation it runs in, once it runs there; absent on that conversation's own page. */
  onView?: () => void;
  /** Opens the Proactivity page. */
  onManage?: () => void;
}

export function ProposalCard({language, view, conversation, now, onConfirm, onDismiss, onLater, onShow, onClear, onView, onManage}: ProposalCardProps) {
  const t = proactiveTextFor(language), ct = chatText(language);
  const zh = language === 'zh';
  const source = t.source(view.binding.source);
  const content = t.content(view, now);
  const [settle] = useState(() => new Animated.Value(1));
  // The status word and the actions change together; a short fade carries the eye across.
  useEffect(() => {
    settle.setValue(0.35);
    Animated.timing(settle, {toValue: 1, duration: chatMotion.colorMs, useNativeDriver: true}).start();
  }, [settle, view.phase]);
  // "Later" had no room left before the proposal closes: said once, for the deadline it was asked about.
  const [refusedDeadline, setRefusedDeadline] = useState(0);
  const tooLate = refusedDeadline === view.expiresAt;

  if (isSnoozed(view, now)) {
    const until = t('laterAt', {time: localClock(view.snoozedUntil)});
    return <Pressable testID={`proposal-fold-${view.id}`} accessibilityRole="button" accessibilityLabel={`${source}. ${content.title}. ${until}. ${t('showNow')}`}
      onPress={onShow} style={({pressed}) => [styles.fold, pressed && styles.pressed]}>
      <Icon name={sourceIcon(view.binding.source)} size={16} color={chatColors.textSecondary}/>
      <Text numberOfLines={1} style={[chatType.bodyMdMedium(containsChinese(content.title)), styles.foldTitle]}>{content.title}</Text>
      <Text numberOfLines={1} style={[chatType.bodyMd(zh), styles.foldTime]}>{until}</Text>
    </Pressable>;
  }

  const sending = view.phase === 'confirming' || view.phase === 'declining';
  const working = view.phase === 'queued' || view.phase === 'running', over = view.reason !== null;
  const schedule = !!view.binding.cron;
  const status = view.phase === 'failed' ? {text: t('cardFailed'), color: chatColors.textError}
    : working ? {text: ct('inProgress'), color: chatColors.statusProgress} : {text: ct('needsYou'), color: chatColors.statusAttention};
  const facts = [conversation ? t('inConversation', {name: clip(conversation, 40)}) : '', ...t.terms(view.binding), ...content.facts].filter(Boolean).join(' · ');
  // Sentences follow each other with a space in English and directly in Chinese.
  const closing = view.phase === 'open' && view.expiresAt - now < CLOSING_SOON_MS ? t('closesAt', {time: localClock(view.expiresAt)}) : '';
  const note = over ? clip(proposalReason(view, language), 300)
    : working ? t('cardQueued') : view.kind === 'grant' ? t('grantAsk') : [schedule ? '' : t(view.binding.permissionMode === 'ask' ? 'cardAsk' : 'cardReadOnly'), closing].filter(Boolean).join(zh ? '' : ' ');
  const choices = proposalChoices(view);
  const confirm = (reach: GrantReach) => {
    if (sending) return;
    if (Platform.OS === 'android') void Haptics.performAndroidHapticsAsync(Haptics.AndroidHaptics.Confirm).catch(() => {});
    void onConfirm(reach);
  };
  const later = () => { if (!onLater()) setRefusedDeadline(view.expiresAt); };
  // A run that stopped for something no answer here can give is taken further in its conversation.
  const resolvesInTask = view.phase === 'blocked' && choices.length === 0;
  const viewTask = onView && (working || over) && <Pressable testID={`proposal-view-${view.id}`} accessibilityRole="button"
    accessibilityLabel={`${ct('viewTask')}: ${conversation}`} onPress={onView}
    style={({pressed}) => [styles.pill, resolvesInTask && styles.primary, pressed && styles.pressed]}>
    <Text numberOfLines={1} style={[chatType.bodyMdMedium(zh), resolvesInTask ? styles.primaryText : styles.pillText]}>{ct('viewTask')}</Text>
  </Pressable>;

  return <View testID={`proposal-card-${view.id}`} style={styles.card}>
    <View style={styles.head}>
      <Pressable testID={`proposal-source-${view.id}`} accessibilityRole="button" accessibilityLabel={`${source}. ${t('manage')}`} disabled={!onManage} onPress={onManage} hitSlop={8}
        style={({pressed}) => [styles.badge, pressed && styles.pressed]}>
        <View style={styles.disc}><Icon name={sourceIcon(view.binding.source)} size={16} color={chatColors.icon}/></View>
        <Text numberOfLines={1} style={[chatType.bodyMdMedium(containsChinese(source)), styles.source]}>{source}</Text>
      </Pressable>
      <Text accessibilityLiveRegion="polite" numberOfLines={1} style={[chatType.bodyMd(zh), styles.status, {color: status.color}]}>{status.text}</Text>
    </View>
    <Animated.View style={[styles.text, {opacity: settle}]}>
      <Text accessibilityRole="header" numberOfLines={2} style={[chatType.bodyXlMedium(containsChinese(content.title)), styles.title]}>{content.title}</Text>
      {/* What the user is asked to allow is always there in full. */}
      {!!content.instructions && <Text numberOfLines={needsAnswer(view) ? undefined : 4} style={[chatType.bodyLg(containsChinese(content.instructions)), styles.body]}>{content.instructions}</Text>}
      {content.lines.map((line, index) => <Text key={index} numberOfLines={content.lines.length > 1 ? 1 : 4} style={[chatType.bodyLg(containsChinese(line)), styles.body]}>{line}</Text>)}
      {!!facts && <Text style={[chatType.bodyMd(containsChinese(facts)), styles.facts]}>{facts}</Text>}
    </Animated.View>
    {!!note && <Text style={[chatType.bodyMd(containsChinese(note)), styles.note]}>{note}</Text>}
    {(view.refused !== '' || tooLate) && <Text accessibilityLiveRegion="polite" style={[chatType.bodyMd(zh), styles.refused]}>
      {view.refused !== '' ? t('cardRefused') : t('closesAt', {time: localClock(view.expiresAt)})}</Text>}
    <View style={styles.actions}>
      {resolvesInTask && viewTask}
      {choices.map(({reach, label}, index) => <Pressable key={reach} testID={`proposal-${reach === 'always' ? 'allow' : 'confirm'}-${view.id}`}
        accessibilityRole="button" accessibilityLabel={`${t(label)}: ${content.title}`}
        accessibilityState={{disabled: sending, busy: view.phase === 'confirming'}} disabled={sending} onPress={() => confirm(reach)}
        style={({pressed}) => [styles.pill, index === 0 && styles.primary, sending && (index > 0 || view.phase === 'declining') && styles.idle, pressed && styles.pressed]}>
        <Text numberOfLines={1} style={[chatType.bodyMdMedium(zh), index === 0 ? styles.primaryText : styles.pillText]}>{t(label)}</Text>
      </Pressable>)}
      {!over && !working && <>
        <Pressable testID={`proposal-dismiss-${view.id}`} accessibilityRole="button" accessibilityLabel={`${t(schedule ? 'notNow' : 'dismiss')}: ${content.title}`}
          accessibilityState={{disabled: sending, busy: view.phase === 'declining'}} disabled={sending} onPress={() => { void onDismiss(); }}
          style={({pressed}) => [styles.pill, view.phase === 'declining' && styles.chosen, view.phase === 'confirming' && styles.idle, pressed && styles.pressed]}>
          <Text numberOfLines={1} style={[chatType.bodyMdMedium(zh), styles.pillText, view.phase === 'declining' && styles.chosenText]}>{t(schedule ? 'notNow' : 'dismiss')}</Text>
        </Pressable>
        {!schedule && <Pressable testID={`proposal-later-${view.id}`} accessibilityRole="button" accessibilityLabel={`${t('later')}: ${content.title}`}
          accessibilityState={{disabled: sending || tooLate}} disabled={sending || tooLate} onPress={later}
          style={({pressed}) => [styles.pill, (sending || tooLate) && styles.idle, pressed && styles.pressed]}>
          <Text numberOfLines={1} style={[chatType.bodyMdMedium(zh), styles.pillText]}>{t('later')}</Text>
        </Pressable>}
      </>}
      {view.phase === 'blocked' && onManage && <Pressable testID={`proposal-manage-${view.id}`} accessibilityRole="button" accessibilityLabel={t('manage')} onPress={onManage}
        style={({pressed}) => [styles.pill, pressed && styles.pressed]}>
        <Text numberOfLines={1} style={[chatType.bodyMdMedium(zh), styles.pillText]}>{t('manage')}</Text>
      </Pressable>}
      {over && <Pressable testID={`proposal-clear-${view.id}`} accessibilityRole="button" accessibilityLabel={t('gotIt')} onPress={onClear}
        style={({pressed}) => [styles.pill, pressed && styles.pressed]}>
        <Text numberOfLines={1} style={[chatType.bodyMdMedium(zh), styles.pillText]}>{t('gotIt')}</Text>
      </Pressable>}
      {!resolvesInTask && viewTask}
    </View>
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  // The Task card's shell: 24 dp corners, one hairline outline, 20 dp padding.
  card: {borderRadius: 24, borderWidth: StyleSheet.hairlineWidth * 2, borderColor: chatColors.cardOutline,
    backgroundColor: chatColors.assistantBubble, paddingHorizontal: 20, paddingTop: 16, paddingBottom: 22, gap: 14},
  head: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', gap: 12},
  // The source badge: its glyph on a 28 dp disc, then its name. It is what tells this card from a Task's.
  badge: {flexDirection: 'row', alignItems: 'center', gap: 8, flexShrink: 1, minHeight: 28},
  disc: {width: 28, height: 28, borderRadius: 14, alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.fillControl},
  source: {color: chatColors.textPrimary, fontSize: 13, lineHeight: 18, flexShrink: 1},
  status: {fontSize: 13, lineHeight: 18},
  text: {gap: 6},
  title: {color: chatColors.textPrimary, lineHeight: 24},
  body: {color: chatColors.textSecondary},
  facts: {color: chatColors.textTertiary, fontSize: 13, lineHeight: 18},
  note: {color: chatColors.textTertiary, fontSize: 13, lineHeight: 18},
  refused: {color: chatColors.textError},
  actions: {flexDirection: 'row', flexWrap: 'wrap', gap: 8, marginTop: 4},
  pill: {height: 38, borderRadius: 19, paddingHorizontal: 16, alignItems: 'center', justifyContent: 'center', maxWidth: '100%',
    backgroundColor: chatColors.fillControl},
  // The one filled action of the card.
  primary: {backgroundColor: chatColors.pill},
  primaryText: {color: chatColors.pillText},
  pillText: {color: chatColors.textPrimary},
  chosen: {backgroundColor: chatColors.chosen},
  chosenText: {color: chatColors.onChosen},
  idle: {opacity: 0.4},
  pressed: {opacity: 0.7},
  fold: {height: 38, borderRadius: 19, paddingHorizontal: 14, flexDirection: 'row', alignItems: 'center', gap: 8, alignSelf: 'flex-start', maxWidth: '100%',
    backgroundColor: chatColors.assistantBubble},
  foldTitle: {color: chatColors.textPrimary, fontSize: 13, lineHeight: 18, flexShrink: 1},
  foldTime: {color: chatColors.textTertiary, fontSize: 13, lineHeight: 18},
}));
