/// <reference types="node" />

import {createHash} from 'node:crypto';
import {mkdir, rename, writeFile} from 'node:fs/promises';
import {dirname, resolve} from 'node:path';
import process from 'node:process';
import {fileURLToPath} from 'node:url';
import {z} from 'zod';
import {CATALOG_VERSION, catalog} from '../src/model/genuiCatalog.ts';
import {PRESETS, PRESET_NAMES, type PresetDefinition} from '../src/model/presets.ts';

type Rule = Record<string, unknown>;
const keywords: Record<string, true> = {
  $schema: true, additionalProperties: true, anyOf: true, const: true, enum: true, exclusiveMinimum: true,
  items: true, maxItems: true, maxLength: true, maximum: true, minItems: true, minLength: true, minimum: true, pattern: true, properties: true, required: true, type: true,
};
const object = (value: unknown): value is Rule => !!value && typeof value === 'object' && !Array.isArray(value);

function normalize(rule: Rule, path: string): Rule {
  for (const key of Object.keys(rule)) if (!Object.hasOwn(keywords, key)) throw new Error(`Unsupported reply schema keyword ${path}.${key}`);
  if (!Object.keys(rule).length && path !== 'actions.setState.value') throw new Error(`Unconstrained reply schema ${path}`);
  if (Array.isArray(rule.type)) return {anyOf: rule.type.map((type: unknown) => normalize({...rule, type}, path))};
  const result: Rule = {};
  for (const [key, value] of Object.entries(rule)) {
    if (key === '$schema') continue;
    if (key === 'const') result.enum = [value];
    else if (key === 'properties') {
      if (!object(value)) throw new Error(`Invalid reply properties ${path}`);
      result.properties = Object.fromEntries(Object.entries(value).map(([name, child]) => {
        if (!object(child)) throw new Error(`Invalid reply schema ${path}.${name}`);
        return [name, normalize(child, `${path}.${name}`)];
      }));
    } else if (key === 'anyOf') {
      if (!Array.isArray(value) || !value.every(object)) throw new Error(`Invalid reply alternatives ${path}`);
      result.anyOf = value.map(child => normalize(child, path));
    } else if (key === 'items') {
      if (!object(value)) throw new Error(`Invalid reply item schema ${path}`);
      result.items = normalize(value, `${path}[]`);
    } else result[key] = value;
  }
  return result;
}

function freeText(rule: Rule): boolean {
  if (rule.enum) return false;
  return rule.type === 'string' || Array.isArray(rule.anyOf) && rule.anyOf.some(child => object(child) && freeText(child));
}

const contentNames: Record<string, true> = {value: true, checked: true, draft: true, items: true, options: true, config: true, selection: true, data: true};
const layoutStrings: Record<string, true> = {width: true, height: true};
function contentProps(props: Rule): string[] {
  const properties = object(props.properties) ? props.properties : {};
  return Object.entries(properties).filter(([name, rule]) => Object.hasOwn(contentNames, name)
    || !Object.hasOwn(layoutStrings, name) && object(rule) && freeText(rule)).map(([name]) => name);
}

