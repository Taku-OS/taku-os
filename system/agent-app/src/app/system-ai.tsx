import React, {useState} from 'react';
import {useLocalSearchParams} from 'expo-router';
import {SettingsRoute} from '../settings/SettingsRoute';
import type {PageRef} from '../settings/kit';

/** Deep-link sections (`/system-ai?section=…`, kept for native callers) and the page each opens. */
const sectionPages: Record<string, PageRef> = {
  taku: {name: 'account'}, account: {name: 'account'}, connection: {name: 'models'}, usage: {name: 'usage'}, jev: {name: 'developer'},
  routing: {name: 'routing'}, voice: {name: 'voice'}, 'voice-input': {name: 'voiceInput'}, reading: {name: 'reading'},
  'video-translation': {name: 'translation', params: {page: 'video'}}, 'call-translation': {name: 'translation', params: {page: 'call'}},
  'audio-status': {name: 'audioStatus'}, keyboard: {name: 'keyboard'}, 'app-access': {name: 'appAccess'}, workspaces: {name: 'workspaces'},
};

/**
 * Settings, the one entry from the Taku Agent sidebar's gear (TAKU-581). A `section` opens that
 * page over Home; from Connectors, the Taku account opens alone and Back returns to Connectors.
 */
export default function SystemAiRoute() {
  const params = useLocalSearchParams<{section?: string; from?: string}>();
  const [initial] = useState<PageRef[]>(() => {
    const page = typeof params.section === 'string' ? sectionPages[params.section] : undefined;
    if (!page) return [{name: 'home'}];
    if (page.name === 'account' && params.from === 'connectors') return [{name: 'account', params: {from: 'connectors'}}];
    // Voice pages open over Settings › Voice, so Back goes there first.
    if (['voiceInput', 'reading', 'translation', 'audioStatus'].includes(page.name)) return [{name: 'home'}, {name: 'voice'}, page];
    return [{name: 'home'}, page];
  });
  return <SettingsRoute initial={initial} />;
}
