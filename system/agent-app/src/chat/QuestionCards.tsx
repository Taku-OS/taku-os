/**
 * The cards in the conversation that wait for the user: a native request's own card (PendingCard),
 * a single taku_service call as a two-layer bill (ServiceConfirmCard) and the way to requests only
 * the pending-requests page can show (NativeRequestsCard). Confirm on any broker card, bill or
 * batch, is guarded the same way (useConfirmGuard).
 */
import React, {createContext, useContext, useRef, useState, type RefObject} from 'react';
import {Animated, Pressable, StyleSheet, TextInput, View, type GestureResponderEvent} from 'react-native';
import {Button, Divider, hitSlopFor, size, space, TakuIcon, TakuText, TakuThemeProvider, useTakuTheme} from '../design-system';
import {textFor, type Language} from '../i18n';
import {list, record, string, type Json, type PendingQuestion} from '../model/session';
import {confirmPressedIn, confirmPressGoesThrough, confirmTouchEnded, requiresConfirmGuard, type ConfirmTouch,
  type ServiceConfirm} from '../model/serviceConfirm';
import {typography} from '../theme';
import {chatInk as colors, Label, StatusDot} from './ChatLabel';
import {chatColors, themedStyles, useChatAppearance} from './chatTheme';
import {useDetailsFold} from './useDetailsFold';

/** Confirm's hold, as the list keeps it (useRowsMoved): [movedAt] is written only by [markMoved]. */
interface RowsMoved {
  movedAt: RefObject<number>;
  markMoved: () => void;
}

interface PendingCardProps extends RowsMoved {
  question: PendingQuestion;
  language: Language;
  busy: boolean;
  onAnswer: (key: string, response: Json) => void;
  onOpenRequest: () => void;
}

/**
 * A native request answered in place: a question, an approval or a confirmation, a broker's
 * taku_service batch among them. The card's own layout marks a move, and Confirm on a broker card
 * is guarded; its other answers take any touch.
 */
