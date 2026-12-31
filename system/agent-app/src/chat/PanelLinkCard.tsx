/**
 * Where a reply made a Panel or changed one, the way to it (Figma "Taku Mobile OS", node 300:1106): the panel as it
 * looks on Home, its title, and a button that opens Home at it. Which panels a reply has is the Panel directory's
 * word about that turn (`useTurnPanels`); nothing in the card is written by the model.
 */
import React, {useState} from 'react';
import {ActivityIndicator, Pressable, StyleSheet, Text, View} from 'react-native';
import Svg, {Defs, LinearGradient, Rect, Stop} from 'react-native-svg';
import type {Language} from '../i18n';
import type {PanelRecord} from '../model/panel';
import {openPanel} from '../panels/client';
import {panelErrorCode, panelErrorText} from '../panels/panelErrors';
import {PanelPreview} from '../panels/PanelPreview';
import {useTurnPanels} from '../panels/threadPanels';
import {containsChinese} from '../theme';
import {ChromeIcon} from './ChromeIcon';
import {chatText} from './chatText';
import {chatColors, chatType, themedStyles} from './chatTheme';

const PICTURE_HEIGHT = 200;
/** Over the picture, in both appearances: the ink of text on a photograph, and the button that stands out from it. */
const onPicture = {title: 'rgba(255,255,255,0.92)', detail: 'rgba(255,255,255,0.64)', button: '#FFFFFF', buttonText: '#1B1B1B'};

/** The cards of the panels the answer of [turnId] made or changed; nothing for a reply that did neither. */
export function TurnPanelLinks({threadId, turnId, language}: {threadId: string; turnId: string; language: Language}) {
  const panels = useTurnPanels(threadId, turnId);
  return <>{panels.map(({panel, made}) => <PanelLinkCard key={panel.panelId} panel={panel} made={made} language={language}/>)}</>;
}

function PanelLinkCard({panel, made, language}: {panel: PanelRecord; made: boolean; language: Language}) {
  const t = chatText(language), chinese = language === 'zh';
  const [opening, setOpening] = useState(false);
  const [problem, setProblem] = useState('');
  const title = panel.title || t('panelPreview');
  // The same request as Open panel on the panel's own page: Home, at this panel.
  const open = () => {
    if (opening) return;
    setOpening(true);
    setProblem('');
    void openPanel(panel.panelId).catch(error => setProblem(panelErrorText(panelErrorCode(error), language, 'panelOpenFailed')))
      .finally(() => setOpening(false));
  };
  return <View testID={`panel-link-${panel.panelId}`} style={styles.card}>
    <View style={styles.header}>
      <ChromeIcon name="ai" size={16} color={chatColors.textSecondary}/>
      <Text numberOfLines={1} style={[chatType.bodyMd(chinese), styles.label]}>{t('panelPreview')}</Text>
    </View>
    <View style={styles.picture}>
      <PanelPreview panel={panel} language={language} height={PICTURE_HEIGHT} radius={12} part="card"/>
      <View style={styles.caption}>
        <Svg pointerEvents="none" style={StyleSheet.absoluteFill} width="100%" height="100%">
          <Defs><LinearGradient id="panel-link-shade" x1="0" y1="0" x2="0" y2="1">
            <Stop offset="0" stopColor="#000000" stopOpacity={0}/>
            <Stop offset="0.5" stopColor="#000000" stopOpacity={0.64}/>
            <Stop offset="1" stopColor="#000000" stopOpacity={0.9}/>
          </LinearGradient></Defs>
          <Rect width="100%" height="100%" fill="url(#panel-link-shade)"/>
        </Svg>
        <Text numberOfLines={1} style={[chatType.bodyXlMedium(containsChinese(title)), styles.title]}>{title}</Text>
        <Text numberOfLines={1} style={[chatType.bodyMd(chinese), styles.detail]}>{t(made ? 'panelMade' : 'panelChanged')}</Text>
        <Pressable testID={`panel-link-open-${panel.panelId}`} accessibilityRole="button" accessibilityLabel={`${t('viewPanel')}, ${title}`}
          accessibilityState={{busy: opening, disabled: opening}} disabled={opening} onPress={open}
          style={({pressed}) => [styles.open, (pressed || opening) && styles.pressed]}>
          {opening ? <ActivityIndicator size="small" color={onPicture.buttonText}/>
            : <Text numberOfLines={1} style={[chatType.bodyLgMedium(chinese), styles.openText]}>{t('viewPanel')}</Text>}
        </Pressable>
      </View>
    </View>
    {!!problem && <Text accessibilityLiveRegion="polite" style={[chatType.bodySm(chinese), styles.error]}>{problem}</Text>}
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  card: {alignSelf: 'stretch', maxWidth: 380, borderRadius: 24, padding: 12, gap: 12, backgroundColor: chatColors.assistantBubble},
  header: {flexDirection: 'row', alignItems: 'center', gap: 4},
  label: {flexShrink: 1, color: chatColors.textSecondary},
  picture: {height: PICTURE_HEIGHT, borderRadius: 12, overflow: 'hidden'},
  caption: {position: 'absolute', left: 0, right: 0, bottom: 0, paddingHorizontal: 12, paddingTop: 24, paddingBottom: 12},
  title: {fontSize: 20, lineHeight: 28, color: onPicture.title},
  detail: {color: onPicture.detail, marginBottom: 8},
  open: {height: 40, borderRadius: 20, alignItems: 'center', justifyContent: 'center', paddingHorizontal: 16, backgroundColor: onPicture.button},
  openText: {color: onPicture.buttonText},
  pressed: {opacity: 0.72},
  error: {color: chatColors.textError},
}));
