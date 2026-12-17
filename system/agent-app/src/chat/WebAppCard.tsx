import React, {useEffect, useRef, useState} from 'react';
import {Pressable, StyleSheet, Text, View} from 'react-native';
import type {Language} from '../i18n';
import type {WebAppReceipt} from '../model/appReply';
import {checkWebApp, openWebApp} from '../native/agent';
import {chatText} from './chatText';
import {chatColors, chatType, themedStyles} from './chatTheme';

export function WebAppCard({app: {project, revision}, language}: {app: WebAppReceipt; language: Language}) {
  const t = chatText(language), chinese = language === 'zh';
  const [state, setState] = useState<'checking' | 'ready' | 'unavailable' | 'opening' | 'failed'>('checking');
  const opening = useRef(false);

  useEffect(() => {
    let current = true;
    void checkWebApp(project, revision).catch(() => false).then(ok => {
      if (current) setState(ok ? 'ready' : 'unavailable');
    });
    return () => {current = false;};
  }, [project, revision]);

  async function open() {
    if (opening.current) return;
    opening.current = true;
    setState('opening');
    const launched = await openWebApp(project, revision).catch(() => false);
    opening.current = false;
    setState(launched ? 'ready' : 'failed');
  }

  if (state === 'checking') return null;
  if (state === 'unavailable') return <Text style={[chatType.bodySm(chinese), styles.secondary]}>{t('webAppUnavailable')}</Text>;
  const busy = state === 'opening';
  return <View style={styles.card} testID="web-app-card">
    <View style={styles.row}>
      <View style={styles.copy}>
        <Text style={chatType.bodyMdMedium(false)} numberOfLines={2}>{project}</Text>
        <Text style={[chatType.bodySm(chinese), styles.secondary]}>{t('webApp')} · {revision.slice(0, 8)}</Text>
      </View>
      <Pressable accessibilityRole="button" accessibilityState={{busy, disabled: busy}} disabled={busy} onPress={open}
        testID="open-web-app" style={({pressed}) => [styles.open, (pressed || busy) && styles.pressed]}>
        <Text style={[chatType.bodyMdMedium(chinese), styles.openText]}>{t('openWebApp')}</Text>
      </Pressable>
    </View>
    {state === 'failed' && <Text accessibilityLiveRegion="polite" style={[chatType.bodySm(chinese), styles.error]}>{t('webAppOpenFailed')}</Text>}
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  card: {maxWidth: 380, backgroundColor: chatColors.surfaceRaised, borderColor: chatColors.hairline,
    borderWidth: StyleSheet.hairlineWidth, borderRadius: 16, padding: 12, gap: 8},
  row: {flexDirection: 'row', alignItems: 'center', gap: 12},
  copy: {flex: 1, gap: 4},
  secondary: {color: chatColors.textSecondary},
  open: {minHeight: 48, justifyContent: 'center', paddingHorizontal: 16, borderRadius: 24, backgroundColor: chatColors.stopFill},
  openText: {color: chatColors.stopGlyph},
  pressed: {opacity: 0.72},
  error: {color: chatColors.textError},
}));