export function PendingCard({question, language, busy, movedAt, markMoved, onAnswer, onOpenRequest}: PendingCardProps) {
  const t = textFor(language), [answers, setAnswers] = useState<Record<string, string>>({}), confirm = useConfirmGuard(movedAt);
  const args = record(question.params.arguments), method = question.method;
  let title = string(args.title) || string(args.question) || t('needsYou');
  let description = string(args.summary), options: {label: string; response: Json; primary?: boolean}[] = [];
  if (method === 'phone/askUser') options = list(args.options).filter(v => typeof v === 'string').map((label, optionIndex) => ({label: string(label), response: {optionIndex}, primary: optionIndex === 0}));
  if (method === 'phone/confirmAction') options = [{label: string(args.confirmLabel) || t('confirm'), response: {decision: 'confirm'}, primary: true}, {label: t('editDetails'), response: {decision: 'modify'}}, {label: t('notNow'), response: {decision: 'cancel'}}];
  if (method === 'phone/action/requestApproval') { title = string(question.params.reason) || t('needsYou'); options = [{label: t('allowOnce'), response: {decision: 'accept'}, primary: true}, {label: t('decline'), response: {decision: 'decline'}}]; }
  const questions = method === 'item/tool/requestUserInput' ? list(question.params.questions).map(record) : [];
  const supported = options.length > 0 || questions.length > 0;
  const submitAnswers = () => onAnswer(question.key, {answers: Object.fromEntries(questions.map(q => [string(q.id), {answers: [answers[string(q.id)].trim()]}]))});
  return <View style={styles.question} onLayout={markMoved}>
    <View style={styles.questionEyebrow}><StatusDot color={colors.brand}/><Label role="caption" style={styles.secondary}>{t('needsYou')}</Label></View>
    <Label role="label">{title}</Label>
    {!!description && <Label role="meta" style={styles.questionDescription}>{description}</Label>}
    {method === 'phone/action/requestApproval' && list(question.params.approvalDetails).map((detail, i) => <Label key={i}>{string(detail)}</Label>)}
    {method === 'phone/confirmAction' && list(args.fields).map((field, i) => { const f = record(field); return <View key={i} style={[styles.fact, f.style === 'notice' && styles.notice]}><Label role="caption" style={styles.secondary}>{string(f.label)}</Label><Label>{string(f.value)}</Label></View>; })}
    {questions.map((q, i) => <View key={string(q.id) || i} style={styles.questionInput}>
      <Label>{string(q.question)}</Label>
      {list(q.options).map((option, j) => { const o = record(option), label = string(o.label), selected = answers[string(q.id)] === label; return <Pressable key={j} accessibilityRole="button" accessibilityState={{selected, disabled: busy}} disabled={busy} onPress={() => setAnswers(previous => ({...previous, [string(q.id)]: label}))} style={[styles.option, selected && styles.selectedOption]}><Label role="meta">{label}</Label>{!!o.description && <Label role="caption" style={styles.secondary}>{string(o.description)}</Label>}</Pressable>; })}
      <TextInput accessibilityLabel={string(q.question)} placeholder={t('answerPlaceholder')} placeholderTextColor={colors.muted}
        secureTextEntry={q.isSecret === true} autoCorrect={q.isSecret !== true} value={answers[string(q.id)] || ''} editable={!busy}
        onChangeText={value => setAnswers(previous => ({...previous, [string(q.id)]: value}))} style={[typography('body', language === 'zh'), styles.answerInput]}/>
    </View>)}
    {options.map((option, i) => {
      const answer = () => onAnswer(question.key, option.response);
      if (!requiresConfirmGuard(question, option.response)) return <AnswerButton key={i} label={option.label} primary={option.primary} busy={busy} onPress={answer}/>;
      // The buttons stack down the card: the guarded one's view keeps the column's full width.
      return <View key={i} {...confirm.touch}>
        <AnswerButton label={option.label} primary={option.primary} busy={busy} onPress={() => confirm.press(answer)}/>
      </View>;
    })}
    {questions.length > 0 && <Pressable accessibilityRole="button" disabled={busy || questions.some(q => !answers[string(q.id)]?.trim())} onPress={submitAnswers}
      style={[styles.answerButton, styles.primaryButton, (busy || questions.some(q => !answers[string(q.id)]?.trim())) && {opacity: 0.4}]}><Label role="meta" style={{color: colors.white}}>{t('submit')}</Label></Pressable>}
    {!supported && <><Label role="meta" style={styles.questionDescription}>{t('unsupportedRequest')}</Label><Pressable accessibilityRole="button" onPress={onOpenRequest} style={styles.answerButton}><Label role="meta">{t('nativeControls')}</Label></Pressable></>}
  </View>;
}

interface ServiceConfirmCardProps extends RowsMoved {
  question: PendingQuestion;
  card: ServiceConfirm;
  language: Language;
  busy: boolean;
  onBrowse: () => void;
  onAnswer: (key: string, response: Json) => void;
}

/**
 * A taku_service confirmation, as a bill: the service and what the call sends and saves, its
 * Details folded under them, then the estimate right above Confirm. Every row the broker showed is
 * in Details, with Edit details at their end. The card takes its opened or folded height at once
 * and only the details fade (useDetailsFold). Touching Details stops the list following
 * ([onBrowse]) and marks a move, so a touch on Confirm during the fade-out is refused; the card's
 * own layout marks one too.
 */
export function ServiceConfirmCard(props: ServiceConfirmCardProps) {
  return <TakuThemeProvider appearance={useChatAppearance()}><ServiceConfirmBill {...props}/></TakuThemeProvider>;
}

