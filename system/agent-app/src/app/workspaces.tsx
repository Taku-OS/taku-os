import React, {useState} from 'react';
import {useLocalSearchParams} from 'expo-router';
import {workspaceLease} from '../model/workspaces';
import {SettingsRoute} from '../settings/SettingsRoute';
import type {PageRef} from '../settings/kit';

/** Background workspaces (Settings › Workspaces), optionally opened on one workspace by its lease. */
export default function WorkspacesRoute() {
  const {threadId, screenKey, generation} = useLocalSearchParams<{threadId?: string; screenKey?: string; generation?: string}>();
  const [initial] = useState<PageRef[]>(() => {
    const lease = workspaceLease({threadId, screenKey, generation});
    return lease ? [{name: 'workspaces'}, {name: 'workspace', params: {...lease}}] : [{name: 'workspaces'}];
  });
  return <SettingsRoute initial={initial} />;
}
