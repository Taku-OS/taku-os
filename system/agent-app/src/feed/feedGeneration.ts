export const NSH_FEED_CATALOG = 'taku-nsh-1' as const;

export type GenerationInput = {kind: 'prompt'; prompt: string} | {kind: 'card'; card: unknown};
export type GenerationContext = {id: string; createdAt: number};
export type GenerateUi = (args: {
  instructions: string;
  prompt: string;
  catalogVersion: typeof NSH_FEED_CATALOG;
}) => Promise<unknown>;

/** By path: a file's base64, or a picture the phone already has (`taku-media://cache/<id>`). */
export type ProjectAssets = Record<string, string | {imageRef: string}>;

export type CompileNshFeedProject = (args: {
  presentationRef: string;
  entry: string;
  files: Record<string, string>;
  assets?: ProjectAssets;
  purpose: string;
  params?: Record<string, unknown>;
  fallbackText: string;
}) => Promise<{
  presentationRef?: string;
  projectId: string;
  projectRevision: number;
  artifactKey: string;
  buildId: string;
}>;

export type VerifyNshFeedProject = (args: {
  projectId: string;
  projectRevision: number;
  artifactKey: string;
}) => Promise<boolean>;

export type FeedGenerationOptions = {
  compileProject?: CompileNshFeedProject;
  verifyProject?: VerifyNshFeedProject;
};

export type FeedGenerationFailure = {ok: false; code: string; message: string};
type Content = {summary: string; ui: Record<string, unknown>; actions: Record<string, unknown>};
type ContentError = 'INVALID_CARD' | 'INVALID_MODEL_OUTPUT';

const MAX_BYTES = 96000;
const SAFE_CODE = /^[A-Z][A-Z0-9_]{0,63}$/;
const isObject = (value: unknown): value is Record<string, unknown> =>
  typeof value === 'object' && value !== null && !Array.isArray(value);

export class FeedGenerationError extends Error {
  readonly code: string;

  constructor(code: string, message: string) {
    super(message);
    this.name = 'FeedGenerationError';
    this.code = code;
  }
}

export type BuildAnswer = {
  state?: string;
  projectId?: string;
  projectRevision?: number;
  artifactKey?: string;
  buildId?: string;
  presentationRef?: string;
  diagnostics?: {code?: string; message?: string} | null;
};

const BUILD_ATTEMPTS = 3;
const BUSY_WAIT_MS = 1500;

/**
 * The project a build gave out. The phone compiles one project at a time, so a busy compiler is asked
 * again for the same build; any other failure keeps its own code, which tells the caller whether a new
 * design could do better.
 */
export async function compiledProject(
  submit: () => Promise<BuildAnswer | null | undefined>,
  wait: (ms: number) => Promise<void> = ms => new Promise(resolve => setTimeout(resolve, ms)),
): Promise<{presentationRef?: string; projectId: string; projectRevision: number; artifactKey: string; buildId: string}> {
  for (let attempt = 1; ; attempt++) {
    const build = await submit();
    if (build?.state === 'compiled' && build.projectId && build.artifactKey && build.projectRevision && build.buildId) {
      const {presentationRef, projectId, projectRevision, artifactKey, buildId} = build;
      return {presentationRef, projectId, projectRevision, artifactKey, buildId};
    }
    const code = build?.diagnostics?.code;
    if (code === 'COMPILER_BUSY' && attempt < BUILD_ATTEMPTS) {
      await wait(BUSY_WAIT_MS * attempt);
      continue;
    }
    throw new FeedGenerationError(
      code && SAFE_CODE.test(code) ? code : 'COMPILE_FAILED',
      build?.diagnostics?.message || 'On-device NSH compilation failed for feed/generate.',
    );
  }
}

export function feedGenerationFailure(error: unknown): FeedGenerationFailure {
  if (error instanceof FeedGenerationError) return {ok: false, code: error.code, message: error.message};
  if (isObject(error) && typeof error.code === 'string' && SAFE_CODE.test(error.code)) {
    return {ok: false, code: error.code, message: 'The configured model could not generate a Feed card.'};
  }
  return {ok: false, code: 'GENERATION_FAILED', message: 'Feed generation could not be completed.'};
}

function exceedsByteLimit(text: string): boolean {
  let bytes = 0;
  for (let index = 0; index < text.length; index++) {
    const code = text.charCodeAt(index);
    if (code < 0x80) bytes++;
    else if (code < 0x800) bytes += 2;
    else if (
      code >= 0xd800 &&
      code <= 0xdbff &&
      index + 1 < text.length &&
      text.charCodeAt(index + 1) >= 0xdc00 &&
      text.charCodeAt(index + 1) <= 0xdfff
    ) {
      bytes += 4;
      index++;
    } else bytes += 3;
    if (bytes > MAX_BYTES) return true;
  }
  return false;
}

