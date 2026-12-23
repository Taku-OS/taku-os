import React, {useCallback, useEffect} from 'react';
import {ActivityIndicator, StyleSheet, View} from 'react-native';
import {useLocalSearchParams} from 'expo-router';
import {AgentChatScreen} from '../components/AgentChatScreen';
import {GenUiCard} from '../components/GenUiCard';
import {useAgentController} from '../hooks/useAgentController';
import {useTakuFonts} from '../theme/useTakuFonts';
import {chatColors, themedStyles, useChatAppearance} from '../chat/chatTheme';
import {AgentMarkdown} from '../native/Markdown';
import {collapseToIsland, launchDraft, onDraft} from '../native/agent';
import type {Language} from '../i18n';
import type {CardDemand} from '../chat/cardDemand';
import type {MessagePart} from '../model/session';

const renderMarkdown = (text: string, active: boolean, itemId: string) => <AgentMarkdown key={itemId} text={text} active={active}/>;

export default function AgentScreen() {
  const appearance = useChatAppearance();
  // The Panels page's menu button comes back here with the sidebar open.
  const {sidebar, plugin} = useLocalSearchParams<{sidebar?: string; plugin?: string}>();
  const controller = useAgentController();
  // The controller owns the one surface signal: the app is in front and the conversation Activity
  // is started, so a chat still mounted behind Taku Home reports hidden and its cards go quiet.
  const {visible: conversationVisible} = controller;
  const [fonts, fontError] = useTakuFonts();
  const threadId = controller.session?.id || '';
  const {onIncomingDraft, onIncomingPlugin} = controller;
  // Chat with Taku from the Plugin Market and Ask Taku from Home go to the controller, which applies
  // each once the conversation it goes into can take it. Home text is never sent automatically.
  useEffect(() => { if (plugin) onIncomingPlugin(plugin); }, [plugin, onIncomingPlugin]);
  useEffect(() => {
    const receiveDraft = () => onIncomingDraft(launchDraft());
    const subscription = onDraft(receiveDraft);
    receiveDraft();
    return () => subscription.remove();
  }, [onIncomingDraft]);
  // A card holds a native reader only while the conversation shows and its row is in demand; a
  // row just off screen is preload, which the coordinator drops before visible demand.
  const renderCard = useCallback((part: MessagePart, cardLanguage: Language, demand: CardDemand) => part.card && threadId
    ? <GenUiCard threadId={threadId} presentation={part.card} superseded={part.superseded} language={cardLanguage}
      active={conversationVisible && demand !== null} preload={demand === 'preload'}/>
    : null, [conversationVisible, threadId]);
  // Collapse (2-1 → 1-1): the home island continues this thread; without Taku Home, just hide.
  // The island opens only on work still going on. An idle conversation was just read here, so
  // opening the island would show an old reply again, however long ago it was written.
  const {onClose} = controller;
  const running = controller.session?.running === true;
  const collapse = useCallback(() => { collapseToIsland(threadId, running).catch(onClose); }, [threadId, running, onClose]);
  if (!fonts && !fontError) return <View style={styles.loading}><ActivityIndicator color={chatColors.textPrimary}/></View>;
  // A background switch remounts the chat's views (not the controller, so the draft and thread stay),
  // so every surface, the native window tint included, takes the new palette at once.
  return <AgentChatScreen key={appearance} {...controller} renderMarkdown={renderMarkdown} renderCard={renderCard} onCollapse={collapse}
    initialSidebar={sidebar === '1'}/>;
}

const styles = themedStyles(() => StyleSheet.create({loading: {flex: 1, alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.backdropFallback}}));
