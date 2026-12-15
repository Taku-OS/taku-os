// SPDX-License-Identifier: Apache-2.0
// One input -> one validated Orbitals + z0live + Elements bridge snapshot grounded in displays.status.
// Input (all optional):
//   { orb?: string, theme?: string, sizeDp?: number, followAppTheme?: boolean,
//     topology?: string, epoch?: number, lanes?: Record<string,string>, displayId?: number }
const VALID_ORBS = new Set(['jarvis-orb', 'ice-orb', 'thinking-orbs']);
const VALID_THEMES = new Set(['jarvis', 'talk', 'canvas', 'dash', 'glass', 'terminal', 'paper', 'synth']);
const VALID_ELEMENTS = new Set([
  'solo', 'paired', 'pipeline', 'ring', 'parallel', 'star', 'hierarchy', 'council',
  'supervisor', 'blackboard', 'marketplace', 'cluster', 'mesh', 'swarm', 'hybrid', 'craid',
]);
const VALID_LANE_STATES = new Set(['thinking', 'answered', 'failed', 'timeout', 'retrying', 'blocked', 'retired']);

const fail = error => ({code: error.code, message: error.message, retryable: error.retryable});

export function normalizeOrbConfig(input = {}) {
  const rawOrb = typeof input.orb === 'string' ? input.orb.trim().toLowerCase() : '';
  const orb = VALID_ORBS.has(rawOrb) ? rawOrb : 'jarvis-orb';
  const rawTheme = typeof input.theme === 'string' ? input.theme.trim().toLowerCase() : '';
  const theme = VALID_THEMES.has(rawTheme) ? rawTheme : 'jarvis';
  const num = Number(input.sizeDp);
  const sizeDp = Number.isFinite(num) && num > 0 ? Math.max(96, Math.min(260, Math.round(num))) : 168;
  const followAppTheme = input.followAppTheme === true;
  return {
    action: 'z0live.action.SET_ORB_CONFIG',
    targetPackage: 'app.zer0.z0live',
    orb,
    theme,
    sizeDp,
    followAppTheme,
  };
}

export function buildOrbitalsFrame(displays, input = {}, error) {
  const orbConfig = normalizeOrbConfig(input);
  const rawTop = typeof input.topology === 'string' ? input.topology.trim().toLowerCase() : '';
  const element = VALID_ELEMENTS.has(rawTop) ? rawTop : 'unknown';
  const epoch = Number.isInteger(input.epoch) && input.epoch >= 0 ? input.epoch : 1;

  const lanes = {};
  if (input.lanes && typeof input.lanes === 'object' && !Array.isArray(input.lanes)) {
    for (const [id, st] of Object.entries(input.lanes)) {
      if (typeof id === 'string' && /^[A-Za-z0-9._-]+$/.test(id) && VALID_LANE_STATES.has(st)) {
        lanes[id] = st;
      }
    }
  }

  let surfaceRoute;
  if (error) {
    surfaceRoute = {verdict: 'unknown', displayId: null, why: `Cannot read displays: ${error.code ?? 'ERROR'} ${error.message ?? ''}`.trim()};
  } else {
    const ids = displays?.displayIds;
    const bg = displays?.background;
    const agentId = bg?.displayId;
    const agentActive = bg?.active === true && Number.isInteger(agentId) && agentId > 0 && Array.isArray(ids) && ids.includes(agentId);
    if (!Array.isArray(ids) || !ids.includes(0)) {
      surfaceRoute = {verdict: 'unknown', displayId: null, why: 'displays.status did not list display 0.'};
    } else if (input.displayId === 0) {
      surfaceRoute = {verdict: 'wait', displayId: 0, why: 'Display 0 belongs to the person; background agent surfaces must not target it.'};
    } else if (input.displayId !== undefined && (!agentActive || input.displayId !== agentId)) {
      surfaceRoute = {verdict: 'unknown', displayId: null, why: `Display ${input.displayId} is not the active agent display.`};
    } else if (agentActive) {
      surfaceRoute = {verdict: 'act', displayId: agentId, why: `Background agent display ${agentId} is active; floating orb stays non-disruptive.`};
    } else {
      surfaceRoute = {verdict: 'wait', displayId: 0, why: 'No active agent display is available.'};
    }
  }

  return {
    element,
    blackboard: {epoch, entries: [], lanes},
    orbConfig,
    surfaceRoute,
  };
}

export async function run(client, input = {}) {
  const result = {
    extension: 'orbitals-bridge',
    generatedAt: new Date().toISOString(),
    input,
    observations: {},
    errors: {},
  };
  const method = 'displays.status';
  try { result.observations[method] = await client.call(method); }
  catch (error) { result.errors[method] = fail(error); }
  Object.assign(result, buildOrbitalsFrame(result.observations[method], input, result.errors[method]));
  return result;
}
