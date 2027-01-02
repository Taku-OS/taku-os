import type {SettingsTextKey} from '../i18n/settings';
import type {PageRef} from './kit';
import {chatGptAccountPage} from './model';

export type AudioKey = {configured: boolean; masked: string | null; error: string | null};
/** One Live Talk model as Taku Audio describes it (`live.profiles`). [account] is whose login, key or address it needs. */
export type LiveProfile = {profileId: string; account: string; configured: boolean};
export type LiveSettings = {
  configured: boolean; profileId: string; allowLockedReads: boolean; profiles: LiveProfile[]; chatgptLiveSignedIn: boolean;
  gemini: AudioKey; moss: AudioKey; qwen: AudioKey & {workspace: string | null};
  local: {configured: boolean; endpoint: string | null; model: string | null; key: AudioKey};
};

/** The saved model, or null when this version does not know it. It is then shown as it is, never as another one. */
export function selectedLiveProfile(live: LiveSettings): LiveProfile | null {
  return live.profiles.find(profile => profile.profileId === live.profileId) ?? null;
}

/** What keeps a Live model from being used, or null when it is ready. */
export function liveProblem(profile: LiveProfile | null): SettingsTextKey | null {
  if (!profile) return 'liveUnsupported';
  if (profile.configured) return null;
  return profile.account === 'chatgpt' ? 'liveSignInMissing' : profile.account === 'local' ? 'liveServerMissing' : 'liveKeyMissing';
}

/** The page where a model's login, key or server is set up. ChatGPT's leaves the main assistant's route as it is. */
export function liveAccountPage(profile: LiveProfile): PageRef {
  return profile.account === 'chatgpt' ? chatGptAccountPage : {name: 'account', params: {from: 'voice', key: profile.account}};
}
