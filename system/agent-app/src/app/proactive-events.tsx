import React, {useCallback, useState} from 'react';
import {useLocalSearchParams} from 'expo-router';
import {ProactiveEventsScreen} from '../components/ProactiveEventsScreen';
import {readPrimaryThread} from '../hooks/primaryThread';
import {projectThreads} from '../model/session';
import {callAgent} from '../native/agent';
import {createEventsRepository} from '../native/proactive';
import {StatusBar} from 'expo-status-bar';
import {TakuThemeProvider} from '../design-system';
import {useChatAppearance} from '../chat/chatTheme';

/** Proactivity (`taku-agent://proactive-events`, optionally `?source=calendar` to open that source). */
export default function ProactiveEventsRoute() {
  const [repository] = useState(createEventsRepository);
  const {source} = useLocalSearchParams<{source?: string}>();
  const threads = useCallback(async () => projectThreads(await callAgent('listThreads')), []);
  // Opened from Settings, it follows the app's theme (Settings › Appearance › Theme).
  const appearance = useChatAppearance();
  return <TakuThemeProvider appearance={appearance}>
    <StatusBar style={appearance === 'dark' ? 'light' : 'dark'}/>
    <ProactiveEventsScreen key={appearance} repository={repository} mainThread={readPrimaryThread} threads={threads}
      initialSource={typeof source === 'string' && /^[a-z][a-z0-9_.-]{1,63}$/.test(source) ? source : undefined}/>
  </TakuThemeProvider>;
}
