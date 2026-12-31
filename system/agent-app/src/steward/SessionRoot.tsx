/**
 * `TakuStewardSession` root: the whole of StewardSessionActivity, mounted on the shared ReactHost
 * with the ids from the activity's Intent. It owns no router; the back button finishes the window
 * (the sheets take Back while open), so the
 * person lands straight back on My projects or wherever the card was opened.
 */
import React, {useEffect} from 'react';
import {BackHandler} from 'react-native';
import {SafeAreaProvider} from 'react-native-safe-area-context';
import {closeSessionWindow} from './native.ts';
import {followingSystem} from './palette.ts';
import {StewardSessionScreen} from './SessionScreen';

export default followingSystem(SessionRoot);

function SessionRoot({computerId, sessionId, openDiff}: {computerId?: string; sessionId?: string; openDiff?: boolean}) {
  useEffect(() => {
    const back = BackHandler.addEventListener('hardwareBackPress', closeSessionWindow);
    return () => back.remove();
  }, []);
  return <SafeAreaProvider>
    <StewardSessionScreen computerId={computerId ?? ''} sessionId={sessionId ?? ''} openDiff={openDiff === true}
      onBack={() => { closeSessionWindow(); }}/>
  </SafeAreaProvider>;
}
