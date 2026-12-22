import React from 'react';
import {SettingsRoute} from '../settings/SettingsRoute';

/** App access (TAKU-581), opened directly: the Settings page alone, Back leaves. */
export default function AppPermissionsRoute() {
  return <SettingsRoute initial={[{name: 'appAccess'}]} />;
}
