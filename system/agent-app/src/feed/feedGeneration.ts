import {FEED_CATALOG, feedCatalog, repairFeedSpec, validateFeedSpec} from './feedCatalog.ts';

export type GenerationInput = {kind: 'prompt'; prompt: string} | {kind: 'card'; card: unknown; diagnose?: boolean};
export type GenerationContext = {id: string; createdAt: number};
export type GenerateUi = (args: {
  instructions: string;
  prompt: string;
  catalogVersion: typeof FEED_CATALOG;
}) => Promise<unknown>;

export type FeedGenerationFailure = {ok: false; code: string; message: string};
type Content = {summary: string; ui: Record<string, unknown>; actions: Record<string, unknown>};
type ContentError = 'INVALID_CARD' | 'INVALID_MODEL_OUTPUT';

const MAX_BYTES = 96000;
const MAX_ELEMENTS = 96;
const SAFE_CODE = /^[A-Z][A-Z0-9_]{0,63}$/;
const isObject = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);

export class FeedGenerationError extends Error {
  readonly code: string;

  constructor(code: string, message: string) {
    super(message);
    this.name = 'FeedGenerationError';
    this.code = code;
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
    else if (code >= 0xd800 && code <= 0xdbff && index + 1 < text.length
      && text.charCodeAt(index + 1) >= 0xdc00 && text.charCodeAt(index + 1) <= 0xdfff) {
      bytes += 4;
      index++;
    } else bytes += 3;
    if (bytes > MAX_BYTES) return true;
  }
  return false;
}

function invalidSpec(): FeedGenerationError {
  return new FeedGenerationError('INVALID_SPEC', 'The Feed body must match taku-feed-1 and contain at most 96 elements.');
}

function validateContent(value: unknown, code: ContentError, diagnose = false): Content {
  if (!isObject(value) || typeof value.summary !== 'string' || !value.summary.trim()) {
    throw new FeedGenerationError(code, 'Card content requires a nonblank summary.');
  }
  const {ui} = value;
  const state = isObject(ui) && ui.state === undefined && code === 'INVALID_CARD' ? {} : isObject(ui) ? ui.state : undefined;
  if (!isObject(ui) || ui.catalog !== FEED_CATALOG || !isObject(state)) {
    throw new FeedGenerationError(code, 'Card content requires a taku-feed-1 ui object with an object state.');
  }
  const actions = value.actions === undefined ? {} : value.actions;
  if (!isObject(actions)) throw new FeedGenerationError(code, 'Card actions must be an object when provided.');
  if (!isObject(ui.spec) || !isObject(ui.spec.elements) || Object.keys(ui.spec.elements).length > MAX_ELEMENTS) {
    throw invalidSpec();
  }
  try {
    // A model's answer is mended first; a card a caller supplied is published as written, so it is judged as written.
    if (code === 'INVALID_MODEL_OUTPUT') repairFeedSpec(ui.spec, state, actions);
    const issues = validateFeedSpec(ui.spec, state, new Set(Object.keys(actions)));
    if (issues.length && diagnose) {
      const details = issues.slice(0, 8).map(issue => `${issue.element}: ${issue.message}`).join('\n');
      throw new FeedGenerationError('INVALID_SPEC', details.slice(0, 1800));
    }
    if (issues.length) throw invalidSpec();
  } catch (error) {
    if (error instanceof FeedGenerationError) throw error;
    throw invalidSpec();
  }
  return {summary: value.summary, ui, actions};
}

