import {useLocalSearchParams, useRouter} from 'expo-router';
import {useLocales} from 'expo-localization';
import {Platform} from 'react-native';
import {StatusBar} from 'expo-status-bar';
import {Button, Card, ConfirmHost, Copy} from '../management/controls';
import {ConversationCleanupPanel, ConversationTitlePanel, FilesPanel, GoalPanel, HarnessPanel, QueuePanel} from '../management/ConversationManagement';
import {CodexPluginsPanel, McpPanel} from '../management/CodexManagement';
import {RequestsPanel} from '../management/RequestsManagement';
import {SkillsPanel} from '../management/SkillsManagement';
import {TakuThemeProvider} from '../design-system';
import {languageFor} from '../i18n';
import {settingsTextFor} from '../i18n/settings';
import {PageFrame} from '../settings/kit';
import {useTakuFonts} from '../theme/useTakuFonts';
import {useChatAppearance} from '../chat/chatTheme';
import {useChatBackdrop} from '../chat/useChatBackdrop';

const titles = {
  requests: 'Pending requests',
  title: 'Conversation title',
  goal: 'Conversation goal',
  queue: 'Task queue',
  files: 'Task files',
  skills: 'Skills',
  harness: 'Harness',
  cleanup: 'Conversation cleanup',
  'codex-plugins': 'Codex plugins',
  mcp: 'Codex apps and MCP',
} as const;
type Section = keyof typeof titles;
const sections = Object.keys(titles) as Section[];

export default function AssistantManagementRoute() {
  useTakuFonts();
  // Opened from Settings › Developer, it follows the app's theme.
  const appearance = useChatAppearance();
  const router = useRouter();
  const query = useLocalSearchParams<{section?: Section; threadId?: string; taskId?: string; requestKey?: string}>();
  const section = sections.find(name => name === query.section);
  const threadId = typeof query.threadId === 'string' ? query.threadId : undefined;
  const taskId = typeof query.taskId === 'string' ? query.taskId : undefined;
  const requestKey = typeof query.requestKey === 'string' ? query.requestKey : undefined;
  const needsThread = (section === 'title' || section === 'goal' || section === 'queue' || section === 'harness') && !threadId;
  const back = () => {
    if (router.canGoBack()) router.back();
    else if (section) router.replace({pathname: '/assistant-management', params: threadId ? {threadId} : {}});
    else router.replace('/');
  };
  // Settings › Developer opens three of these pages; they carry the row's own (localized) title.
  const settings = settingsTextFor(languageFor(useLocales()[0]?.languageTag));
  const title = section === 'codex-plugins' ? settings('codexPlugins') : section === 'mcp' ? settings('mcp') : section === 'skills' ? settings('skills')
    : section ? titles[section] : 'Assistant management';
  // A Settings page: the same frame and Back, over the window's backdrop blur.
  useChatBackdrop();
  return <TakuThemeProvider appearance={appearance}>
    <StatusBar style={appearance === 'dark' ? 'light' : 'dark'}/>
    <PageFrame key={`${section ?? 'index'}/${threadId ?? ''}/${taskId ?? ''}`} title={title} backLabel={settings('back')} onBack={back} preview={Platform.OS === 'web'}>
      {!section && <>
        {query.section ? <Copy>That management page is unavailable.</Copy> : null}
        <Card>
          {sections.map(name => <Button key={name} label={titles[name]} onPress={() => router.push({pathname: '/assistant-management',
            params: {section: name, ...(threadId ? {threadId} : {}), ...(name === 'files' && taskId ? {taskId} : {})}})}/>)}
          <Button label="God Mode plugin market" onPress={() => router.push('/plugin-market')}/>
        </Card>
      </>}
      {needsThread && <Card><Copy>Open a conversation to use this control.</Copy></Card>}
      {section === 'requests' && <RequestsPanel threadId={threadId} requestKey={requestKey}/>}
      {section === 'title' && threadId && <ConversationTitlePanel threadId={threadId}/>}
      {section === 'goal' && threadId && <GoalPanel threadId={threadId}/>}
      {section === 'queue' && threadId && <QueuePanel threadId={threadId}/>}
      {section === 'harness' && threadId && <HarnessPanel threadId={threadId}/>}
      {section === 'cleanup' && <ConversationCleanupPanel threadId={threadId}/>}
      {section === 'files' && <FilesPanel threadId={threadId} taskId={taskId}/>}
      {section === 'skills' && <SkillsPanel threadId={threadId}/>}
      {section === 'codex-plugins' && <CodexPluginsPanel/>}
      {section === 'mcp' && <McpPanel threadId={threadId}/>}
    </PageFrame>
    <ConfirmHost/>
  </TakuThemeProvider>;
}
