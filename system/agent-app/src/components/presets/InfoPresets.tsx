/**
 * Presets that report a state to act on (TAKU-555 03, 08, 09, 18, 19, 20 and the Feed's Today
 * card; no Figma frame for most, built on the Figma tokens): parcels, a recurring plan, a split
 * bill, meeting notes, a briefing, work to follow up and a checklist.
 */
import React, {useState, type ReactNode} from 'react';
import {Pressable, StyleSheet, View} from 'react-native';
import Svg, {Path} from 'react-native-svg';
import {accent, radii} from '../../feed/feedTokens';
import {usePalette} from '../../feed/cardTheme';
import {FeedIcon, FeedProgress} from '../../feed/feedVisual';
import {useBoundProp} from '@json-render/react-native';
import {checkedChoices, type BillSplitData, type BriefingData, type ChecklistData, type MeetingNotesData, type ParcelData, type RecurringPlanData, type TaskFollowupData} from '../../model/presets';
import {ActionRow, Chip, Label, PresetFrame, PresetImage, PresetShell, mediaSource, usePresetWords} from './parts';

type Props<D> = {text?: string; data: D; children?: ReactNode};
const join = (...parts: (string | undefined)[]) => parts.filter(Boolean).join(' · ');

function Header({icon, title, subtitle, trailing}: {icon?: ReactNode; title: string; subtitle?: string; trailing?: ReactNode}) {
  return <View style={styles.header}>
    {icon}
    <View style={styles.flex}>
      <Label text={title} variant="body-lg-medium" lines={2}/>
      {subtitle ? <Label text={subtitle} variant="body-sm" tone="tertiary" lines={2}/> : null}
    </View>
    {trailing}
  </View>;
}

function Badge({text, tone = 'info'}: {text: string; tone?: 'info' | 'alert' | 'waiting' | 'done'}) {
  const color = {info: '#3B82F6', alert: '#EF4444', waiting: accent.brand, done: accent.green}[tone];
  return <View style={[styles.badge, {backgroundColor: color}]}><Label text={text} variant="body-sm-medium" tone="inverse" lines={1}/></View>;
}

function Check({done}: {done: boolean}) {
  const colors = usePalette();
  return <View style={[styles.check, {borderColor: done ? colors.ink : colors.outline, backgroundColor: done ? colors.ink : 'transparent'}]}>
    {done ? <Svg width={12} height={12} viewBox="0 0 12 12"><Path d="M2.5 6.2l2.3 2.3 4.7-5" stroke={colors.onInk} strokeWidth={1.6} fill="none" strokeLinecap="round" strokeLinejoin="round"/></Svg> : null}
  </View>;
}

/** A pickup code stays masked until tapped (TAKU-555 03: codes were shown in full). */
function Code({code}: {code: string}) {
  const [shown, setShown] = useState(false);
  const masked = code.length > 2 ? code.slice(0, Math.ceil(code.length / 2)) + '•'.repeat(code.length - Math.ceil(code.length / 2)) : '••';
  return <Pressable accessibilityRole="button" accessibilityLabel={shown ? code : masked} onPress={() => setShown(!shown)} hitSlop={8}>
    <Label text={shown ? code : masked} variant="heading-lg" lines={1}/>
  </Pressable>;
}

