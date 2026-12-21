import React, {useCallback, useState} from 'react';
import {useLocalSearchParams, useRouter, type Href} from 'expo-router';
import {useLocales} from 'expo-localization';
import {callAgent, closeAgent} from '../native/agent';
import {languageFor} from '../i18n';
import {SettingsApp} from '../settings/SettingsApp';
import type {PageRef} from '../settings/kit';

/** Deep-link sections (`/system-ai?section=…`, kept for native callers) and the page each opens. */
const sectionPages: Record<string, PageRef['name']> = {
  taku: 'account', account: 'account', connection: 'models', usage: 'usage', jev: 'developer', routing: 'routing',
};

/**
 * Settings, the one entry from the Taku Agent sidebar's gear (TAKU-581). A `section` opens that
 * page over Home; from Connectors, the Taku account opens alone and Back returns to Connectors.
 */
export default function SettingsRoute() {
  const router = useRouter();
  const params = useLocalSearchParams<{section?: string; from?: string}>();
  const language = languageFor(useLocales()[0]?.languageTag);
  const [initial] = useState<PageRef[]>(() => {
    const page = typeof params.section === 'string' ? sectionPages[params.section] : undefined;
    if (!page) return [{name: 'home'}];
    if (page === 'account' && params.from === 'connectors') return [{name: 'account', params: {from: 'connectors'}}];
    return [{name: 'home'}, {name: page}];
  });
  const onExit = useCallback((from: PageRef) => {
    if (from.params?.from === 'connectors') { router.dismissTo('/connectors'); return; }
    if (router.canGoBack()) { router.back(); return; }
    router.replace('/');
    void closeAgent();
  }, [router]);
  const route = useCallback((path: string) => router.push(path as Href), [router]);
  return <SettingsApp language={language} call={callAgent} initial={initial} onExit={onExit} route={route} />;
}
