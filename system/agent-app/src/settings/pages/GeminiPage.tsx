import React from 'react';
import {AgyGeminiAccount} from '../AccountSettings';
import {Page, useSettings} from '../kit';

/** Google Gemini through Magpie's Antigravity provider: Google sign-in and using it for the main assistant. */
export function GeminiPage() {
  const {t, refreshSystem} = useSettings();
  return <Page title={t('rtAgyLegacy')}>
    <AgyGeminiAccount onChanged={refreshSystem} />
  </Page>;
}
