import React, {useCallback, useEffect, useReducer, useRef, useState} from 'react';
import {AppState, Image, StyleSheet, View} from 'react-native';
import {Button, TakuText, radius, space} from '../design-system';
import type {Language} from '../i18n';
import type {LocalAppKind, LocalAppReceipt} from '../model/localAppReply';
import {openLocalApp, readLocalApp, type LocalAppInfo} from '../native/agent';
import {chatText, type ChatTextKey} from './chatText';
import {chatColors, themedStyles} from './chatTheme';

const copy: Record<LocalAppKind, {label: ChatTextKey; description?: ChatTextKey; open: ChatTextKey; openFailed: ChatTextKey}> = {
  menu: {label: 'menuApp', description: 'menuAppDescription', open: 'openMenuApp', openFailed: 'menuAppOpenFailed'},
  figurine: {label: 'figurineApp', open: 'viewFigurineApp', openFailed: 'figurineAppOpenFailed'},
};

// While a View is in progress (a figurine waiting for install approval) the card reads the app
// again after 1.5 s; each read that fails in a row doubles that, up to 12 s, and the fifth stops it.
const POLL_MS = 1500;
const MAX_POLL_MS = 12_000;
const MAX_FAILURES = 5;

/**
 * What the card knows of its app. [info] is the latest app read, and only an app read once can be
 * opened; a read that fails for now (the gateway reconnecting, a figurine APK that does not parse
 * yet, a menu app whose certificate cannot be read yet) keeps it and counts in [failures]. Without
 * [info] such a read leaves the app unconfirmed: the card offers another read instead. [missing]:
 * the app is gone for good, which no later read changes and which wins over [info]. [pendingOpen]: a
 * View was accepted and no read has told since whether it is still in progress. [reading]: the latest
 * read has not answered yet. [reads]: how many reads have answered, whatever they said, so every
 * answer is a change of state even when a read starts and fails before the card renders again,
 * leaving all else as it was.
 */
interface CardState {
  info?: LocalAppInfo; missing: boolean; pendingOpen: boolean; failures: number; reading: boolean; reads: number;
}
type CardEvent = {type: 'reading'; fresh: boolean} | {type: 'read'; info: LocalAppInfo} | {type: 'missing'} |
  {type: 'unreadable'} | {type: 'opened'};

function cardReducer(state: CardState, event: CardEvent): CardState {
  if (state.missing) return state;
  switch (event.type) {
    // A fresh read (the chat back in the foreground) counts its failures from the start again.
    case 'reading': return {...state, reading: true, failures: event.fresh ? 0 : state.failures};
    case 'read': return {info: event.info, missing: false, pendingOpen: false, failures: 0, reading: false, reads: state.reads + 1};
    case 'missing': return {...state, missing: true, pendingOpen: false, reading: false, reads: state.reads + 1};
    case 'unreadable': return {...state, failures: state.failures + 1, reading: false, reads: state.reads + 1};
    // A fresh View waits for its own result, however many reads failed before it.
    case 'opened': return {...state, pendingOpen: true, failures: 0};
  }
}

const readEvent = (receipt: LocalAppReceipt): Promise<CardEvent> => readLocalApp(receipt).then(
  (info): CardEvent => info ? {type: 'read', info} : {type: 'missing'},
  (): CardEvent => ({type: 'unreadable'}));