function ServiceConfirmBill({question, card, language, busy, movedAt, markMoved, onBrowse, onAnswer}: ServiceConfirmCardProps) {
  const t = textFor(language), {colors: theme} = useTakuTheme(), {open, laidOut, toggle, opacity, chevron} = useDetailsFold();
  const confirm = useConfirmGuard(movedAt);
  const answer = (decision: 'confirm' | 'modify' | 'cancel') => onAnswer(question.key, {decision});
  return <View style={styles.question} onLayout={markMoved}>
    <View style={styles.questionEyebrow}><StatusDot color={colors.brand}/><TakuText variant="caption/12-compact" color="secondary">{t('needsYou')}</TakuText></View>
    <TakuText variant="label/16">{card.service}{!!card.tier && <TakuText variant="body/14" color="tertiary">{`  ${card.tier}`}</TakuText>}</TakuText>
    {!!card.effects && <TakuText variant="body/14" color="secondary">{card.effects}</TakuText>}
    <View>
      <Pressable accessibilityRole="button" accessibilityLabel={t(open ? 'hideDetails' : 'showDetails')} accessibilityState={{expanded: open}}
        hitSlop={{top: hitSlopFor(size.button.compact), bottom: hitSlopFor(size.button.compact)}}
        onPress={() => { markMoved(); onBrowse(); toggle(); }} style={styles.detailsToggle}>
        <TakuText variant="caption/12-compact" color="tertiary">{t('details')}</TakuText>
        <Animated.View style={chevron}><TakuIcon name="chevronDown" size={16} color={theme.icons.tertiary}/></Animated.View>
      </Pressable>
      {laidOut && <Animated.View pointerEvents={open ? 'auto' : 'none'} accessibilityElementsHidden={!open}
        importantForAccessibility={open ? 'auto' : 'no-hide-descendants'} style={[styles.serviceDetails, {opacity}]}>
        <TakuText variant="body/14" color="secondary" style={styles.serviceLead}>{card.summary}</TakuText>
        {card.details.map((row, i) => <TakuText key={i} variant="caption/12-compact" color="tertiary">
          {row.label}{' '}<TakuText variant="caption/12-compact" style={styles.serviceValue}>{row.value}</TakuText>
        </TakuText>)}
        <Button label={t('editDetails')} hierarchy="secondary" size="compact" disabled={busy} onPress={() => answer('modify')} style={styles.editDetails}/>
      </Animated.View>}
    </View>
    <Divider/>
    <View style={styles.settlement}>
      <TakuText variant="caption/12-compact" color="secondary">{card.estimate.label}</TakuText>
      <TakuText variant="label/16" style={styles.tabular}>{card.estimate.credits}{!!card.estimate.usd && <TakuText variant="body/14" color="tertiary" style={styles.tabular}>{`  ${card.estimate.usd}`}</TakuText>}</TakuText>
      <View style={styles.serviceActions}>
        <View style={styles.confirmSlot} {...confirm.touch}>
          <Button label={card.confirmLabel || t('confirm')} hierarchy="primary" size="comfortable" fill disabled={busy}
            onPress={() => confirm.press(() => answer('confirm'))}/>
        </View>
        <Button label={t('cancel')} hierarchy="secondary" size="comfortable" fill disabled={busy} onPress={() => answer('cancel')}/>
      </View>
    </View>
  </View>;
}

function AnswerButton({label, primary, busy, onPress}: {label: string; primary?: boolean; busy: boolean; onPress: () => void}) {
  return <Pressable accessibilityRole="button" disabled={busy} onPress={onPress}
    style={({pressed}) => [styles.answerButton, primary && styles.primaryButton, busy && {opacity: 0.4}, pressed && {opacity: 0.7}]}>
    <Label role="meta" style={{color: primary ? colors.white : colors.ink}}>{label}</Label>
  </Pressable>;
}

/**
 * Confirm on a broker card (requiresConfirmGuard), bill or batch. [touch] goes on the view around
 * the button and [press] runs the button's confirmation. It takes a touch only if the touch began
 * once the rows had held their place and size on screen for CONFIRM_STILL_MS ([movedAt], kept by
 * useRowsMoved): one that begins while they move (Details, the keyboard, a scroll, a streaming
 * reply, the sidebar's slide) was aimed at whatever was there before, so it does nothing. A press
 * with no finger down (an accessibility click) goes through (confirmPressGoesThrough).
 */
