import {requireOptionalNativeModule} from 'expo';
import {AgentGatewayError} from './agent';

/**
 * Settings › Voice and Keyboard (TAKU-581): Taku Audio's and the Taku keyboard's own settings
 * owners, the same `content` APIs Agents use (DeviceSettingsBridge in modules/taku-agent).
 */
type DeviceNativeModule = {
  deviceSettings(target: 'audio' | 'keyboard' | 'memoryName', arg: string): Promise<string>;
  deviceSettingsKey(fieldId: string, action: AudioKeyAction, fields: AudioKeyFields): Promise<string>;
  voicePermissions(): {microphone: boolean; notifications: boolean};
  requestVoicePermissions(wake: boolean): Promise<void>;
  ensureWake(): Promise<void>;
  openDevicePage(page: DevicePage): Promise<void>;
};

export type AudioKeyAction = 'saveFalKey' | 'saveLiveKey' | 'saveMossKey' | 'saveQwenKey' | 'saveLocalKey';
/** What a key belongs to, which is no secret: Qwen's workspace, or the address of the model server the user typed it for. */
export type AudioKeyFields = {workspace?: string; expectedEndpoint?: string};
export type DevicePage = 'audioApp' | 'audioOverlay' | 'sound' | 'inputMethods' | 'keyboardApp';

export interface DeviceGateway {
  audio<T>(request: Record<string, unknown>): Promise<T>;
  keyboard<T>(request: Record<string, unknown>): Promise<T>;
  /** Memory's `status` (no fields) or `configure {userName}`: the name Account and Memory share. */
  memoryName<T>(request: {userName?: string}): Promise<T>;
  /** Saves a Taku Audio key straight from the mounted native field [fieldId]. */
  audioKey<T>(fieldId: string, action: AudioKeyAction, fields: AudioKeyFields): Promise<T>;
  permissions(): {microphone: boolean; notifications: boolean};
  requestPermissions(wake: boolean): Promise<void>;
  ensureWake(): Promise<void>;
  openPage(page: DevicePage): Promise<void>;
}

const nativeModule = requireOptionalNativeModule<DeviceNativeModule>('TakuAgent');

function native(): DeviceNativeModule {
  if (!nativeModule?.deviceSettings) throw new AgentGatewayError('Device settings require the installed Android app', 'NATIVE_UNAVAILABLE');
  return nativeModule;
}

function result<T>(envelope: string): T {
  const response = JSON.parse(envelope);
  // The owner's message (an engine's reason) when it gave one; the code stays the error's code.
  if (response.ok !== true) throw new AgentGatewayError(response.message || response.code || 'CONFIG_UNAVAILABLE', response.code);
  return response.result as T;
}

export const nativeDeviceGateway: DeviceGateway = {
  audio: async request => result(await native().deviceSettings('audio', JSON.stringify(request))),
  keyboard: async request => result(await native().deviceSettings('keyboard', JSON.stringify(request))),
  memoryName: async request => result(await native().deviceSettings('memoryName', JSON.stringify(request))),
  audioKey: async (fieldId, action, fields) => result(await native().deviceSettingsKey(fieldId, action, fields)),
  permissions: () => { try { return native().voicePermissions(); } catch { return {microphone: false, notifications: false}; } },
  requestPermissions: wake => native().requestVoicePermissions(wake),
  ensureWake: () => native().ensureWake(),
  openPage: page => native().openDevicePage(page),
};

/** Asks for Taku Audio's microphone over the current page; its App info when the dialog cannot open. */
export async function allowMicrophone(device: DeviceGateway = nativeDeviceGateway): Promise<void> {
  try { await device.requestPermissions(false); } catch {
    try { await device.openPage('audioApp'); } catch { /* No Android app to ask. */ }
  }
}