/** The app an app kit receipt names: its title, picture and the button that opens it, once a read has found it. */
export function LocalAppCard({app: receipt, language}: {app: LocalAppReceipt; language: Language}) {
  const t = chatText(language), text = copy[receipt.kind];
  const [{info, missing, pendingOpen, failures, reading, reads}, dispatch] =
    useReducer(cardReducer, {missing: false, pendingOpen: false, failures: 0, reading: false, reads: 0});
  const [coverFailed, setCoverFailed] = useState(false);
  const [launchState, setLaunchState] = useState<'idle' | 'opening' | 'failed'>('idle');
  const opening = useRef(false);
  const mounted = useRef(false);
  const {kind, packageName} = receipt;

  // Only the latest read may show: an earlier one that answers late would bring back a state already gone.
  // Every read first cancels the poll still due, at once, so no poll can start a read that would
  // replace it; and none is scheduled again until it answers.
  const latestRead = useRef(0);
  const poll = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const dropReads = useCallback(() => {latestRead.current++;}, []);
  const refresh = useCallback(async ({fresh = false} = {}) => {
    clearTimeout(poll.current);
    const read = ++latestRead.current;
    dispatch({type: 'reading', fresh});
    const event = await readEvent({kind, packageName});
    if (read === latestRead.current) dispatch(event);
  }, [kind, packageName]);

  useEffect(() => {
    mounted.current = true;
    void refresh();
    return () => {
      mounted.current = false;
      dropReads();
    };
  }, [dropReads, refresh]);

  // The chat stays mounted in the background, where the island's View can start or finish, so
  // coming back to it reads the app again, as a fresh start: failures from before do not count.
  useEffect(() => {
    if (missing) return;
    const lifecycle = AppState.addEventListener('change', state => {if (state === 'active') void refresh({fresh: true});});
    return () => lifecycle.remove();
  }, [missing, refresh]);

  // Every answer schedules the next read afresh, keyed on [reads]: a read on return that fails before
  // the next render leaves [failures] and [info] as they were, and must still bring back the retry it
  // cancelled. Rescheduling replaces the timer, so neither a View, a return nor a retry leaves an old one.
  const waiting = !missing && failures < MAX_FAILURES && (pendingOpen || !!info?.opening);
  useEffect(() => {
    if (!waiting || reading) return;
    const due = poll.current = setTimeout(() => void refresh(), Math.min(POLL_MS * 2 ** failures, MAX_POLL_MS));
    return () => clearTimeout(due);
  }, [waiting, reading, reads, failures, pendingOpen, refresh]);

  async function open() {
    if (opening.current) return;
    opening.current = true;
    setLaunchState('opening');
    const launched = await openLocalApp(receipt).catch(() => false);
    opening.current = false;
    // A card that left the chat starts nothing more.
    if (!mounted.current) return;
    if (launched) dispatch({type: 'opened'});
    setLaunchState(launched ? 'idle' : 'failed');
    // The app may now be opening, readable again, or gone (a figurine nobody installed goes after a day).
    await refresh();
  }

  if (reads === 0) return null;
  const label = <TakuText variant="label/14" color="secondary">{t(text.label)}</TakuText>;
  if (missing) return <View style={styles.card} testID="local-app-unavailable">
    {label}
    <TakuText variant="body/16-24" color="secondary">{t('localAppUnavailable')}</TakuText>
  </View>;
  if (!info) return <View style={styles.card} testID="local-app-unreadable">
    {label}
    <TakuText variant="body/16-24" color="secondary" accessibilityLiveRegion="polite">{t('localAppUnreadable')}</TakuText>
    <Button label={t('retry')} onPress={() => void refresh({fresh: true})} disabled={reading} hierarchy="secondary" size="comfortable" style={styles.action}/>
  </View>;
  return <View style={styles.card} testID={`${kind}-app-card`}>
    <View style={styles.body}>
      <View style={styles.copy}>
        {label}
        {!!info.title && <TakuText variant="title/24-compact">{info.title}</TakuText>}
        {text.description && <TakuText variant="body/16-24" color="secondary">{t(text.description)}</TakuText>}
      </View>
      {!!info.coverUri && !coverFailed && <Image source={{uri: info.coverUri}} style={styles.cover}
        onError={() => setCoverFailed(true)} accessible={false}/>}
    </View>
    <Button label={t(text.open)} onPress={open} disabled={launchState === 'opening' || waiting} size="comfortable" style={styles.action}/>
    {launchState === 'failed' && <TakuText variant="body/14" color="destructive" accessibilityLiveRegion="polite">{t(text.openFailed)}</TakuText>}
  </View>;
}

// The card sits on the chat's raised surface; its type, button, spacing and radii are the design system's.
const styles = themedStyles(() => StyleSheet.create({
  card: {maxWidth: 380, backgroundColor: chatColors.surfaceRaised, borderColor: chatColors.hairline,
    borderWidth: StyleSheet.hairlineWidth, borderRadius: radius.compactCards, padding: space.regular, gap: space.small},
  body: {flexDirection: 'row', gap: space.regular, alignItems: 'center'},
  copy: {flex: 1, gap: space.compact},
  cover: {width: 88, height: 88, borderRadius: radius.mediumElements},
  action: {alignSelf: 'flex-end'},
}));