function canonical(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map(canonical).join(',')}]`;
  if (object(value)) return `{${Object.keys(value).sort().map(key => `${JSON.stringify(key)}:${canonical(value[key])}`).join(',')}}`;
  const encoded = JSON.stringify(value);
  if (encoded === undefined) throw new Error('Reply contract contains a non-JSON value');
  return encoded;
}

const componentDefinitions: Record<string, {props: z.ZodType; events?: readonly string[]; slots?: readonly string[]}> = catalog.data.components;
const actionDefinitions: Record<string, {params: z.ZodType}> = catalog.data.actions;
const components = Object.fromEntries(Object.entries(componentDefinitions).map(([name, entry]) => {
  const props = normalize(z.toJSONSchema(entry.props) as Rule, `components.${name}`);
  return [name, {props, events: [...(entry.events ?? [])], children: !!entry.slots?.length, contentProps: contentProps(props)}];
}));
const actions = Object.fromEntries(['setState', 'openURL', 'reply'].map(name => {
  const entry = actionDefinitions[name];
  if (!entry) throw new Error(`Missing primary reply action ${name}`);
  return [name, {params: normalize(z.toJSONSchema(entry.params) as Rule, `actions.${name}`)}];
}));
/** Each preset's component and, for a choosable one, the data array mirrored as its choices block. */
const presets = Object.fromEntries(PRESET_NAMES.map(name => {
  const preset: PresetDefinition = PRESETS[name];
  return [name, {component: preset.component, choices: preset.choices, half: !!preset.half}];
}));
const base = {
  schema: 'taku.reply-contract/1', protocol: 'taku.reply/1', catalogVersion: CATALOG_VERSION,
  limits: {sourceChars: 262144, lineChars: 16384, records: 4096, elements: 96, depth: 32},
  components, actions, presets,
};
const contractHash = createHash('sha256').update(canonical(base)).digest('hex');

/**
 * A preset's data in a compact typed notation for the prompt (`?` optional, `≤N` the limit,
 * `image` an image reference). The full JSON schema stays in the contract for validation.
 */
function compact(rule: Rule): string {
  if (Array.isArray(rule.anyOf)) return rule.anyOf.filter(object).map(compact).join('|');
  if (Array.isArray(rule.enum)) return rule.enum.map(value => JSON.stringify(value)).join('|');
  switch (rule.type) {
    case 'object': {
      const properties = object(rule.properties) ? rule.properties : {}, required = Array.isArray(rule.required) ? rule.required : [];
      return `{${Object.entries(properties).map(([name, child]) => `${name}${required.includes(name) ? '' : '?'}:${object(child) ? compact(child) : '?'}`).join(', ')}}`;
    }
    case 'array': return `[${object(rule.items) ? compact(rule.items) : '?'}]${typeof rule.maxItems === 'number' ? `≤${rule.maxItems}` : ''}`;
    case 'string': return typeof rule.pattern === 'string' && rule.pattern.includes('taku-media') ? 'image'
      : typeof rule.pattern === 'string' && rule.pattern.startsWith('^[a-z0-9-]') ? 'id' : typeof rule.pattern === 'string' && rule.pattern.includes('https') ? 'https-url'
      : `text${typeof rule.maxLength === 'number' ? `≤${rule.maxLength}` : ''}`;
    case 'number': return typeof rule.minimum === 'number' && typeof rule.maximum === 'number' ? `number ${rule.minimum}..${rule.maximum}` : 'number';
    case 'integer': return 'integer';
    case 'boolean': return 'boolean';
    default: return '?';
  }
}
const presetComponentNames = new Set<string>(PRESET_NAMES.map(name => PRESETS[name].component));
const composable = Object.fromEntries(Object.entries(components).filter(([name]) => !presetComponentNames.has(name)));
const presetFields = PRESET_NAMES.map(name => {
  const props = (components[PRESETS[name].component] as {props: Rule}).props;
  const data = object(props.properties) && object(props.properties.data) ? props.properties.data : {};
  return `- ${name}${(PRESETS[name] as PresetDefinition).half ? ' (half)' : ''}: ${PRESETS[name].description}\n  data ${compact(data)}`;
});
const prompt = [
  'PRIMARY CONVERSATION REPLY: Your answer itself is one progressive card, using the supplied typed data and components. Do not call another model or a formatting/layout tool for this reply. Tools for actual user work, observations, confirmations and continuing Matters retain their existing authority. Never claim an external operation succeeded without its actual evidence.',
  'This contract applies only when the latest confirmed replyContract.mode is primary-card. When mode is upstream-schema, this protocol is disabled and the caller outputSchema or private task instructions remain authoritative. Do not change reasoning, commentary, tool arguments or tool results into card records.',
  `For your final answer, start with the exact line @taku.reply/1 followed by LF. Then emit strict JSONL: one complete JSON object per line, ending every line with LF. No Markdown fences, prose outside records, array wrapper, comments or duplicate keys. Internal newlines in string values are escaped. Every record has a positive integer n, starting at1 and increasing by1. Catalog version is ${CATALOG_VERSION}.`,
  'Emit a short useful content block early, then add the rest. Do not wait to write the whole answer. Each complete valid record can appear immediately. Keep the same semantic IDs. Later facts update the same blocks and items. All factual text, values, images, URLs and action labels occur once in semantic data.',
  'CHOOSE THE ANSWER: plain prose without a card when the answer is conversational (greetings, questions, clarifications, short explanations). PRESETS FIRST for a common result (a flight, hotels, weather, an item to order, smart-home devices, or any list of results): one preset instead of composing. Otherwise a COMPOSED CARD: send its facts as block, item and action records and Taku lays them out and draws them; you never build a layout tree for it.',
  'preset: {n,type:"preset",id,preset,text?,data,actions?}. A preset reply is exactly begin, optional card, one preset record, done: at most one preset per reply, and no block, item, action or element records in it. id is a semantic block ID of at most 57 characters. text is the one short sentence shown before the card, e.g. "Done. Flight is booked." data follows that preset\'s fields below exactly; omit unknown optional fields, never invent facts. actions: up to 3 {id,label,reply,style} follow-up buttons, as action records below; reply is the message a tap sends, and for hotels, lists and options the item on screen or chosen is sent with it. Data that does not fit its schema is drawn as the generic list preset instead.',
  'PANEL MODULES: when mode is "panel" the reply may hold up to six preset records, one per module of the Panel page, in the order shown (e.g. an app_group row, an itinerary, a flight). Each may add span:"full"|"half"; half is drawn only for presets marked half below and pairs with the next half module, anything else spans the page. Together the modules use at most 8 blocks; a module the user picks from (hotels, days, options) uses two. Keep each module\'s id when the Panel is continued so it keeps its place and the user\'s choices. A card-mode reply still holds at most one preset.',
  'Images (a preset\'s image fields airlineIcon, brandIcon, providerIcon, sourceIcon(s), icon, image, avatar, map, camera.image; a composed block\'s or item\'s image) come only from real sources, in this order: the picture the facts came from, cut with taku_phone crop_card_image while it is shown whole on your background screen; taku-media://attachment/<id> for an image the user sent (the <id> of its composer-attachments/<id> file); taku_phone fetch_card_image for a public hotel, place, landmark or product, given the https page your facts came from; taku-media://app-icon/<packageName> for the logo of a brand or service whose app is installed on this phone (find the package with taku_phone apps; use it for airline, store, ride, food, chat and work app icons); or an https image URL from that source. Put the returned value in the field exactly. Otherwise omit the field: the card has a designed placeholder. Never invent or guess an image URL or handle, and never fetch images for private content or people.',
  `PRESETS (name: use, then its data fields; ? optional, ≤N the limit, id a lowercase a-z0-9- ID, image an image reference as below):\n${presetFields.join('\n')}`,
  'Preset reply example:',
  '@taku.reply/1',
  JSON.stringify({n: 1, type: 'begin', catalogVersion: CATALOG_VERSION, mode: 'card'}),
  JSON.stringify({n: 2, type: 'preset', id: 'flight', preset: 'flight', text: 'Done. Flight is booked.',
    data: {airline: 'Air Canada', flightNo: 'AC 801', status: 'Flight booked', from: {code: 'YHZ', time: '23:00', date: 'Nov 2', city: 'Halifax'},
      to: {code: 'KIX', time: '09:12', date: 'Nov 3', city: 'Osaka'}, duration: '13h 48m', price: '$580', cabin: 'Premium Economy'},
    actions: [{id: 'detail', label: 'View detail', reply: 'Show the details of this flight booking.', style: 'secondary'}]}),
  JSON.stringify({n: 3, type: 'done'}),
  'COMPOSED CARD records and exact fields (unknown fields fail):',
  'begin: {n,type:"begin",catalogVersion,mode:"card"|"panel",title?,summary?,pending?}. First record only. The native owner supplies request version/key, thread/turn/source identities, provenance and completion. Never emit those fields.',
  'mode: use "panel" only when the user explicitly asks for a panel (or a dashboard, tracker or board to keep), or when the answer is ongoing reference worth keeping at hand, such as a trip plan, schedule, checklist, status board or tracker. Only panel replies offer Pin to Panels. Everything else, including greetings, questions, clarifications and one-off answers, uses "card".',
  'card: {n,type:"card",title?,summary?,pending?}. Supply title and/or summary. Omitted fields remain unchanged.',
  'block: {n,type:"block",id,kind?,title?,text?,value?,image?,url?,items?,config?,pending?}. Declare kind on first appearance. Use the exact UiRequest V2 roles supplied alongside this contract. A value is a COMPLETE tagged {type,value,...metadata} object. Scalars, time/progress and inputs require correct complete tagged value and editor metadata together before display. Missing optional display strings/items are empty/absent, not invented facts. Stable kind, value type/metadata and structural editor/layout config after display. No deletion or row reordering.',
  'Taku shows the blocks in order: text (its title and prose), metric (a typed headline value with supporting items), collection, timeline and sources (rows of items with label, detail, value, image and url), choices (the user picks items; config.multi for several), input (an editable field, config.editor), route (ordered stops and a map image), media (an image, or an audio/video url), progress (a typed value within config min/max), overlay (text over an image). A metric with config.size and config.group holds that group\'s later blocks as its expandable details. The actions follow as a row of buttons.',
  'item: {n,type:"item",blockId,id,label?,value?,detail?,url?,image?,icon?,pending?}. Parent block must exist. Initial label required. Stable IDs append once; later supplied fields update. Omitted rows/fields remain. Empty arrays do not erase known content.',
  'action: {n,type:"action",id,label?,reply?,style?}. Initial label,reply,style required; style is primary or secondary. Only a follow-up reply proposal. Never emit actionRef or a business operation. Native completion admits actual capabilities.',
  'CARDS ABOUT A MESSAGE (an email, a chat message, a comment, an app notification): the title says who sent it and what it is about, the summary says in one sentence why it matters now, then one short quote of the part that matters and its time; the source app and time are facts, not prose. When the message asks the user for an answer or an action, the FIRST version already offers that next step as actions, never only a summary to be asked for buttons again: the main step is the primary action and opening it in its app the secondary one. For a reply: an input block (config.editor "text", value {type:"text",value:"<a short suggested reply in the user\'s language that answers what was asked>"}) and, for email, an input block for Cc (value {type:"text",value:""}); the primary action "Send reply" has a reply asking Taku to send the drafted reply (and any Cc) in that thread with the connected app\'s reply tool. The edited drafts are sent with the action; that tool shows the user the recipient, Cc and text for native confirmation before anything is sent, so never say it was sent before the tool\'s result.',
  'KEEP CARDS SCANNABLE: show the few values that matter (counts, times, statuses, names) as metric values or collection items with short labels and details; at most one short text block of prose, and never paragraphs that restate the values. For an account or a feed (posts, messages, comments), one row per item with its key numbers, newest or most important first.',
  'done: {n,type:"done",memoryIds?}. End after every block and action. If the answer relies on current memoryEvidence.items or results marked citationEligible=true by successful memory_search or memory_get calls this turn, include memoryIds in done as an array of the exact item id strings actually used (at most two, no duplicates). Omit it when none were used. Never cite earlier, unavailable, superseded or irrelevant entries, or invent IDs for profile facts. Do not print IDs in visible content. Do not output anything after done. Done seals presentation; native successful completion is separate. Keep all known content.',
  'pending is optional on begin/card/block/item and lists relative field names still expected. begin/card: title,summary,body,actions; block: title,text,value,image,url,items,config; item: label,detail,value,image,url,icon. Use only the fields owned by that record. Supplied content remains visible while pending. Unannounced optional fields are absent. Tagged null is explicit unknown, never zero/false/current time. Done settles remaining empty pending fields absent; never erase known values to settle.',
  'Tagged values: text uses string|null (max1000); number finite number|null; boolean boolean|null; money uses integer MINOR-UNIT STRING|null with ISO currency and scale0..6; duration nonnegative milliseconds|null; instant ISO offset timestamp|null with an explicit IANA timeZone. Do not send partial money/time metadata or strings for numeric editors. Display data is not evidence of actual device work.',
  'Bounds: source262144 UTF-16 units, each line16384,4096 records,96 elements,tree depth32,8 blocks,20 items per block,32 actions. Title80,summary160,block text1000,item label80/detail200,action label40/reply300 characters. Use stable text blocks for longer prose. Exceeding bounds fails honestly; do not claim a truncated answer is complete.',
  'Composed reply example (each record is visible as soon as it arrives):',
  '@taku.reply/1',
  JSON.stringify({n: 1, type: 'begin', catalogVersion: CATALOG_VERSION, mode: 'card', title: 'Kyoto on Saturday'}),
  JSON.stringify({n: 2, type: 'block', id: 'rain', kind: 'metric', title: 'Chance of rain', text: 'Showers after 13:00.', value: {type: 'number', value: 70, unit: '%'}}),
  JSON.stringify({n: 3, type: 'block', id: 'indoor', kind: 'collection', title: 'Indoor picks', pending: ['items']}),
  JSON.stringify({n: 4, type: 'item', blockId: 'indoor', id: 'museum', label: 'Kyoto National Museum', detail: 'Open 9:30 to 17:00.'}),
  JSON.stringify({n: 5, type: 'item', blockId: 'indoor', id: 'nishiki', label: 'Nishiki Market', detail: 'Covered arcade, busiest at noon.'}),
  JSON.stringify({n: 6, type: 'action', id: 'plan', label: 'Plan my day', reply: 'Plan Saturday around the rain.', style: 'primary'}),
  JSON.stringify({n: 7, type: 'done'}),
  'CUSTOM LAYOUT (rare): the automatic layout shows every block in order. Only when it cannot show the answer (a chart, pictures side by side, a custom arrangement) call taku_phone card_layout_guide first, then add element records as it describes. Never write element records without reading it in this conversation.',
].join('\n');

/** Returned by taku_phone card_layout_guide: the element records a model writes only for a custom layout. */
const layoutGuide = [
  'CUSTOM CARD LAYOUT for @taku.reply/1 composed replies. Without element records Taku lays the blocks out itself. With them you own the whole tree: it must show every block and every action. Until it does the card keeps Taku\'s layout, and if it still does not at done Taku\'s layout is shown instead of yours.',
  'element: {n,type:"element",id,parent,component,props,on?}. First element is Card with parent:null. Every other parent already exists; native appends this complete node as its child. Use only catalog components/exact props/events. Do not emit children,state,visible,repeat,patch paths, replacements, removal or moves. Existing component/type/parent/props/on never change; append new components when needed.',
  'Bind content with {"$state":"/data/title"}, /data/summary, /data/blocksById/<blockId>/<field>, or /data/actionsById/<actionId>/<field>. Read complete items through /data/blocksById/<id>/items; never array indices. Inputs use {"$bindState":"/ui/fields/<blockId>/draft"}; choices use /ui/collections/<blockId>/selectedItemIds; declared group expansion is /ui/views/<group>/expanded. Only declared editable local paths may be written. No /meta,/commands or model-authored /state. Primary expressions are only $state and $bindState; no $template,$cond or arbitrary expressions.',
  'Content props named in the component manifest must bind the semantic data (draft/selection controls bind declared /ui). Literal spacing, typography, enum roles and other layout constants are allowed. Source URLs/images/icons must come from actual supplied/observed content, never invented placeholders. Exact props are checked after binding resolution.',
  'Buttons for a declared reply action bind label, variant and disabled to /data/actionsById/<id>/label, /style and /disabled respectively. The press mapping is {"action":"reply","params":{"actionId":"<id>","text":{"$state":"/data/actionsById/<id>/reply"},"select":[]}}. Native TaskBroker owns execution/confirmation; rendering or pressing a follow-up is not a verified business result. Native capabilities are unavailable before successful completion.',
  'For editable controls declare an input block with a complete tagged value/config and a Field with title,text,value,config bound to that block and draft bound to /ui/fields/<id>/draft. For a numeric range supply number|null and {editor:"range",min,max,step} together. Keep edits separate from new source values. Do not add a second prose copy: native derives Copy/search/history text from this semantic answer.',
  'Element bounds: 96 elements, tree depth 32.',
  'Example with element records (the first text becomes visible before later rows/done):',
  '@taku.reply/1',
  JSON.stringify({n: 1, type: 'begin', catalogVersion: CATALOG_VERSION, mode: 'card', title: 'Comparison'}),
  JSON.stringify({n: 2, type: 'element', id: 'root', parent: null, component: 'Card', props: {title: {$state: '/data/title'}, subtitle: {$state: '/data/summary'}}}),
  JSON.stringify({n: 3, type: 'block', id: 'answer', kind: 'text', text: 'Both options fit the information you supplied.'}),
  JSON.stringify({n: 4, type: 'element', id: 'answer-text', parent: 'root', component: 'Text', props: {text: {$state: '/data/blocksById/answer/text'}, selectable: true}}),
  JSON.stringify({n: 5, type: 'block', id: 'options', kind: 'collection', title: 'Options', pending: ['items']}),
  JSON.stringify({n: 6, type: 'element', id: 'options-list', parent: 'root', component: 'Collection', props: {title: {$state: '/data/blocksById/options/title'}, text: {$state: '/data/blocksById/options/text'}, value: {$state: '/data/blocksById/options/value'}, config: {$state: '/data/blocksById/options/config'}, items: {$state: '/data/blocksById/options/items'}, url: {$state: '/data/blocksById/options/url'}, role: 'collection'}}),
  JSON.stringify({n: 7, type: 'item', blockId: 'options', id: 'basic', label: 'Basic', value: {type: 'money', value: '1000', currency: 'USD', scale: 2}, detail: 'Lower supplied price.'}),
  JSON.stringify({n: 8, type: 'item', blockId: 'options', id: 'plus', label: 'Plus', value: {type: 'money', value: '1200', currency: 'USD', scale: 2}, detail: 'Higher supplied price.'}),
  JSON.stringify({n: 9, type: 'done'}),
  'CURRENT COMPONENTS for element records (props are resolved-value JSON schemas; dynamic contentProps must bind semantic data; preset components are reached only through preset records):',
  JSON.stringify(composable),
  'CURRENT ACTIONS (only declared native-guarded local paths/actions):',
  JSON.stringify(actions),
].join('\n');
const output = resolve(process.argv[2] ?? fileURLToPath(new URL('../../assistant/out/reply-assets/native/reply-contract.json', import.meta.url)));
await mkdir(dirname(output), {recursive: true});
const temporary = `${output}.${process.pid}.tmp`;
await writeFile(temporary, `${JSON.stringify({...base, contractHash, prompt, layoutGuide})}\n`, 'utf8');
await rename(temporary, output);
console.log(`Reply contract ${CATALOG_VERSION} ${contractHash} -> ${output}`);