export function ParcelPreset({text, data, children}: Props<ParcelData>) {
  const colors = usePalette();
  return <PresetShell text={text}><PresetFrame>
    <Header title={data.title} subtitle={data.subtitle}/>
    <View style={styles.rows}>
      {data.items.map(item => <View key={item.id} style={[styles.row, {backgroundColor: colors.subtle}]}>
        <PresetImage src={item.icon} label={item.carrier ?? item.name} width={40} height={40} radius={radii.lg} fallback={item.carrier ?? item.name}/>
        <View style={styles.flex}>
          <Label text={item.name} variant="body-md-medium" lines={1} style={item.picked ? styles.struck : null}/>
          <Code code={item.code}/>
          <View style={styles.inline}><FeedIcon name="locate" tone="tertiary"/><Label text={join(item.carrier, item.station)} variant="body-sm" tone="tertiary" lines={1} style={styles.flex}/></View>
        </View>
        <View style={styles.end}>
          {item.deadline ? <Badge text={item.deadline} tone={item.urgent ? 'waiting' : 'info'}/> : null}
          <Check done={!!item.picked}/>
        </View>
      </View>)}
    </View>
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

export function RecurringPlanPreset({text, data, children}: Props<RecurringPlanData>) {
  const colors = usePalette();
  return <PresetShell text={text}><PresetFrame>
    <Header icon={<PresetImage src={data.icon} label={data.merchant} width={40} height={40} radius={radii.lg} fallback={data.merchant}/>}
      title={data.merchant} subtitle={join(data.label, data.schedule)} trailing={data.changed ? <Chip text={data.changed}/> : undefined}/>
    <View style={[styles.row, {backgroundColor: colors.subtle}]}>
      <PresetImage src={data.item.image} label={data.item.name} width={48} height={48} radius={radii.lg} fallback={data.item.name}/>
      <View style={styles.flex}>
        <Label text={data.item.name} variant="body-md-medium" lines={1}/>
        {data.item.note ? <Label text={data.item.note} variant="body-sm" tone="tertiary" lines={2}/> : null}
      </View>
    </View>
    {data.today ? <View style={[styles.panel, {backgroundColor: colors.inset}]}>
      <Label text={data.today.status} variant="heading-lg" lines={1}/>
      {data.today.note ? <Label text={data.today.note} variant="body-sm" tone="tertiary" lines={2}/> : null}
    </View> : null}
    {data.last || data.next ? <View style={styles.pair}>
      {data.last ? <View style={[styles.tile, {backgroundColor: colors.subtle}]}><FeedIcon name="history" tone="tertiary"/><Label text={data.last} variant="body-sm" tone="secondary" lines={2}/></View> : null}
      {data.next ? <View style={[styles.tile, {backgroundColor: colors.subtle}]}><FeedIcon name="calendar" tone="tertiary"/><Label text={data.next} variant="body-sm" tone="secondary" lines={2}/></View> : null}
    </View> : null}
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

export function BillSplitPreset({text, data, children}: Props<BillSplitData>) {
  const colors = usePalette(), words = usePresetWords();
  return <PresetShell text={text}><PresetFrame>
    <Header title={data.title} subtitle={data.meta} trailing={data.budget ? <Chip text={data.budget}/> : undefined}/>
    {data.members?.length ? <View style={styles.members}>
      {data.members.map((member, i) => <View key={`${member.name}-${i}`} style={styles.member}>
        <PresetImage src={member.avatar} label={member.name} width={36} height={36} radius={18} fallback={member.name}/>
        <Label text={member.name} variant="body-sm" tone="secondary" lines={1}/>
      </View>)}
    </View> : null}
    {data.costs?.length ? <View style={styles.pair}>
      {data.costs.map((cost, i) => <View key={`${cost.label}-${i}`} style={[styles.tile, {backgroundColor: colors.subtle}]}>
        <Label text={cost.label} variant="body-sm" tone="tertiary" lines={1}/>
        <Label text={cost.amount} variant="heading-lg" lines={1}/>
        {cost.rule ? <Label text={cost.rule} variant="body-sm" tone="tertiary" lines={2}/> : null}
      </View>)}
    </View> : null}
    <View style={styles.between}><Label text={words.total} tone="tertiary"/><Label text={data.total} variant="heading-xl" lines={1}/></View>
    <View style={styles.rows}>
      {data.shares.map(share => <View key={share.id} style={styles.share}>
        <View style={styles.flex}>
          <Label text={share.name} variant="body-md-medium" lines={1}/>
          {share.note ? <Label text={share.note} variant="body-sm" tone="tertiary" lines={1}/> : null}
        </View>
        <Label text={share.amount} variant="body-lg-medium" lines={1}/>
        <Check done={!!share.paid}/>
      </View>)}
    </View>
    {data.summary ? <View style={[styles.panel, {backgroundColor: colors.inset}]}><Label text={data.summary} tone="secondary" lines={2}/></View> : null}
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

export function MeetingNotesPreset({text, data, children}: Props<MeetingNotesData>) {
  const colors = usePalette(), words = usePresetWords();
  if (data.state === 'recording') return <PresetShell text={text}><PresetFrame>
    <View style={styles.inline}><View style={styles.recording}/><Label text={data.title} variant="body-md-medium" tone="secondary" lines={1} style={styles.flex}/></View>
    {data.elapsed ? <Label text={data.elapsed} variant="heading-2xl" lines={1}/> : null}
    {data.meta ? <Label text={data.meta} variant="body-sm" tone="tertiary" lines={2}/> : null}
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
  return <PresetShell text={text}><PresetFrame>
    <Header icon={<View style={[styles.glyph, {backgroundColor: colors.inset}]}><FeedIcon name="checklist" tone="secondary"/></View>} title={data.title} subtitle={data.meta}/>
    {data.decisions?.length ? <View style={styles.section}>
      <View style={styles.inline}><FeedIcon name="lightbulb" tone="green"/><Label text={words.decisions} variant="body-sm-medium" tone="secondary"/></View>
      {data.decisions.map((decision, i) => <Label key={i} text={`• ${decision}`} tone="secondary" lines={3}/>)}
    </View> : null}
    {data.todos?.length ? <View style={styles.section}>
      <View style={styles.inline}><FeedIcon name="check_circle" tone="link"/><Label text={words.todos} variant="body-sm-medium" tone="secondary"/></View>
      {data.todos.map(todo => <View key={todo.id} style={styles.share}>
        <Check done={!!todo.done}/>
        <View style={styles.flex}>
          <Label text={todo.text} variant="body-md" lines={2}/>
          {todo.assignee || todo.status || todo.at ? <Label text={join(todo.assignee, todo.status, todo.at)} variant="body-sm" tone="tertiary" lines={1}/> : null}
        </View>
      </View>)}
    </View> : null}
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

export function BriefingPreset({text, data, children}: Props<BriefingData>) {
  const colors = usePalette();
  return <PresetShell text={text}><PresetFrame>
    <Header title={data.title} subtitle={data.schedule} trailing={data.status ? <Chip text={data.status}/> : undefined}/>
    {data.sources?.length ? <View style={styles.pair}>
      {data.sources.map((source, i) => <View key={`${source.name}-${i}`} style={[styles.source, {backgroundColor: colors.subtle}]}>
        <PresetImage src={source.icon} label={source.name} width={28} height={28} radius={radii.lg} fallback={source.name}/>
        <View style={styles.flex}>
          <Label text={source.name} variant="body-sm-medium" lines={1}/>
          {source.note ? <Label text={source.note} variant="body-sm" tone="tertiary" lines={1}/> : null}
        </View>
      </View>)}
    </View> : null}
    <View style={styles.rows}>
      {data.items.map(item => <View key={item.id} style={styles.share}>
        {item.image ? <PresetImage src={mediaSource(item.image)} label={item.title} width={56} height={56} radius={radii.lg}/> : null}
        <View style={styles.flex}>
          <Label text={item.title} variant="body-md-medium" lines={2}/>
          {item.time || item.source ? <Label text={join(item.time, item.source)} variant="body-sm" tone="tertiary" lines={1}/> : null}
        </View>
      </View>)}
    </View>
    {data.history?.length ? <View style={styles.tags}>{data.history.map(day => <Chip key={day} text={day}/>)}</View> : null}
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

export function TaskFollowupPreset({text, data, children}: Props<TaskFollowupData>) {
  const colors = usePalette();
  return <PresetShell text={text}><PresetFrame>
    <Header title={data.title} subtitle={data.subtitle} trailing={data.total ? <Chip text={data.total}/> : undefined}/>
    {data.groups.map((group, i) => <View key={`${group.label}-${i}`} style={styles.section}>
      <View style={styles.inline}><Badge text={String(group.tasks.length)} tone={group.tone ?? 'info'}/><Label text={group.label} variant="body-sm-medium" tone="secondary"/></View>
      {group.tasks.map(task => <View key={task.id} style={[styles.row, {backgroundColor: colors.subtle}]}>
        <PresetImage src={task.icon} label={task.app ?? task.title} width={28} height={28} radius={radii.base} fallback={task.app ?? task.title}/>
        <View style={styles.flex}>
          <Label text={task.title} variant="body-md-medium" lines={2}/>
          {task.ref || task.app ? <Label text={join(task.ref, task.app)} variant="body-sm" tone="tertiary" lines={1}/> : null}
        </View>
        <View style={styles.end}>
          {task.assignee ? <Chip text={task.assignee}/> : null}
          {task.due ? <Label text={task.due} variant="body-sm" tone={task.overdue ? 'brand' : 'tertiary'} lines={1}/> : null}
        </View>
      </View>)}
    </View>)}
    {data.notice ? <View style={[styles.panel, {backgroundColor: 'rgba(239,68,68,0.12)'}]}>
      <Label text={data.notice.app} variant="body-sm-medium" lines={1}/><Label text={data.notice.text} variant="body-sm" tone="secondary" lines={2}/>
    </View> : null}
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

/** The Feed's Today card (1:1901): a title with its done count, rows with checkboxes and a progress bar. */
/**
 * Rows tick and untick on the card. The ticked set is the card's choices selection, so it is kept
 * with the card, read and set by agents through card-view, and sent with the card's actions.
 */
export function ChecklistPreset({text, data, selection, binding, children}: Props<ChecklistData> & {selection?: string[] | null; binding?: string}) {
  const [bound, setBound] = useBoundProp<string[] | null | undefined>(selection, binding);
  const ticked = new Set(Array.isArray(bound) ? bound : checkedChoices('checklist', data) ?? []);
  const done = data.items.filter(item => ticked.has(item.id)).length;
  const toggle = (id: string) => setBound(data.items.map(item => item.id).filter(other => other === id ? !ticked.has(id) : ticked.has(other)));
  return <PresetShell text={text}><PresetFrame>
    <View style={styles.between}>
      <Label text={data.title} variant="body-lg-medium" lines={1} style={styles.flex}/>
      <Label text={`${done}/${data.items.length}`} variant="heading-lg" tone="secondary"/>
    </View>
    <View style={styles.rows}>
      {data.items.map(item => {
        const on = ticked.has(item.id);
        return <Pressable key={item.id} accessibilityRole="checkbox" accessibilityState={{checked: on, disabled: !binding}} accessibilityLabel={item.text}
          disabled={!binding} onPress={() => toggle(item.id)} style={styles.share}>
          <Label text={item.text} tone={on ? 'tertiary' : 'primary'} lines={2} style={[styles.flex, on ? styles.struck : null]}/>
          <Check done={on}/>
        </Pressable>;
      })}
    </View>
    {data.items.length ? <FeedProgress value={done / data.items.length} tone="green"/> : null}
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

const styles = StyleSheet.create({
  flex: {flex: 1, minWidth: 0},
  header: {flexDirection: 'row', alignItems: 'center', gap: 12},
  inline: {flexDirection: 'row', alignItems: 'center', gap: 6},
  between: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', gap: 8},
  rows: {gap: 6},
  row: {flexDirection: 'row', alignItems: 'center', gap: 12, padding: 8, borderRadius: radii.xl},
  share: {flexDirection: 'row', alignItems: 'center', gap: 12, paddingVertical: 4},
  end: {alignItems: 'flex-end', gap: 6, flexShrink: 0},
  badge: {paddingHorizontal: 6, paddingVertical: 1, borderRadius: radii.full, minWidth: 20, alignItems: 'center'},
  check: {width: 20, height: 20, borderRadius: 5, borderWidth: 1.667, alignItems: 'center', justifyContent: 'center'},
  struck: {textDecorationLine: 'line-through'},
  panel: {padding: 12, borderRadius: radii.xl, gap: 4},
  pair: {flexDirection: 'row', flexWrap: 'wrap', gap: 8},
  tile: {flexGrow: 1, flexBasis: '45%', minWidth: 0, padding: 10, borderRadius: radii.xl, gap: 4},
  source: {flexGrow: 1, flexBasis: '45%', minWidth: 0, flexDirection: 'row', alignItems: 'center', gap: 8, padding: 8, borderRadius: radii.xl},
  members: {flexDirection: 'row', flexWrap: 'wrap', gap: 12},
  member: {alignItems: 'center', gap: 2, minWidth: 48},
  section: {gap: 6},
  glyph: {width: 40, height: 40, borderRadius: radii.lg, alignItems: 'center', justifyContent: 'center'},
  recording: {width: 8, height: 8, borderRadius: 4, backgroundColor: '#EF4444'},
  tags: {flexDirection: 'row', flexWrap: 'wrap', gap: 4},
});
