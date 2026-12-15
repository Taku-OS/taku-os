/**
 * Where an event woke the conversation. The turn the event bus starts opens with the task
 * service's fixed text, which names the binding and its event IDs; nobody typed it, so the stream
 * shows what woke TAKU here as a quiet marker instead of a bubble on the user's side. The events
 * themselves stay with the model and with the reply that follows.
 */
import React from 'react';
import {StyleSheet, Text, View} from 'react-native';
import {Icon} from '../components/Icon';
import {chatColors, chatType, themedStyles} from './chatTheme';
import {sourceIcon} from './proactiveSource';
import {proactiveTextFor} from '../i18n/proactive';
import {clip, type WakeFrame} from '../model/proactiveEvents';
import {containsChinese} from '../theme';

export function EventWakeMarker({frame, language}: {frame: WakeFrame; language: 'en' | 'zh'}) {
  const t = proactiveTextFor(language);
  const detail = clip(frame.label, 48) || (frame.events > 1 ? t.plural('eventsOne', 'events', frame.events) : '');
  const text = [t.wake(frame), detail].filter(Boolean).join(' · ');
  return <View testID={`event-wake-${frame.bindingId}`} accessible accessibilityRole="text" accessibilityLabel={text} style={styles.row}>
    <View style={styles.marker}>
      <Icon name={sourceIcon(frame.source)} size={14} color={chatColors.textTertiary}/>
      <Text numberOfLines={1} style={[chatType.bodySm(containsChinese(text)), styles.text]}>{text}</Text>
    </View>
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  // Centred: it is neither side's message.
  row: {alignItems: 'center'},
  marker: {flexDirection: 'row', alignItems: 'center', gap: 6, height: 28, borderRadius: 14, paddingHorizontal: 12, maxWidth: '100%',
    backgroundColor: chatColors.assistantBubble},
  text: {color: chatColors.textTertiary, flexShrink: 1},
}));
