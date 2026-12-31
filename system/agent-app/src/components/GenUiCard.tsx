import React, {useEffect, useState} from 'react';
import {Alert, StyleSheet, View} from 'react-native';
import {spacing} from '../feed/feedTokens';
import {textFor, type Language} from '../i18n';
import {chatText} from '../chat/chatText';
import {presentationRequest, type CardPresentation} from '../model/genui';
import {useGenUiCard} from '../hooks/useGenUi';
import {MemoryCitations} from './MemoryCitations';
import {MatterSourceStatus} from './MatterSourceStatus';
import {FeedButton, FeedStatus, FeedText} from '../feed/feedVisual';
import {record} from '../model/session';
import {CardThemeContext, cardThemeFor} from '../feed/cardTheme';
import {useChatAppearance} from '../chat/chatTheme';
import {extractNshProjectRef, genuiGetView, type NshProjectRef} from '../model/nshGenUi';
import {NshGenUiSurface} from './NshGenUiSurface';

interface CardProps {
  threadId: string;
  presentation: CardPresentation;
  language: Language;
  superseded?: boolean;
  active?: boolean;
  preload?: boolean;
  surface?: 'chat' | 'panel';
}

const errorCode = (error: unknown): string => {
  const code = record(error).code;
  return typeof code === 'string' && code ? code : error instanceof Error ? error.message : 'UNAVAILABLE';
};

function LiveCard({threadId, presentation, language, active = true, preload = false, surface = 'chat'}: CardProps) {
  const t = textFor(language);
  const card = useGenUiCard(threadId, presentation, active, preload);
  const theme = cardThemeFor(surface === 'panel' ? 'panel' : 'chat', useChatAppearance());
  const request = card.request;
  const primary = card.presentation.kind === 'primary' ? card.presentation.reply : null;
  const {pin} = card;
  const [pinBusy, setPinBusy] = useState(false);
  const [pinError, setPinError] = useState('');
  const inlineProject = extractNshProjectRef(presentation) ?? extractNshProjectRef(request);
  const [fetchedProject, setFetchedProject] = useState<NshProjectRef | null>(null);
  const resolvedProject = inlineProject ?? fetchedProject;

  // Discover any NSH GenUI binding published for this presentation target (`chat:<threadId>:<key>`).
  useEffect(() => {
    if (inlineProject || !active || preload) return;
    let alive = true;
    const ref = surface === 'panel' ? `panel:${request.key}` : `chat:${threadId}:${request.key}`;
    void genuiGetView(ref)
      .then((view) => {
        if (!alive) return;
        if (view.projectId && view.artifactKey && view.projectRevision > 0) {
          setFetchedProject({
            schema: 'taku.nsh-genui/1',
            presentationRef: view.presentationRef,
            projectId: view.projectId,
            projectRevision: view.projectRevision,
            artifactKey: view.artifactKey,
            buildId: view.buildId,
            fallbackText: view.fallbackText,
          });
        }
      })
      .catch(() => {});
    return () => {
      alive = false;
    };
  }, [active, inlineProject, preload, request.key, surface, threadId]);

  const presentationFailed = primary?.lifecycle.phase === 'failed' || primary?.lifecycle.phase === 'interrupted';
  const busy = primary?.lifecycle.phase === 'streaming' || primary?.lifecycle.phase === 'sealed';
  const blockSummary = Array.isArray(request.blocks)
    ? request.blocks
        .map((b) => {
          const rec = record(b);
          const parts = [rec.title, rec.text, rec.value].filter((v): v is string => typeof v === 'string' && v.trim().length > 0);
          return parts.join(' · ');
        })
        .filter((line) => line.length > 0)
        .join('\n')
    : '';
  const readableFallback = primary?.readableText || request.summary || blockSummary || request.title || '';

  const pinAction = (run: () => Promise<unknown>) => {
    if (pinBusy) return;
    setPinBusy(true);
    setPinError('');
    run().catch((error) => setPinError(errorCode(error))).finally(() => setPinBusy(false));
  };

  const pinMessage = pinError === 'PANEL_CONTRACT_MISMATCH' || pinError === 'UNKNOWN_METHOD' ? t('updateAssistant')
    : pinError === 'LIST_CHANGED' || pinError === 'VERSION_CONFLICT' ? t('panelStaleState')
    : pinError === 'IDEMPOTENCY_CONFLICT' ? t('panelRequestConflict')
    : pinError === 'SOURCE_ALREADY_PINNED' ? t('panelAlreadyPinned')
    : pinError === 'REPLY_INCOMPLETE' ? t('cardUpdating') : pinError ? t('panelActionFailed') : '';

  const openPanelMenu = () => {
    if (!pin?.panelId || pinBusy) return;
    Alert.alert(request.title || chatText(language)('panelManage'), undefined, [
      {text: t('cancel'), style: 'cancel'},
      {text: t('unpinPanel'), style: 'destructive', onPress: () => pinAction(card.unpin)},
    ], {cancelable: true});
  };

  return (
    <CardThemeContext.Provider value={theme}>
      <View style={styles.container} testID={`genui-${request.key}`}>
        {resolvedProject ? (
          <NshGenUiSurface
            project={resolvedProject}
            surface={surface === 'panel' ? 'panels' : 'chat'}
            still={surface === 'panel'}
            fallbackText={readableFallback}
            compileState={busy ? 'compiling' : presentationFailed ? 'failed' : 'compiled'}
          />
        ) : (
          <View style={styles.readable} testID="genui-readable">
            {!!request.title && !readableFallback.startsWith(request.title) && <FeedText text={request.title} variant="body-lg-medium"/>}
            <FeedText text={readableFallback || t('cardUnavailable')} variant="body-md" links selectable/>
          </View>
        )}
        {(busy || presentationFailed) && (
          <FeedStatus
            state={presentationFailed ? 'error' : 'pending'}
            text={t(
              primary?.lifecycle.phase === 'interrupted'
                ? 'cardReplyInterrupted'
                : presentationFailed
                  ? 'cardPresentationFailed'
                  : 'cardUpdating',
            )}
          />
        )}
        {surface !== 'panel' && active && !preload && primary?.lifecycle.phase === 'completed' && (
          <MemoryCitations key={primary.id + '/' + primary.revision} reply={primary} language={language}/>
        )}
        <MatterSourceStatus meta={card.meta} language={language}/>
        {surface === 'chat' && pin && (
          <View style={styles.pinBar}>
            {pin.panelId ? (
              <>
                <FeedButton label={t('openPanel')} variant="secondary" size="md" onPress={() => pinAction(card.openPinned)}/>
                <FeedButton label={t('unpinPanel')} variant="secondary" size="md" onPress={openPanelMenu}/>
              </>
            ) : (
              <FeedButton label={t('pinPanel')} variant="secondary" size="md" disabled={pinBusy} onPress={() => pinAction(card.pinToPanels)}/>
            )}
          </View>
        )}
        {!!pinMessage && <FeedStatus state="error" text={pinMessage}/>}
      </View>
    </CardThemeContext.Provider>
  );
}

export function GenUiCard(props: CardProps) {
  const key = presentationRequest(props.presentation).key;
  return <LiveCard key={`${props.threadId}/${key}`} {...props}/>;
}

const styles = StyleSheet.create({
  container: {gap: spacing[8]},
  readable: {gap: spacing[4], paddingVertical: spacing[4]},
  pinBar: {flexDirection: 'row', gap: spacing[8], marginTop: spacing[4]},
});
