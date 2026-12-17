import React, {useEffect, useRef, useState} from 'react';
import {Image, Pressable, StyleSheet, Text, View} from 'react-native';
import type {Language} from '../i18n';
import type {LocalAppKind, LocalAppReceipt} from '../model/localAppReply';
import {openLocalApp, readLocalApp, type LocalAppInfo} from '../native/agent';
import {containsChinese} from '../theme';
import {chatText, type ChatTextKey} from './chatText';
import {chatColors, chatType, themedStyles} from './chatTheme';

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
  const t = chatText(language), chinese = language === 'zh', text = copy[receipt.kind];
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
  const label = <Text style={[chatType.bodySmMedium(chinese), styles.secondary]}>{t(text.label)}</Text>;
  if (app === 'missing') return <View style={styles.card} testID="local-app-unavailable">
    {label}
    <Text style={[chatType.bodyMd(chinese), styles.secondary]}>{t('localAppUnavailable')}</Text>
  </View>;
  const busy = launchState === 'opening' || !!info?.opening;
  return <View style={styles.card} testID={`${kind}-app-card`}>
    <View style={styles.body}>
      <View style={styles.copy}>
        {label}
        {!!info?.title && <Text style={chatType.headingXl(containsChinese(info.title))}>{info.title}</Text>}
        {text.description && <Text style={[chatType.bodyMd(chinese), styles.secondary]}>{t(text.description)}</Text>}
      </View>
      {!!info?.coverUri && !coverFailed && <Image source={{uri: info.coverUri}} style={styles.cover}
        onError={() => setCoverFailed(true)} accessible={false}/>}
    </View>
    <Pressable accessibilityRole="button" accessibilityState={{busy, disabled: busy}} disabled={busy} onPress={open}
      testID={`open-${kind}-app`} style={({pressed}) => [styles.open, (pressed || busy) && styles.pressed]}>
      <Text style={[chatType.bodyMdMedium(chinese), styles.openText]}>{t(text.open)}</Text>
    </Pressable>
    {launchState === 'failed' && <Text accessibilityLiveRegion="polite" style={[chatType.bodySm(chinese), styles.error]}>{t(text.openFailed)}</Text>}
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  card: {maxWidth: 380, backgroundColor: chatColors.surfaceRaised, borderColor: chatColors.hairline,
    borderWidth: StyleSheet.hairlineWidth, borderRadius: 16, padding: 12, gap: 8},
  body: {flexDirection: 'row', gap: 12, alignItems: 'center'},
  copy: {flex: 1, gap: 6},
  secondary: {color: chatColors.textSecondary},
  cover: {width: 88, height: 88, borderRadius: 10},
  open: {alignSelf: 'flex-end', minHeight: 48, justifyContent: 'center', paddingHorizontal: 16,
    borderRadius: 24, backgroundColor: chatColors.stopFill},
  openText: {color: chatColors.stopGlyph},
  pressed: {opacity: 0.72},
  error: {color: chatColors.textError},
}));