function validateContent(value: unknown, code: ContentError, cardId: string): Content {
  if (!isObject(value) || typeof value.summary !== 'string' || !value.summary.trim()) {
    throw new FeedGenerationError(code, 'Card content requires a nonblank summary.');
  }
  const {ui} = value;
  if (!isObject(ui)) {
    throw new FeedGenerationError(code, 'Card content requires a taku-nsh-1 ui object.');
  }
  if (ui.catalog === 'taku-feed-1') {
    throw new FeedGenerationError(
      'LEGACY_FORMAT_RETIRED',
      'Legacy taku-feed-1 publication is retired; publish ui.catalog=taku-nsh-1 with an NSH project reference.',
    );
  }
  if (ui.catalog !== NSH_FEED_CATALOG || !isObject(ui.project)) {
    throw new FeedGenerationError(code, 'Card content requires ui.catalog="taku-nsh-1" and ui.project.');
  }
  const project = ui.project;
  const projectId = typeof project.projectId === 'string' ? project.projectId.trim() : '';
  const artifactKey = typeof project.artifactKey === 'string' ? project.artifactKey.trim() : '';
  const projectRevision = typeof project.projectRevision === 'number' ? project.projectRevision : 0;
  if (!projectId || !artifactKey || !Number.isInteger(projectRevision) || projectRevision < 1) {
    throw new FeedGenerationError(
      code,
      'ui.project requires nonblank projectId, artifactKey, and integer projectRevision >= 1.',
    );
  }
  const actions = value.actions === undefined ? {} : value.actions;
  if (!isObject(actions)) throw new FeedGenerationError(code, 'Card actions must be an object when provided.');
  const normalizedProject = {
    ...project,
    presentationRef:
      typeof project.presentationRef === 'string' && project.presentationRef.trim()
        ? project.presentationRef.trim()
        : `feed:${cardId}`,
  };
  return {summary: value.summary, ui: {...ui, project: normalizedProject}, actions};
}

function projectAssets(value: unknown): ProjectAssets | undefined {
  if (value === undefined) return undefined;
  if (!isObject(value)) throw new FeedGenerationError('INVALID_MODEL_OUTPUT', 'project.assets must be an object.');
  const assets: ProjectAssets = {};
  for (const [path, asset] of Object.entries(value)) {
    if (typeof asset === 'string') assets[path] = asset;
    else if (isObject(asset) && typeof asset.imageRef === 'string') assets[path] = {imageRef: asset.imageRef};
    else throw new FeedGenerationError('INVALID_MODEL_OUTPUT', `Asset ${path} must be base64 or {imageRef}.`);
  }
  return assets;
}

