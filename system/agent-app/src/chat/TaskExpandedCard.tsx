/**
 * A pinned Task opened in place ("Single Chat Flow" 1-1 1725:2761, 1-2 1725:2880): a glass card
 * under the title row with the Task's name, its live screen when it drives one, and what it is
 * doing: its own plan when the turn keeps one (the explanation, then each step ticked, spinning or
 * still to do), else the current step. Under it: Stop, Enter task and Ask Taku. The scrim behind
 * it is drawn by the host, between the conversation and the title row.
 */
import React, {useEffect, useState, type ReactNode} from 'react';
import {Animated, Easing, Pressable, StyleSheet, Text, View} from 'react-native';
import {ChromeIcon} from './ChromeIcon';
import {GlassRim} from './ChatSurfaces';
import {chatColors, chatMetrics, chatMotion, chatType, themedStyles} from './chatTheme';
import {stepIcon, stepText} from './taskStep';
import {useMotionAllowed} from './useMotionAllowed';
import {textFor, type TextKey} from '../i18n';
import {containsChinese} from '../theme';
import type {TaskPlan, TaskStep} from '../model/taskStatus';

export function TaskExpandedCard({language, top, title, step, plan, preview, stopping, onStop, onEnter, onAsk}: {
  language: 'en' | 'zh';
  /** The title row's bottom edge (window dp). */
  top: number;
  title: string;
  step?: TaskStep;
  plan?: TaskPlan;
  /** The Task's live screen (1-1 1725:2765); null when it drives none. */
  preview: ReactNode | null;
  stopping: boolean;
  onStop: () => void;
  onEnter: () => void;
  onAsk: () => void;
}) {
  const t = (key: keyof typeof WORDS.en) => WORDS[language][key], app = textFor(language);
  const moving = useMotionAllowed();
  const [shown] = useState(() => new Animated.Value(moving ? 0 : 1));
  useEffect(() => {
    if (!moving) return;
    Animated.timing(shown, {toValue: 1, duration: chatMotion.colorMs, easing: Easing.out(Easing.cubic), useNativeDriver: true}).start();
  }, [shown, moving]);
  const current = stepText(step, key => app(key as TextKey));
  const steps = plan?.steps ?? [];
  // Opened from its capsule: it grows down from the row's top edge.
  const grow = {opacity: shown, transform: [{translateY: shown.interpolate({inputRange: [0, 1], outputRange: [-12, 0]})},
    {scale: shown.interpolate({inputRange: [0, 1], outputRange: [0.96, 1]})}]};
  return <Animated.View style={[styles.column, {top}, grow]}>
    <View testID="task-expanded" style={[styles.card, steps.length > 0 && !preview && styles.cardPlan]}>
      <GlassRim radius={24}/>
      <View style={styles.heading}>
        <Text accessibilityRole="header" numberOfLines={2} style={[chatType.bodyLgMedium(containsChinese(title)), styles.title]}>{title}</Text>
        {!!plan?.explanation && <Text numberOfLines={3} style={[chatType.bodyMd(containsChinese(plan.explanation)), styles.secondary]}>{plan.explanation}</Text>}
      </View>
      {preview && <View style={styles.preview}>{preview}</View>}
      {steps.length > 0
        ? <View accessibilityLabel={steps.map(item => `${item.text}, ${t(STEP_STATE[item.status])}`).join('. ')} style={styles.plan}>
          {steps.map((item, index) => <View key={index} style={styles.planRow}>
            {item.status === 'completed' ? <ChromeIcon name="stepDone" size={16}/>
              : item.status === 'inProgress' ? <Spinner/> : <View style={styles.planSpacer}/>}
            <Text numberOfLines={1} style={[chatType.bodyMd(containsChinese(item.text)), styles.planText,
              item.status === 'inProgress' ? styles.primary : item.status === 'completed' ? styles.tertiary : styles.pending]}>{item.text}</Text>
          </View>)}
        </View>
        : <View style={styles.stepRow}>
          <ChromeIcon name={stepIcon(step)} size={16} color={chatColors.textSecondary}/>
          <Text numberOfLines={1} style={[chatType.bodyMd(containsChinese(current)), styles.secondary, styles.stepText]}>{`${current}…`}</Text>
        </View>}
    </View>
    <View style={styles.actions}>
      <Pressable testID="task-expanded-stop" accessibilityRole="button" accessibilityState={{busy: stopping, disabled: stopping}} disabled={stopping}
        onPress={onStop} style={({pressed}) => [styles.stop, (pressed || stopping) && styles.pressed]}>
        <Text style={[chatType.bodyLgMedium(language === 'zh'), styles.secondary]}>{t('stop')}</Text>
      </Pressable>
      <View style={styles.trailing}>
        <Pressable testID="task-expanded-enter" accessibilityRole="button" onPress={onEnter} style={({pressed}) => [styles.pill, pressed && styles.pressed]}>
          <Text style={[chatType.bodyLg(language === 'zh'), styles.pillText]}>{t('enterTask')}</Text>
        </Pressable>
        <Pressable testID="task-expanded-ask" accessibilityRole="button" onPress={onAsk} style={({pressed}) => [styles.pill, pressed && styles.pressed]}>
          <ChromeIcon name="reply" size={16} color={chatColors.pillText}/>
          <Text style={[chatType.bodyLg(language === 'zh'), styles.pillText]}>{t('askTaku')}</Text>
        </Pressable>
      </View>
    </View>
  </Animated.View>;
}

