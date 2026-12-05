/**
 * An image the user sent, in its message (issue #131 F04): a thumbnail in the bubble that opens the
 * image full screen, read back from the assistant by its stored file (`sent/<id>`), so it is still
 * there after leaving the conversation and coming back. Once the file is gone (kept 90 days), the
 * bubble says so instead of an empty frame.
 */
import React, {useState} from 'react';
import {Image, Modal, Pressable, StyleSheet, Text, View} from 'react-native';
import {chatColors, chatType, themedStyles} from './chatTheme';
import {sentImageUri} from '../native/composerPicker';

const WORDS = {
  en: {view: 'View image', close: 'Close image', unavailable: 'Image no longer available'},
  zh: {view: '查看图片', close: '关闭图片', unavailable: '图片已不可用'},
} as const;

export function SentImage({fileId, language}: {fileId: string; language: 'en' | 'zh'}) {
  const w = WORDS[language];
  const [failed, setFailed] = useState(false);
  const [viewing, setViewing] = useState(false);
  const [viewFailed, setViewFailed] = useState(false);
  if (failed) return <View testID={`sent-image-unavailable-${fileId}`} style={styles.unavailable}>
    <Text style={[chatType.bodySm(language === 'zh'), styles.unavailableText]}>{w.unavailable}</Text>
  </View>;
  return <>
    <Pressable testID={`sent-image-${fileId}`} accessibilityRole="imagebutton" accessibilityLabel={w.view}
      onPress={() => { setViewFailed(false); setViewing(true); }} style={({pressed}) => [styles.thumb, pressed && styles.pressed]}>
      <Image source={{uri: sentImageUri(fileId, true)}} resizeMode="cover" style={StyleSheet.absoluteFill} onError={() => setFailed(true)}/>
    </Pressable>
    <Modal visible={viewing} transparent animationType="fade" statusBarTranslucent onRequestClose={() => setViewing(false)}>
      <Pressable testID="sent-image-viewer" accessibilityRole="button" accessibilityLabel={w.close} onPress={() => setViewing(false)} style={styles.viewer}>
        {viewFailed
          ? <Text style={[chatType.bodyMd(language === 'zh'), styles.viewerText]}>{w.unavailable}</Text>
          : <Image source={{uri: sentImageUri(fileId, false)}} resizeMode="contain" style={styles.full} onError={() => setViewFailed(true)}/>}
      </Pressable>
    </Modal>
  </>;
}

const styles = themedStyles(() => StyleSheet.create({
  thumb: {width: 160, height: 160, borderRadius: 12, overflow: 'hidden', backgroundColor: chatColors.fillControl},
  pressed: {opacity: 0.8},
  unavailable: {minHeight: 40, borderRadius: 12, paddingHorizontal: 12, justifyContent: 'center', backgroundColor: chatColors.fillControl},
  unavailableText: {color: chatColors.userText},
  viewer: {flex: 1, backgroundColor: 'rgba(0,0,0,0.96)', alignItems: 'center', justifyContent: 'center'},
  full: {width: '100%', height: '100%'},
  viewerText: {color: '#FFFFFF'},
}));
