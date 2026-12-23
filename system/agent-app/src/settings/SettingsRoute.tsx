import React, {useCallback, useState} from 'react';
import {useFocusEffect, useRoute, useRouter, type Href} from 'expo-router';
import {useLocales} from 'expo-localization';
import {callAgent, closeAgent} from '../native/agent';
import {nativeDeviceGateway} from '../native/deviceSettings';
import {languageFor} from '../i18n';
import {SettingsApp, type SettingsPosition} from './SettingsApp';
import type {PageRef} from './kit';

// Expo's Slot unmounts Settings when we push another route. Retain just its navigation
// position for Back, scoped to this history entry and link. Never retain account data.
let returnTo: {key: string; position: SettingsPosition} | undefined;

/**
 * Settings on a device, opened by one of its routes (`/system-ai`, `/app-permissions`,
 * `/workspaces`) with the pages [initial] names. Back from the first page leaves the route: to
 * Connectors when the page came from there, else the previous screen or out of Taku Agent.
 */
export function SettingsRoute({initial}: {initial: PageRef[]}) {
  const router = useRouter();
  const entry = useRoute();
  const key = JSON.stringify([entry.key, entry.params, initial]);
  const [saved] = useState(() => returnTo?.key === key ? returnTo.position : undefined);
  const language = languageFor(useLocales()[0]?.languageTag);
  const onExit = useCallback((from: PageRef) => {
    if (returnTo?.key === key) returnTo = undefined;
    if (from.params?.from === 'connectors') { router.dismissTo('/connectors'); return; }
    if (router.canGoBack()) { router.back(); return; }
    router.replace('/');
    void closeAgent();
  }, [key, router]);
  const route = useCallback((path: string, position: SettingsPosition) => {
    returnTo = {key, position};
    router.push(path as Href);
  }, [key, router]);
  const [focused, setFocused] = useState(true);
  useFocusEffect(useCallback(() => {
    setFocused(true);
    return () => setFocused(false);
  }, []));
  return <SettingsApp language={language} call={callAgent} device={nativeDeviceGateway} initial={saved?.stack ?? initial} offsets={saved?.offsets} onExit={onExit} route={route}
    focused={focused} />;
}
