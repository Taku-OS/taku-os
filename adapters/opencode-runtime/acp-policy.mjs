// SPDX-License-Identifier: Apache-2.0
// Pure safety & projection rules for the OpenCode ACP lane, aligned with
// system/assistant/broker/org/agentos/lab/AgyAcpPolicy.java and
// docs/system-ai-data-contract.md#agent-acp-providers.

export const OPENCODE_PROVIDER_ID = 'taku-opencode';
export const OPENCODE_PROVIDER_NAME = 'OpenCode (ACP)';
export const OPENCODE_SYSTEM_BINARY = '/system_ext/bin/opencode';
export const OPENCODE_DATA_BINARY = '/data/local/agentos/acp/bin/opencode';
export const OPENCODE_HOME = '/data/local/agentos/acp/opencode-profile';
export const OPENCODE_APP_DATA = 'taku-opencode-acp';

export const BINARY_ROOTS = Object.freeze([
  '/system/bin/',
  '/system_ext/bin/',
  '/product/bin/',
  '/vendor/bin/',
  '/data/local/agentos/acp/bin/',
]);

export const PROFILE_ROOTS = Object.freeze([
  '/data/local/agentos/magpie/',
  '/data/local/agentos/acp/',
]);

export const ALLOWED_ACP_KEYS = Object.freeze([
  'binary',
  'home',
  'appDataDir',
  'cwd',
  'search',
]);

const PLAIN_NAME_RE = /^[A-Za-z0-9._-]{1,64}$/;
const SECRET_PATTERNS = [
  /Bearer\s+[A-Za-z0-9._~+/=-]{8,}/gi,
  /\b(?:sk-[A-Za-z0-9_-]{12,}|ghp_[A-Za-z0-9]{20,}|AIza[0-9A-Za-z_-]{20,})\b/g,
  /("(?:token|api_key|apiKey|access_token|refresh_token|authorization|secret|code)"\s*:\s*)"[^"]*"/gi,
];

/**
 * Check that `path` is an absolute path with no `.` / `..` / empty segments
 * and sits strictly inside one of `roots`.
 */
export function isPathUnder(path, roots) {
  if (typeof path !== 'string' || !path.startsWith('/') || path.includes('\0') || path.includes('//')) {
    return false;
  }
  const segments = path.slice(1).split('/');
  for (const seg of segments) {
    if (seg === '' || seg === '.' || seg === '..') {
      return false;
    }
  }
  return roots.some((root) => path.startsWith(root) && path.length > root.length);
}

export function isPlainName(value) {
  return typeof value === 'string' && PLAIN_NAME_RE.test(value) && value !== '.' && value !== '..';
}

/**
 * Throws an Error when a provider's `acp` block violates Taku's root-run Magpie
 * ACP safety contract (mirrors AgyAcpPolicy.requireSafe).
 */
export function requireSafeAcpProvider(provider) {
  if (!provider || typeof provider !== 'object' || Array.isArray(provider)) {
    throw new Error('provider must be an object');
  }
  if (!Object.prototype.hasOwnProperty.call(provider, 'acp')) {
    return;
  }
  const acp = provider.acp;
  if (!acp || typeof acp !== 'object' || Array.isArray(acp)) {
    throw new Error('acp must be an object');
  }
  for (const key of Object.keys(acp)) {
    if (!ALLOWED_ACP_KEYS.includes(key)) {
      throw new Error(`acp.${key} is not allowed`);
    }
  }
  if (Object.prototype.hasOwnProperty.call(acp, 'binary')) {
    if (typeof acp.binary !== 'string') {
      throw new Error('acp.binary must be text');
    }
    if (acp.binary !== '' && !isPathUnder(acp.binary, BINARY_ROOTS)) {
      throw new Error(`acp.binary must be in a system directory or ${OPENCODE_DATA_BINARY}`);
    }
  }
  for (const key of ['home', 'cwd']) {
    if (Object.prototype.hasOwnProperty.call(acp, key)) {
      if (typeof acp[key] !== 'string') {
        throw new Error(`acp.${key} must be text`);
      }
      if (acp[key] !== '' && !isPathUnder(acp[key], PROFILE_ROOTS)) {
        throw new Error(`acp.${key} must be under /data/local/agentos/magpie/ or /data/local/agentos/acp/`);
      }
    }
  }
  if (Object.prototype.hasOwnProperty.call(acp, 'appDataDir')) {
    if (typeof acp.appDataDir !== 'string') {
      throw new Error('acp.appDataDir must be text');
    }
    if (acp.appDataDir !== '' && !isPlainName(acp.appDataDir)) {
      throw new Error('acp.appDataDir must be one plain name');
    }
  }
  if (Object.prototype.hasOwnProperty.call(acp, 'search') && typeof acp.search !== 'boolean') {
    throw new Error('acp.search must be true or false');
  }
}

export function isSafeAcpProvider(provider) {
  try {
    requireSafeAcpProvider(provider);
    return true;
  } catch {
    return false;
  }
}

/**
 * Build the public provider record for OpenCode ACP.
 * Contains zero credentials; authentication remains inside OPENCODE_HOME on device.
 */
export function buildOpencodeProvider(binary = OPENCODE_DATA_BINARY) {
  const record = {
    id: OPENCODE_PROVIDER_ID,
    name: OPENCODE_PROVIDER_NAME,
    acp: {
      binary,
      home: OPENCODE_HOME,
      appDataDir: OPENCODE_APP_DATA,
    },
  };
  requireSafeAcpProvider(record);
  return record;
}

/**
 * Idempotently add or repair the `taku-opencode` provider in a System AI config object.
 * Preserves user-chosen display name and unrelated providers/groups/scenes.
 */
export function ensureOpencodeProvider(config, binary = OPENCODE_DATA_BINARY) {
  if (!config || !Array.isArray(config.providers)) {
    throw new Error('config.providers must be an array');
  }
  const wanted = buildOpencodeProvider(binary);
  let changed = false;
  let found = config.providers.find((p) => p && p.id === OPENCODE_PROVIDER_ID);

  if (!found) {
    config.providers.push(wanted);
    changed = true;
  } else {
    const acp = found.acp;
    const acpKeys = acp && typeof acp === 'object' && !Array.isArray(acp) ? Object.keys(acp) : [];
    const valid =
      acp &&
      acp.binary === binary &&
      acp.home === OPENCODE_HOME &&
      acp.appDataDir === OPENCODE_APP_DATA &&
      acpKeys.length === 3;
    if (!valid) {
      found.acp = { ...wanted.acp };
      changed = true;
    }
    if (typeof found.name !== 'string' || found.name.trim() === '') {
      found.name = OPENCODE_PROVIDER_NAME;
      changed = true;
    }
  }
  return changed;
}

/**
 * Strip tokens, API keys, and credential JSON fields before any log or error surface.
 */
export function redactSecrets(input) {
  if (typeof input !== 'string') {
    return '';
  }
  let out = input;
  for (const pattern of SECRET_PATTERNS) {
    out = out.replace(pattern, (match, prefix) =>
      prefix ? `${prefix}"[REDACTED]"` : '[REDACTED]'
    );
  }
  return out;
}