/** What the host runs inside a card (CONTRACT.md "Live cards: behaviour, state, drafts"), as the models are told. */
const BEHAVIOUR = `LOCAL BEHAVIOUR. The host runs simple behaviour inside the card. Whenever the card can do the thing itself (counting, picking at random, stepping through a list, timers, sums, shares) use it instead of ask-taku.
- ui.state is what the card starts with: nested objects under "ui", for example "state":{"ui":{"count":0}}. Keep every changing value there and show it with {"$state":"/ui/count"}, or inside text with {"$template":"\${/ui/count} / 8"}. Never write a changing value as a literal, and never use keys that contain "/".
- A value in ui.state is one of: a JSON literal (a value the user or an action changes); an expr object (a derived value, recomputed after every change and never written to); {"seconds":n} (a countdown of n seconds, started and stopped by actions); {"until":"HH:MM"} (a countdown to that local clock time today, running by itself).
- A handler that changes state is {"type":"local","do":[step,...]}. It changes the card's own state and nothing else. Steps run in order; a step is {"set":"/ui/path","to":expr} or {"timer":"/ui/path","run":"start"|"pause"|"reset"}.
- expr is a literal, {"$state":"/ui/path"}, {"$add":[expr,expr]}, {"$sub":[expr,expr]}, {"$mul":[expr,expr]}, {"$div":[expr,expr]}, {"$mod":[expr,expr]}, {"$min":[expr,expr]}, {"$max":[expr,expr]}, {"$round":[expr,decimals]}, {"$random":[low,high]} (a whole number, both ends included), {"$pick":arrayExpr} (a random item of an array), {"$at":[arrayExpr,indexExpr]}, {"$length":arrayExpr}, or {"$if":[cond,thenExpr,elseExpr]} with cond {"$eq":[expr,expr]}, {"$lt":[expr,expr]} or {"$gt":[expr,expr]}. Division by zero is 0. An object with exactly one key from this list is an expr; anything else is data.
- A derived value is written in ui.state as its expr: "state":{"ui":{"count":0,"progress":{"$div":[{"$state":"/ui/count"},8]}}}. Exprs are allowed only in action steps and as state values, never in props; props read state with $state, $template or $bindState. A set step never targets a derived value. Props that take a string (text, label, title, trailing) read numbers through $template: {"$template":"\${/ui/count}"}.
- Timer: put {"seconds":1500} in state, for example "state":{"ui":{"timer":{"seconds":1500}}}, and nothing else in that object. The host turns it into {"total":s,"left":s,"running":bool,"clock":"MM:SS"} and counts down every second while it runs; the clock is "H:MM:SS" from one hour. Show {"$state":"/ui/timer/clock"}; read /ui/timer/left and /ui/timer/running the same way. Start, pause and reset it with timer steps. {"until":"21:00"} needs no action and its clock is always "H:MM:SS".
- NumberInput {label:string, value:number|null} is a number field; bind value with {"$bindState":"/ui/path"} and start the path as a number or null in state.
- Checklist: bind checked with {"$bindState":"/ui/done"} (state "done":[]); the number ticked is the state value {"$length":{"$state":"/ui/done"}}.
`;

const DESIGN = `DESIGN
One thing leads. Choose what the person looks for (time left, total, next step, count). Give it room immediately after AppHeader. Use exactly one Text variant heading-2xl or Value size 2xl (heading-xl or xl on a half card). Use Text for clocks and words. No other heading-xl or larger. Three levels at most: lead, supporting body-lg or body-md in primary or secondary, quiet body-sm in tertiary or muted.
Colour carries state. Timers, counters, progress, inputs and choices need brand or green. One visible brand (orange) at most for the live value, amount due, current step or selection. Green means done, on, success or positive change. Keep everything else neutral. A static note can be neutral. ArcGauge defaults to brand and ProgressBar to green.
Show time, progress, a level or a fraction of a total as a shape beside the number: ProgressBar, ArcGauge, LevelTrack for an adjustable level, Dots for steps.
Controls follow use. At most one primary Button for the next action. Describe state changes in intent. Reset is secondary. Respect explicitly requested separate controls. Put secondary or destructive actions after the primary as secondary Buttons or IconButtons. Keep rarely changed settings smaller than the lead, below the main action. Prefer compact Segmented choices (string ids, bind value) or a Row of short inputs where they fit. For a pomodoro offer focus and break durations (15/25/45 and 5/10/15 minutes) and a quiet phase line.
Use AppHeader once for the name. Never repeat it as Text or as the lead label. Keep labels short in the request language and give units once. Avoid grey Inset or filled Column around just the lead. Fill groups related content or marks the live item.
The host owns span. A half card fits one value and at most one action, full fits supporting content and controls. Even on its own page keep the card compact without empty space or filler. For interactive cards compose primitives so the lead, colour and controls can follow state. Presets own their internal typography.`;

const MOTION = `Move colour with state: timer Text tone reads a derived string from state (primary idle, brand running, green at zero). Use foreground on the track to avoid doubling brand. For timers bind ProgressBar.value to elapsed fraction in state (1 minus left divided by total, clamped to 0…1).Change its label AND behaviour with state. For a timer derive the label in state (Start, Pause while running, Resume when paused), bind label via $state, and use one local step {"set":"/ui/timer/running","to":{"$eq":[{"$state":"/ui/timer/running"},false]}} to toggle.  For duration changes use on.change to set /ui/timer/seconds to a number and reset.`;

