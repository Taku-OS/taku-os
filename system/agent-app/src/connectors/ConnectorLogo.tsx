import React from 'react';
import {View} from 'react-native';
import {SvgXml} from 'react-native-svg';
import logos from './logos.json';
import {PluginMark} from '../plugins/PluginMark';

const sources: Record<string, string> = logos;

/** The app's own logo (see README.md); an app without one falls back to the plugin mark. */
export function ConnectorLogo({app, size = 24}: {app: {id: string; name: string}; size?: number}) {
  const xml = sources[app.id];
  if (!xml) return <PluginMark plugin={app} size={size}/>;
  return <View style={{width: size, height: size}} accessibilityElementsHidden importantForAccessibility="no-hide-descendants">
    <SvgXml xml={xml} width={size} height={size}/>
  </View>;
}