const STEP_STATE = {completed: 'stepCompleted', inProgress: 'stepRunning', pending: 'stepPending'} as const;

/** The card's own words (1-1 1725:2780 / 1725:2783), and how a screen reader names each plan step. */
const WORDS = {
  // 1725:2778: the short "Stop" (the chat's general "Stop this turn" made the pill twice the design's width).
  en: {stop: 'Stop', enterTask: 'Enter task', askTaku: 'Ask Taku', stepCompleted: 'done', stepRunning: 'in progress', stepPending: 'to do'},
  zh: {stop: '停止', enterTask: '进入任务', askTaku: '问 Taku', stepCompleted: '已完成', stepRunning: '进行中', stepPending: '待办'},
} as const;

/** The running step's 16 dp ring (1725:2897), turning once a second. */
function Spinner() {
  const moving = useMotionAllowed();
  const [turn] = useState(() => new Animated.Value(0));
  useEffect(() => {
    if (!moving) return;
    const loop = Animated.loop(Animated.timing(turn, {toValue: 1, duration: 1000, easing: Easing.linear, useNativeDriver: true, isInteraction: false}));
    loop.start();
    return () => loop.stop();
  }, [turn, moving]);
  return <Animated.View style={{transform: [{rotate: turn.interpolate({inputRange: [0, 1], outputRange: ['0deg', '360deg']})}]}}>
    <ChromeIcon name="stepRunning" size={16}/>
  </Animated.View>;
}

const styles = themedStyles(() => StyleSheet.create({
  column: {position: 'absolute', left: chatMetrics.side, right: chatMetrics.side, gap: 8},
  // 1725:2762: #202020 / 64 % glass, Rounded/3xl, 12 dp padding and gaps (1-2: 8 dp top and bottom).
  card: {borderRadius: 24, backgroundColor: chatColors.glass, padding: 12, gap: 12, overflow: 'hidden'},
  cardPlan: {paddingVertical: 8},
  heading: {gap: 4},
  title: {color: chatColors.textPrimary},
  preview: {height: 200, borderRadius: 16, overflow: 'hidden'},
  // 1725:2886: Content/600 under the card's own frost, Rounded/2xl, 12 dp padding, 10 dp rows.
  plan: {borderRadius: 16, backgroundColor: 'rgba(0,0,0,0.48)', padding: 12, gap: 10},
  planRow: {flexDirection: 'row', alignItems: 'center', gap: 8},
  planSpacer: {width: 16, height: 16},
  planText: {flexShrink: 1},
  stepRow: {flexDirection: 'row', alignItems: 'center', gap: 4},
  stepText: {flexShrink: 1},
  primary: {color: chatColors.textPrimary},
  secondary: {color: chatColors.textSecondary},
  tertiary: {color: chatColors.textTertiary},
  pending: {color: chatColors.placeholder},
  actions: {height: 40, flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between'},
  trailing: {flexDirection: 'row', alignItems: 'center', gap: 8},
  // 1725:2777: Surface/200 with a Surface/50 hairline, 16 × 8 dp.
  stop: {height: 40, borderRadius: 20, paddingHorizontal: 16, justifyContent: 'center', backgroundColor: 'rgba(255,255,255,0.08)',
    borderWidth: 1, borderColor: 'rgba(255,255,255,0.04)'},
  // 1725:2780: Surface/900 pills, Main/Foreground text, a 48 dp soft shadow.
  pill: {height: 40, borderRadius: 20, paddingHorizontal: 16, flexDirection: 'row', alignItems: 'center', gap: 4, backgroundColor: chatColors.pill,
    boxShadow: '0 0 48px rgba(0,0,0,0.16)'},
  pillText: {color: chatColors.pillText},
  pressed: {opacity: 0.7},
}));