/** A card hands work to the assistant and shows how it is going (CardTasks.kt), as the models are told. */
const TASKS = `BACKGROUND TASKS. For something only the assistant can do in other apps for the user (order again, book, send, pay up to the confirmation) use an intent {"type":"task","prompt":string,"into":"/ui/<name>"}.
- prompt says exactly what to do, in which app, with which choices, and where to stop. The assistant never pays or confirms something that cannot be undone; it stops there and the user confirms.
- into names a state object the host reports to. Write it in ui.state as {"status":"idle","message":""}. The host sets status to "running" when it starts, then "done", "failed", or "needs_user" when only the user can go on, and message to one short line about how it is going.
- Show the message with {"$state":"/ui/<name>/message"}. Never write "ordered", "sent" or any success as a literal: only the reported status and message say what happened.
- A task is started by a SlideToAct, never a Button. Input selection is automatic.`;

function instructions(): string {
  return feedCatalog.prompt({mode: 'standalone', customRules: [
    'Return exactly one complete JSON object with a nonblank summary string, a ui object, and optional actions:{}. The ui object contains catalog:"taku-feed-1", spec:{root,elements}, and state:{}. ui.state is required and belongs INSIDE ui, never at the top level. State and actions must be JSON objects. No Markdown, fences, JSONL, patches, or surrounding prose.',
    'Return content only. The host supplies schema, id, source, layout, rank, createdAt, expiresAt, pinned, and pin.',
    'Use at most 96 elements. Every child and dispatched actionId must exist. Each action is {label:string,intent:{type:"ask-taku",prompt:string}}, {label:string,intent:{type:"open-app",package:string,uri?:string}}, {label:string,intent:{type:"open-url",url:string}}, or {label:string,intent:{type:"dismiss"|"none"}}. open-url action URLs must use HTTPS.',
    'Remote image URLs must use HTTPS. Never rewrite an HTTP URL to HTTPS or invent a replacement; omit unsupported images. Known bundled image references use asset:feed/<path>.',
    'Use only facts supplied by the user. Do not invent facts, measurements, completed work, integrations, media URLs, or bundled asset paths. Use text and catalog glyphs when no verified media was supplied.',
    'Generation creates a card only. Never execute an action during generation or claim an action has succeeded. Actions describe explicit future user interactions.',
    'For a known kind of card (a flight, hotels, weather, an order, smart-home devices, a ride, a checklist, a battery, messages, music, posts or any list of results) make the root one *Preset component with its data prop, and its Buttons (each with on.press dispatch) as its children; it draws its own designed layout. Omit its text and span props in the Feed. Compose primitives only when no preset fits.',
  ]});
}

/** Both writers use the same component definitions as publication. Only the host wires events. */
function primitives() {
  return feedCatalog.prompt({mode: 'standalone', system: 'live-primitives'});
}

export function cardInstructions(): string {
  return `Design one Taku Feed skeleton. Output only JSON {"summary":"short title","root":"root","elements":{"root":{"type":"Column","props":{"gap":12},"children":["header","lead","go"]},"header":{"type":"AppHeader","props":{"title":"…"}},"lead":{"type":"Text","props":{"text":"0","variant":"heading-2xl","tone":"brand"}},"go":{"type":"Button","props":{"label":"Add"},"intent":"increment by one"}}}.
Use the request language. Flat graph of up to 96 elements with unique short ASCII ids. Every child is an id. All props are literals, real initial display values, no expressions, state, actions, events, visible or repeat. Button, Link, IconButton and SlideToAct declare intent in words outside props. Use SlideToAct for work in another app, with a Text for status. Name each input with its element id: the host binds it automatically. Supply initial values (Segmented value = option id string, NumberInput value = number or null, Checklist checked = [], Switch on = boolean). No invented data, completed work or asset URLs. When editing keep ids, wording and unaffected layout stable.
${primitives()}
${DESIGN}
Every Button including reset MUST have an intent string as a sibling of props. Avoid optional icons. ProgressBar value is a fraction 0 to 1. Include all requested content. Omit buttons entirely for passive countdowns and simple checklists. No dummy or decorative actions. For timers include a ProgressBar with tone foreground. For pomodoro put the two duration selectors BELOW the controls and label them clearly. Use Chinese units in Chinese cards.
Only write the skeleton. Another model attaches all logic.`;
}