export function useConfirmGuard(movedAt: RefObject<number>) {
  // The fingers' verdict lives from the first finger down to the last one up, or a cancel.
  const verdict = useRef<ConfirmTouch>(null), log = useContext(ConfirmTouchLog);
  return {
    touch: {
      onTouchStart: ({nativeEvent: {timestamp}}: GestureResponderEvent) => {
        verdict.current = confirmPressedIn(verdict.current, timestamp, movedAt.current);
        log?.({type: 'touchStart', at: timestamp, movedAt: movedAt.current, verdict: verdict.current});
      },
      onTouchEnd: ({nativeEvent: {timestamp, touches}}: GestureResponderEvent) => {
        verdict.current = confirmTouchEnded(verdict.current, touches.length);
        log?.({type: 'touchEnd', at: timestamp, fingersLeft: touches.length, verdict: verdict.current});
      },
      onTouchCancel: ({nativeEvent: {timestamp}}: GestureResponderEvent) => {
        verdict.current = null;
        log?.({type: 'touchCancel', at: timestamp});
      },
    },
    press: (confirm: () => void) => {
      const goesThrough = confirmPressGoesThrough(verdict.current);
      log?.({type: 'press', goesThrough});
      if (goesThrough) confirm();
    },
  };
}

/** One of Confirm's events as its guard judged it; [at] is the touch event's own timestamp. */
export type ConfirmTouchEvent =
  | {type: 'touchStart'; at: number; movedAt: number; verdict: ConfirmTouch}
  | {type: 'press'; goesThrough: boolean}
  | {type: 'touchEnd'; at: number; fingersLeft: number; verdict: ConfirmTouch}
  | {type: 'touchCancel'; at: number};

/**
 * Where Confirm's guard reports each event as it judges it. The app provides none; the touch
 * probe's shot (gallery/ConfirmTouchShot, in development builds only) lists what JS received.
 */
export const ConfirmTouchLog = createContext<((event: ConfirmTouchEvent) => void) | null>(null);

/** Requests the cards cannot answer in place: the card opens the pending-requests page. */
export function NativeRequestsCard({language, onOpen}: {language: Language; onOpen: () => void}) {
  return <View style={styles.question}>
    <Label role="label">{textFor(language)('needsYou')}</Label>
    <Pressable accessibilityRole="button" onPress={onOpen} style={styles.answerButton}><Label role="meta">{language === 'zh' ? '查看待处理请求' : 'Review pending requests'}</Label></Pressable>
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  secondary: {color: colors.secondary},
  question: {padding: 16, backgroundColor: colors.surface, borderRadius: 16, borderWidth: 1, borderColor: colors.border, gap: 8},
  questionEyebrow: {flexDirection: 'row', gap: 8, alignItems: 'center', marginBottom: 4}, questionDescription: {color: colors.secondary, marginBottom: 4},
  fact: {gap: 4, paddingVertical: 8, borderBottomColor: colors.border, borderBottomWidth: StyleSheet.hairlineWidth},
  notice: {paddingHorizontal: 10, backgroundColor: colors.subtle, borderRadius: 8}, selectedOption: {borderColor: colors.brand, backgroundColor: colors.subtle},
  answerButton: {minHeight: 48, paddingHorizontal: 16, paddingVertical: 12, justifyContent: 'center', alignItems: 'center', borderRadius: 6, backgroundColor: colors.control, marginTop: 4},
  primaryButton: {backgroundColor: chatColors.inverse},
  // The taku_service card: a 32 dp Details row (48 dp with its hit slop), one line per detail
  // (caption key, monospace value), and the estimate over Confirm and Cancel side by side.
  detailsToggle: {minHeight: size.button.compact, flexDirection: 'row', alignItems: 'center', gap: space.tight},
  serviceDetails: {gap: space.tight, paddingBottom: space.tight}, serviceLead: {marginBottom: space.tight},
  serviceValue: {fontFamily: 'TakuCode', letterSpacing: 0}, editDetails: {marginTop: space.tight},
  settlement: {gap: space.extraTight}, serviceActions: {flexDirection: 'row', gap: space.small, marginTop: space.small},
  // A row of its own, so the filled Confirm stretches across it at its 48 dp.
  confirmSlot: {flex: 1, flexDirection: 'row'}, tabular: {fontVariant: ['tabular-nums']},
  questionInput: {gap: 8, marginTop: 8}, option: {minHeight: 48, justifyContent: 'center', borderColor: colors.border, borderWidth: 1, borderRadius: 8, padding: 12, gap: 4},
  answerInput: {color: chatColors.textPrimary, minHeight: 48, paddingHorizontal: 12, paddingVertical: 10, borderWidth: 1, borderColor: colors.border, borderRadius: 6},
}));
