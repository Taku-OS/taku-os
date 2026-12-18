import React, {useEffect, useRef, useState} from 'react';
import {Image, StyleSheet, View} from 'react-native';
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
 * certificate cannot be read yet), which the next View or a remount reads again.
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

  useEffect(() => {
    let current = true;
    void readCardApp({kind, packageName}).then(value => {if (current) setApp(value);});
    return () => {current = false;};
  }, [kind, packageName]);

  useEffect(() => {
    if (!info?.opening) return;
    let current = true;
    const poll = setTimeout(() => void readCardApp({kind, packageName}).then(value => {if (current) setApp(value);}), OPENING_POLL_MS);
    return () => {current = false; clearTimeout(poll);};
  }, [info, kind, packageName]);

  async function open() {
    if (opening.current) return;
    opening.current = true;
    setLaunchState('opening');
    const launched = await openLocalApp(receipt).catch(() => false);
    // The app may now be opening, readable again, or gone (a figurine nobody installed goes after a day).
    setApp(await readCardApp(receipt));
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