export function finalizeInstructions(): string {
  return `Hydrate a fixed Taku Feed skeleton. Output JSON Lines without fences. FIRST LINE: {"state":{"ui":{...}},"bindings":{"elementId":{"text":{"$state":"/ui/name"}}},"actions":{"primaryId":{"type":"local","do":[...]}}}. Supply ALL state and bindings and the lead action (prioritise requested control) first. Then one line per remaining handler: {"actions":{"otherId":{"type":"local","do":[...]}}}. Empty maps allowed. Do not repeat keys across lines.
The host supplies ui.spec, on, action labels, select and input bindings. NEVER return elements, summary, ui or spec. actions maps element id directly to INTENT (no label or intent wrapper). Give every Button/IconButton/Link/SlideToAct a handler. Input values already exist at /ui/<elementId>, keep these paths and defaults. For side effects on change add an optional local handler by input id, never toggle a Switch yourself. Bindings maps existing element id to dynamic props ONLY ($state or $template). Keep copy and styling, only bind changing values, tone and necessary state-dependent labels. No changing layout. Use these prop types:
${primitives()}
${BEHAVIOUR}
${TASKS}
${DESIGN}
${MOTION}
Never bind input props (checked, on, selected value, etc), the host owns these. Never use literal overrides, variant, size or fill in bindings. No empty do lists.
Use the behaviour and design rules above for the logic only. Timer duration selectors must change timer/seconds. Use a derived label and toggle for start/pause. For separate Pause use Restart while running. Remember: output the intent directly under actions by element id. No event definitions, no wrappers, no explanation.`;
}

export async function prepareFeedGeneration(
  input: GenerationInput,
  context: GenerationContext,
  generateUi: GenerateUi,
): Promise<{card: Record<string, unknown>; model?: string}> {
  try {
    if (!isObject(input)) throw new FeedGenerationError('INVALID_REQUEST', 'A prompt or parsed Feed card is required.');
    if (input.kind === 'card') {
      const {card} = input;
      if (!isObject(card) || card.schema !== 'taku.feed-card/1') {
        throw new FeedGenerationError('INVALID_CARD', 'A parsed taku.feed-card/1 object is required.');
      }
      let serialized: string;
      try { serialized = JSON.stringify(card); }
      catch { throw new FeedGenerationError('INVALID_CARD', 'The Feed card must contain JSON data.'); }
      if (exceedsByteLimit(serialized)) throw new FeedGenerationError('INVALID_CARD', 'The Feed card exceeds 96000 UTF8 bytes.');
      validateContent(card, 'INVALID_CARD', input.diagnose);
      return {card};
    }
    if (input.kind !== 'prompt' || typeof input.prompt !== 'string' || !input.prompt.trim() || input.prompt.length > 16000) {
      throw new FeedGenerationError('INVALID_REQUEST', 'The prompt must contain 1 to 16000 UTF16 units and cannot be blank.');
    }
    const text = instructions();
    if (text.length > 60000) throw new FeedGenerationError('GENERATION_FAILED', 'The Feed catalog instructions exceed the generation limit.');
    const response = await generateUi({instructions: text, prompt: input.prompt, catalogVersion: FEED_CATALOG});
    if (!isObject(response) || typeof response.text !== 'string' || exceedsByteLimit(response.text)
      || typeof response.model !== 'string' || !response.model.trim()) {
      throw new FeedGenerationError('INVALID_MODEL_OUTPUT', 'The model must return bounded JSON text and its actual nonblank model identity.');
    }
    let parsed: unknown;
    try { parsed = JSON.parse(response.text.trim()); }
    catch { throw new FeedGenerationError('INVALID_MODEL_OUTPUT', 'The model must return exactly one complete JSON object without fences or surrounding text.'); }
    const {summary, ui, actions} = validateContent(parsed, 'INVALID_MODEL_OUTPUT');
    return {
      card: {
        schema: 'taku.feed-card/1', id: context.id, source: {id: 'agent', app: 'Taku'},
        layout: {span: 'full', surface: 'card'}, rank: 0, createdAt: context.createdAt,
        expiresAt: null, pinned: false, summary,
        pin: {label: summary.slice(0, 24), icon: {kind: 'pixel', glyph: 'list'}}, ui, actions,
      },
      model: response.model,
    };
  } catch (error) {
    const failure = feedGenerationFailure(error);
    throw new FeedGenerationError(failure.code, failure.message);
  }
}
