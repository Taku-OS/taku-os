import React, {useCallback, useEffect, useRef, useState} from 'react';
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

// While a View is in progress (a figurine waiting for install approval) the card asks again this often.
const OPENING_POLL_MS = 1500;

/**
 * The card's app: 'missing' once it is gone for good, 'unreadable' while it cannot be read right
 * now (the gateway reconnecting, a figurine APK that does not parse yet, a menu app whose
 * certificate cannot be read yet), which the next View, return to the chat or remount reads again.
 */
type CardApp = LocalAppInfo | 'missing' | 'unreadable';
const readCardApp = (receipt: LocalAppReceipt): Promise<CardApp> =>
  readLocalApp(receipt).then(app => app ?? 'missing', () => 'unreadable');

/** The app an app kit receipt names: its title, picture and the button that opens it. */
export function LocalAppCard({app: receipt, language}: {app: LocalAppReceipt; language: Language}) {
  const t = chatText(language), text = copy[receipt.kind];
  const [app, setApp] = useState<CardApp>();
  const [coverFailed, setCoverFailed] = useState(false);
  const [launchState, setLaunchState] = useState<'idle' | 'opening' | 'failed'>('idle');
  const opening = useRef(false);
  const {kind, packageName} = receipt;
  const info = typeof app === 'object' ? app : undefined;

  // Only the latest read may show: an earlier one that answers late would bring back a state already gone.
  const latestRead = useRef(0);
  const dropReads = useCallback(() => {latestRead.current++;}, []);
  const refresh = useCallback(async () => {
    const read = ++latestRead.current;
    const value = await readCardApp({kind, packageName});
    if (read === latestRead.current) setApp(value);
  }, [kind, packageName]);

  // The chat stays mounted in the background, where the island's View can start or finish, so
  // coming back to it reads the app again.
  useEffect(() => {
    void refresh();
    const lifecycle = AppState.addEventListener('change', state => {if (state === 'active') void refresh();});
    return () => {
      dropReads();
      lifecycle.remove();
    };
  }, [dropReads, refresh]);

  useEffect(() => {
    if (!info?.opening) return;
    const poll = setTimeout(() => void refresh(), OPENING_POLL_MS);
    return () => clearTimeout(poll);
  }, [info, refresh]);

  async function open() {
    if (opening.current) return;
    opening.current = true;
    setLaunchState('opening');
    const launched = await openLocalApp(receipt).catch(() => false);
    // The app may now be opening, readable again, or gone (a figurine nobody installed goes after a day).
    await refresh();
    opening.current = false;
    setLaunchState(launched ? 'idle' : 'failed');
  }

  if (app === undefined) return null;
  const label = <TakuText variant="label/14" color="secondary">{t(text.label)}</TakuText>;
  if (app === 'missing') return <View style={styles.card} testID="local-app-unavailable">
    {label}
    <TakuText variant="body/16-24" color="secondary">{t('localAppUnavailable')}</TakuText>
  </View>;
  const busy = launchState === 'opening' || !!info?.opening;
  return <View style={styles.card} testID={`${kind}-app-card`}>
    <View style={styles.body}>
      <View style={styles.copy}>
        {label}
        {!!info?.title && <TakuText variant="title/24-compact">{info.title}</TakuText>}
        {text.description && <TakuText variant="body/16-24" color="secondary">{t(text.description)}</TakuText>}
      </View>
      {!!info?.coverUri && !coverFailed && <Image source={{uri: info.coverUri}} style={styles.cover}
        onError={() => setCoverFailed(true)} accessible={false}/>}
    </View>
    <Button label={t(text.open)} onPress={open} disabled={busy} size="comfortable" style={styles.open}/>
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
  open: {alignSelf: 'flex-end'},
}));
