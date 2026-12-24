import React from 'react';
import {useLocalSearchParams} from 'expo-router';
import {SettingsRoute} from '../settings/SettingsRoute';
import {settingsStack} from '../settings/model';

/**
 * Settings, the one entry from the Taku Agent sidebar's gear (TAKU-581). A `section` opens that
 * page over Home; from Connectors, the Taku account opens alone and Back returns to Connectors.
 * A new link to an open Settings (another section, or `open`, the native caller's nonce) replaces
 * its pages with the link's, instead of leaving the page the user was on.
 */
export default function SystemAiRoute() {
  const {section, from, open} = useLocalSearchParams<{section?: string; from?: string; open?: string}>();
  return <SettingsRoute key={`${section ?? ''}|${from ?? ''}|${open ?? ''}`} initial={settingsStack(section, from)} />;
}
