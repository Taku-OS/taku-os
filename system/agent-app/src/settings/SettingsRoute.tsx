import React, {useCallback, useState} from 'react';
import {useFocusEffect, useRouter, type Href} from 'expo-router';
import {useLocales} from 'expo-localization';
import {callAgent, closeAgent} from '../native/agent';
import {nativeDeviceGateway} from '../native/deviceSettings';
import {languageFor} from '../i18n';
import {SettingsApp} from './SettingsApp';
import type {PageRef} from './kit';

/**
 * Settings on a device, opened by one of its routes (`/system-ai`, `/app-permissions`,
 * `/workspaces`) with the pages [initial] names. Back from the first page leaves the route: to
 * Connectors when the page came from there, else the previous screen or out of Taku Agent.
 */
export function SettingsRoute({initial}: {initial: PageRef[]}) {
  const router = useRouter();
  const language = languageFor(useLocales()[0]?.languageTag);
  const onExit = useCallback((from: PageRef) => {
    if (from.params?.from === 'connectors') { router.dismissTo('/connectors'); return; }
    if (router.canGoBack()) { router.back(); return; }
    router.replace('/');
    void closeAgent();
  }, [router]);
  const route = useCallback((path: string) => router.push(path as Href), [router]);
  const [focused, setFocused] = useState(true);
  useFocusEffect(useCallback(() => {
    setFocused(true);
    return () => setFocused(false);
  }, []));
  return <SettingsApp language={language} call={callAgent} device={nativeDeviceGateway} initial={initial} onExit={onExit} route={route}
    focused={focused} />;
}
