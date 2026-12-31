/**
 * `TakuMyProjectsCard` root: the My projects card at the top of Taku Home's Feed (Direction A).
 * The native shell draws the glass card and its 12 dp padding; this body reports its height.
 * One action only, Open Panel, which slides Home to the My projects page.
 */
import React, {useCallback, useMemo} from 'react';
import {StyleSheet, Text, View} from 'react-native';
import {ProjectsMark, ProviderTile} from './icons';
import {openMyProjects, reportFeedCardHeight} from './native.ts';
import {ago, attentionAction, attentionLine, feedHeadline, feedRows, groupSessions, isSettled, plural} from './presentation.ts';
import {useNow} from './SessionCards';
import {steward, useProjectsOverview} from './store.ts';
import {Dot, PillButton, ink, type, ui} from './ui';
import {followingSystem, stewardStyles} from './palette.ts';

export default followingSystem(FeedEntryCard);

function FeedEntryCard() {
  const state = useProjectsOverview();
  const now = useNow();
  const sessions = useMemo(() => steward.scopedSessions(state), [state]);
  const groups = groupSessions(sessions.filter(s => !isSettled(s)));
  const onLayout = useCallback((height: number) => reportFeedCardHeight(Math.ceil(height)), []);
  const open = () => { openMyProjects(); };
  const online = state.computers.filter(c => state.live[c.computerId]?.online);
  const checked = state.computers.some(c => state.live[c.computerId]?.checkedAt);
  const latest = Math.max(0, ...sessions.map(s => s.session.updatedAt), ...state.computers.map(c => state.live[c.computerId]?.syncedAt ?? 0));
  const rows = feedRows(groups);
  let title: string, body: string[] = [];
  if (!checked) {
    title = 'Checking your environments…';
  } else if (!online.length) {
    title = state.computers.length === 1 ? `${state.computers[0].name} is offline` : 'Your environments are offline';
  } else {
    title = feedHeadline(groups);
    body = rows.filter(({session}) => session.status === 'needs_you').map(attentionLine);
  }
  return <View collapsable={false} style={styles.root} onLayout={e => onLayout(e.nativeEvent.layout.height)}>
    <View style={[ui.row, {gap: 8}]}>
      <ProjectsMark size={18}/>
      <Text style={[type(13.5, 'regular', ink.secondary, 1.3), {flex: 1}]}>My projects</Text>
      {state.computers.length && latest ? <Text style={type(13.5, 'regular', ink.secondary, 1.3)}>{ago(latest, now)}</Text> : null}
    </View>
    <Text style={[type(24, 'display', ink.primary, 1.12), styles.title]}>{title}</Text>
    {body.map(line => <Text key={line} style={[type(15.5, 'regular', ink.secondary, 1.5), styles.body]}>{line}</Text>)}
    {rows.length ? <View style={{marginTop: 14}}>
      {rows.map((scoped, index) => {
        const {session, mark} = scoped;
        const failed = session.status === 'failed';
        const label = (failed ? mark?.customTitle : session.project) || session.title;
        return <View key={`${scoped.computerId}/${session.id}`} style={[styles.who, index > 0 && styles.divider]}>
          <ProviderTile provider={session.provider} size={24}/>
          <Text numberOfLines={1} style={[type(15, 'medium', ink.primary, 1.3), {flexShrink: 1}]}>{label}</Text>
          <Text numberOfLines={1} style={[type(13, 'regular', ink.tertiary, 1.3), {flexShrink: 1}]}>{scoped.computerName}</Text>
          <View style={{flex: 1}}/>
          <View style={[ui.row, {gap: 6}]}>
            <View style={[styles.halo, failed && styles.failedHalo]}><Dot color={failed ? ink.del : ink.orange} size={7}/></View>
            <Text style={type(13.5, 'regular', failed ? ink.del : ink.orangeInk, 1.3)}>{attentionAction(session)}</Text>
          </View>
        </View>;
      })}
    </View> : null}
    {state.computers.length && online.length ? <View style={[styles.sum, rows.length ? styles.divider : null]}>
      {groups.running.length ? <View style={[ui.row, {gap: 6}]}><Dot color={ink.run}/><Text style={type(13.5, 'regular', ink.secondary, 1.3)}>{`${groups.running.length} running`}</Text></View> : null}
      {groups.review.length ? <View style={[ui.row, {gap: 6}]}><Dot color={ink.ok}/><Text style={type(13.5, 'regular', ink.secondary, 1.3)}>{`${groups.review.length} ready to review`}</Text></View> : null}
      <View style={{flex: 1}}/>
      <Text style={type(13.5, 'regular', ink.secondary, 1.3)}>{plural(state.computers.length, 'environment')}</Text>
    </View> : null}
    <PillButton label="Open Panel" trailing="arrowUpRight" size="lg" onPress={open} style={{marginTop: 16}}/>
  </View>;
}

const styles = stewardStyles(() => StyleSheet.create({
  root: {backgroundColor: 'transparent', alignSelf: 'stretch', paddingHorizontal: 4, paddingTop: 2, paddingBottom: 4},
  title: {marginTop: 12, marginBottom: 8, marginHorizontal: 2},
  body: {marginHorizontal: 2},
  who: {flexDirection: 'row', alignItems: 'center', gap: 10, minHeight: 46, paddingHorizontal: 2},
  divider: {borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: ink.divider},
  halo: {width: 14, height: 14, borderRadius: 7, backgroundColor: 'rgba(255,90,31,0.16)', alignItems: 'center', justifyContent: 'center'},
  failedHalo: {backgroundColor: 'rgba(209,59,44,0.14)'},
  sum: {flexDirection: 'row', alignItems: 'center', gap: 14, marginTop: 6, paddingTop: 12, paddingHorizontal: 2},
}));
