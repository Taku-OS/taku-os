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

const readOrNull = (receipt: LocalAppReceipt) => readLocalApp(receipt).catch(() => null);

/** The app an app kit receipt names: its title, picture and the button that opens it. */
export function LocalAppCard({app: receipt, language}: {app: LocalAppReceipt; language: Language}) {
  const t = chatText(language), chinese = language === 'zh', text = copy[receipt.kind];
  const [app, setApp] = useState<LocalAppInfo | null>();
  const [coverFailed, setCoverFailed] = useState(false);
  const [launchState, setLaunchState] = useState<'idle' | 'opening' | 'failed'>('idle');
  const opening = useRef(false);
  const {kind, packageName} = receipt;

  useEffect(() => {
    let current = true;
    void readOrNull({kind, packageName}).then(value => {if (current) setApp(value);});
    return () => {current = false;};
  }, [kind, packageName]);

  async function open() {
    if (opening.current) return;
    opening.current = true;
    setLaunchState('opening');
    const launched = await openLocalApp(receipt).catch(() => false);
    // A failure may mean the app is gone (a figurine nobody installed is swept after a day).
    if (!launched) setApp(await readOrNull(receipt));
    opening.current = false;
    setLaunchState(launched ? 'idle' : 'failed');
  }

  if (app === undefined) return null;
  const label = <Text style={[chatType.bodySmMedium(chinese), styles.secondary]}>{t(text.label)}</Text>;
  if (!app) return <View style={styles.card} testID="local-app-unavailable">
    {label}
    <Text style={[chatType.bodyMd(chinese), styles.secondary]}>{t('localAppUnavailable')}</Text>
  </View>;
  const busy = launchState === 'opening';
  return <View style={styles.card} testID={`${kind}-app-card`}>
    <View style={styles.body}>
      <View style={styles.copy}>
        {label}
        {!!app.title && <Text style={chatType.headingXl(containsChinese(app.title))}>{app.title}</Text>}
        {text.description && <Text style={[chatType.bodyMd(chinese), styles.secondary]}>{t(text.description)}</Text>}
      </View>
      {!!app.coverUri && !coverFailed && <Image source={{uri: app.coverUri}} style={styles.cover}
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