export async function prepareFeedGeneration(
  input: GenerationInput,
  context: GenerationContext,
  generateUi: GenerateUi,
  options: FeedGenerationOptions = {},
): Promise<{card: Record<string, unknown>; model?: string}> {
  try {
    if (!isObject(input)) throw new FeedGenerationError('INVALID_REQUEST', 'A prompt or parsed Feed card is required.');
    if (input.kind === 'card') {
      const {card} = input;
      if (!isObject(card) || card.schema !== 'taku.feed-card/1') {
        throw new FeedGenerationError('INVALID_CARD', 'A parsed taku.feed-card/1 object is required.');
      }
      let serialized: string;
      try {
        serialized = JSON.stringify(card);
      } catch {
        throw new FeedGenerationError('INVALID_CARD', 'The Feed card must contain JSON data.');
      }
      if (exceedsByteLimit(serialized)) {
        throw new FeedGenerationError('INVALID_CARD', 'The Feed card exceeds 96000 UTF8 bytes.');
      }
      const id = typeof card.id === 'string' && card.id.trim() ? card.id : context.id;
      validateContent(card, 'INVALID_CARD', id);
      return {card};
    }
    if (
      input.kind !== 'prompt' ||
      typeof input.prompt !== 'string' ||
      !input.prompt.trim() ||
      input.prompt.length > 16000
    ) {
      throw new FeedGenerationError('INVALID_REQUEST', 'The prompt must contain 1 to 16000 UTF16 units and cannot be blank.');
    }
    // The broker appends how to write the project (GenUiGuide) to instructions for this catalog.
    const instructions = [
      'Author an on-device NSH TSX project (using taku-ui and NSH primitives) for this Home Feed card.',
      'Return exactly one complete JSON object without markdown fences:',
      '{"summary":"concise 1-line summary","project":{"entry":"App.tsx","purpose":"short title","files":{"App.tsx":"..."},"params":{}},"actions":{}}',
      'Never emit legacy taku-feed-1 element trees or JSONL, and never fabricate compiled artifactKey strings.',
      'Each action is {label:string,intent:{type:"ask-taku",prompt:string}}, {label:string,intent:{type:"open-app",package:string,uri?:string}}, {label:string,intent:{type:"open-url",url:string}}, or {label:string,intent:{type:"dismiss"|"none"}}.',
      'Use only user-supplied facts and never execute external actions during card generation.',
    ].join('\n');
    const response = await generateUi({instructions, prompt: input.prompt, catalogVersion: NSH_FEED_CATALOG});
    if (
      !isObject(response) ||
      typeof response.text !== 'string' ||
      exceedsByteLimit(response.text) ||
      typeof response.model !== 'string' ||
      !response.model.trim()
    ) {
      throw new FeedGenerationError('INVALID_MODEL_OUTPUT', 'The model must return bounded JSON text and its actual nonblank model identity.');
    }
    let parsed: unknown;
    try {
      parsed = JSON.parse(response.text.trim());
    } catch {
      throw new FeedGenerationError('INVALID_MODEL_OUTPUT', 'The model must return exactly one complete JSON object without fences or surrounding text.');
    }
    if (!isObject(parsed)) {
      throw new FeedGenerationError('INVALID_MODEL_OUTPUT', 'The model must return a JSON object.');
    }
    let normalizedInput: unknown = parsed;
    if (isObject(parsed.project) && isObject(parsed.project.files)) {
      const summaryText = typeof parsed.summary === 'string' ? parsed.summary.trim() : '';
      if (!summaryText) {
        throw new FeedGenerationError('INVALID_MODEL_OUTPUT', 'Card content requires a nonblank summary.');
      }
      if (!options.compileProject) {
        throw new FeedGenerationError('COMPILER_UNAVAILABLE', 'On-device NSH compiler is unavailable for feed/generate.');
      }
      const rawFiles = parsed.project.files;
      const files: Record<string, string> = {};
      for (const [k, v] of Object.entries(rawFiles)) {
        if (typeof v !== 'string') {
          throw new FeedGenerationError('INVALID_MODEL_OUTPUT', `Source file ${k} must be a string.`);
        }
        files[k] = v;
      }
      const entry = typeof parsed.project.entry === 'string' && parsed.project.entry.trim()
        ? parsed.project.entry.trim()
        : 'App.tsx';
      if (!files[entry]) {
        throw new FeedGenerationError('INVALID_MODEL_OUTPUT', `Entry file ${entry} is missing from project.files.`);
      }
      const assets = projectAssets(parsed.project.assets);
      const purpose = typeof parsed.project.purpose === 'string' && parsed.project.purpose.trim()
        ? parsed.project.purpose.trim()
        : summaryText.slice(0, 80);
      const params = isObject(parsed.project.params) ? parsed.project.params : undefined;
      const compiled = await options.compileProject({
        presentationRef: `feed:${context.id}`,
        entry,
        files,
        ...(assets ? {assets} : {}),
        purpose,
        ...(params ? {params} : {}),
        fallbackText: summaryText,
      });
      normalizedInput = {
        summary: summaryText,
        ui: {
          catalog: NSH_FEED_CATALOG,
          project: {
            presentationRef: compiled.presentationRef || `feed:${context.id}`,
            projectId: compiled.projectId,
            projectRevision: compiled.projectRevision,
            artifactKey: compiled.artifactKey,
            buildId: compiled.buildId,
            ...(params ? {params} : {}),
          },
        },
        actions: parsed.actions ?? {},
      };
    } else if (options.verifyProject && isObject(parsed.ui) && isObject(parsed.ui.project)) {
      const p = parsed.ui.project;
      const pid = typeof p.projectId === 'string' ? p.projectId.trim() : '';
      const rev = typeof p.projectRevision === 'number' ? p.projectRevision : 0;
      const art = typeof p.artifactKey === 'string' ? p.artifactKey.trim() : '';
      if (pid && art && Number.isInteger(rev) && rev >= 1) {
        const exists = await options.verifyProject({projectId: pid, projectRevision: rev, artifactKey: art});
        if (!exists) {
          throw new FeedGenerationError('ARTIFACT_NOT_FOUND', 'Referenced NSH project artifact is not compiled on device.');
        }
      }
    }
    const {summary, ui, actions} = validateContent(normalizedInput, 'INVALID_MODEL_OUTPUT', context.id);
    return {
      card: {
        schema: 'taku.feed-card/1',
        id: context.id,
        source: {id: 'agent', app: 'Taku'},
        layout: {span: 'full', surface: 'card'},
        rank: 0,
        createdAt: context.createdAt,
        expiresAt: null,
        pinned: false,
        summary,
        pin: {label: summary.slice(0, 24), icon: {kind: 'pixel', glyph: 'list'}},
        ui,
        actions,
      },
      model: response.model,
    };
  } catch (error) {
    const failure = feedGenerationFailure(error);
    throw new FeedGenerationError(failure.code, failure.message);
  }
}
