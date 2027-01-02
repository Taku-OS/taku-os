import type {SettingsText, SettingsTextKey} from '../i18n/settings';
import {runtimeCost, runtimeSize, runtimeTraffic, type AgentRuntime, type RuntimeList} from './model';

/** Shared by synchronous gateway errors and failures reported later by runtime/list. */
export const runtimeErrorKeys: Record<string, SettingsTextKey> = {
  AGY_SIGN_IN_REQUIRED: 'geminiSignInFirst',
  AGY_MODEL_UNAVAILABLE: 'rtAgyModelUnavailable',
  AGY_MODEL_LIST_UNAVAILABLE: 'rtAgyModelsFailed',
  AGY_QUOTA_EXCEEDED: 'rtAgyQuota',
  AGY_MODEL_FORBIDDEN: 'rtAgyDenied',
  AGY_PLAN_UNSUPPORTED: 'rtAgyPlanUnsupported',
  AGY_LOGIN_TIMEOUT: 'rtAgyTimeout',
  AGY_LOGIN_FAILED: 'rtAgyFailed',
  AGY_UNAVAILABLE: 'rtOffline',
  AGY_MCP_UNSUPPORTED: 'rtAgyTools',
  AGY_SESSION_UNSUPPORTED: 'rtAgySession',
  RUNTIME_DOWNLOAD_FAILED: 'rtInterrupted',
  RUNTIME_INVALID_MANIFEST: 'rtUnavailable',
  RUNTIME_DOWNLOAD_UNAVAILABLE: 'rtUnavailable',
  RUNTIME_STORAGE_ERROR: 'rtSpace',
  RUNTIME_INTEGRITY_FAILED: 'rtIntegrity',
  RUNTIME_DOWNLOAD_BUSY: 'rtBusy',
  RUNTIME_ACTIVE: 'rtActive',
  RUNTIME_COST_CHANGED: 'rtCostChanged',
  RUNTIME_ADDRESS_REFUSED: 'rtAddress',
  RUNTIME_UNAVAILABLE: 'rtOffline',
  RUNTIME_NOT_INSTALLED: 'runtimeNotInstalled',
  RUNTIME_UPDATE_UNAVAILABLE: 'rtUpdateUnavailable',
  RUNTIME_UPDATE_SIGNATURE: 'rtUpdateSignature',
  RUNTIME_UPDATE_COMPATIBILITY: 'rtUpdateCompatibility',
  RUNTIME_UPDATE_HEALTH: 'rtUpdateHealth',
  RUNTIME_UPDATE_ROLLED_BACK: 'rtUpdateRolledBack',
  RUNTIME_UPDATE_BUSY: 'rtUpdateBusy',
  RUNTIME_UPDATE_CHANGED: 'rtUpdateChanged',
};

/** Only show times confirmed by the broker. An offline or older broker may have none. */
export function updateScheduleNote(list: RuntimeList, t: SettingsText, language: string, now = Date.now()) {
  const format = (value?: number) => {
    if (!value || !Number.isSafeInteger(value) || value < 0 || value > 8.64e15) return '';
    return new Date(value).toLocaleString(language === 'zh' ? 'zh-CN' : 'en-US', {
      month: 'short', day: 'numeric', hour: 'numeric', minute: '2-digit',
    });
  };
  const last = format(list.lastUpdateCheckAt);
  const next = list.autoUpdate && format(list.nextAutoUpdateCheckAt);
  const lines = [];
  if (last) lines.push(t('rtUpdateLastCheck', {time: last}));
  if (next) lines.push((list.nextAutoUpdateCheckAt ?? 0) > now
    ? t('rtUpdateNextCheck', {time: next}) : t('rtUpdateDue'));
  return lines.join('\n') || undefined;
}

export function runtimeUpdateInFlight(runtime: AgentRuntime) {
  return !!runtime.update && ['checking', 'queued', 'downloading', 'pending'].includes(runtime.update.state);
}

function canUpdate({installed, builtIn, update}: AgentRuntime) {
  if (!installed || builtIn === false || !update?.version) return false;
  if (typeof update.quote !== 'string' || !/^[a-f0-9]{64}$/.test(update.quote)) return false;
  if (!Number.isSafeInteger(update.totalBytes) || (update.totalBytes ?? 0) <= 0) return false;
  if (update.state === 'available') return true;
  // Don't offer another attempt at a quarantined release, an incompatible ROM or an untrusted feed.
  return update.state === 'failed' && ['RUNTIME_DOWNLOAD_FAILED', 'RUNTIME_STORAGE_ERROR',
    'RUNTIME_INTEGRITY_FAILED', 'RUNTIME_ADDRESS_REFUSED', 'RUNTIME_UPDATE_BUSY'].includes(update.error ?? '');
}

/** Re-read after confirmation: an automatic update may have changed the offer while the dialog was up. */
export function acceptsUpdateQuote(quoted: AgentRuntime, current: AgentRuntime) {
  return quoted.id === current.id && canUpdate(quoted) && canUpdate(current)
    && quoted.update?.quote === current.update?.quote
    && quoted.update?.version === current.update?.version && quoted.update?.totalBytes === current.update?.totalBytes;
}

export function runtimeUpdateView(runtime: AgentRuntime, t: SettingsText) {
  const u = runtime.update;
  if (!u || runtime.builtIn === false) return null;
  if (!runtime.installed) return {note: t('runtimeNotInstalled'), error: false};
  const active = runtime.version || t('rtUpdateUnknown');
  const total = u.totalBytes ?? 0;
  const done = u.downloadedBytes ?? 0;
  if (u.state === 'available' && !canUpdate(runtime)) return {note: active + ' · ' + t('rtUpdateChanged'), error: true};
  const error = ['failed', 'incompatible', 'rolled_back'].includes(u.state);
  const detail = () => {
    switch (u.state) {
      case 'checking': return t('rtUpdateChecking');
      case 'current': return t('rtUpdateCurrent');
      case 'available': return u.version ? t('rtUpdateAvailable', {version: u.version}) : '';
      case 'queued': return t('rtUpdateQueued');
      case 'downloading':
        if (!(total > 0)) return t('rtUpdateDownloading');
        if (done >= total) return t('rtVerifying');
        return t('rtProgress', {done: runtimeSize(done), total: runtimeSize(total)});
      case 'pending': return t('rtUpdatePending');
      case 'updated': return t('updated');
      case 'incompatible': {
        // Both a full release label and a bare version can be present in signed catalogs.
        const version = u.requiredRom?.trim().replace(/^Taku\s+OS(?:\s+|$)/i, '');
        return version ? t('rtUpdateRequires', {version}) : t('rtUpdateCompatibility');
      }
      case 'rolled_back': return t('rtUpdateRolledBack');
      case 'failed': return t(runtimeErrorKeys[u.error ?? ''] ?? 'updateFailed');
      default: return '';
    }
  };
  const action = canUpdate(runtime) ? t(error ? 'retry' : 'rtUpdateInstall') : undefined;
  const target = u.version && u.version !== active && ['queued', 'downloading', 'pending', 'incompatible', 'failed'].includes(u.state)
    ? active + ' → ' + u.version : active;
  const size = action ? runtimeSize(total) : '';
  const confirmation = action ? [runtimeCost(runtime, total, t), t('rtUpdateNote')].join('\n') : undefined;
  return {note: [target, detail(), size, runtimeTraffic(runtime, t, 'update')].filter(Boolean).join(' · '), action, error, confirmation};
}
