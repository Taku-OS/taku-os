/**
 * Presets: hand-designed cards for common scenarios (docs/gui-card-refactor-proposal.md §4). The
 * model picks one by name and supplies its data; the layout is ours. Each preset is one registered
 * component in both catalogs, so its data schema is the component's `data` prop and reaches the
 * broker through the exported reply contract.
 */
import {z} from 'zod';

const text = (max: number) => z.string().max(max);
const id = z.string().regex(/^[a-z0-9-]{1,64}$/);
/**
 * Images a card may show: an HTTPS URL from the data's actual source, a user's sent image
 * (`taku-media://attachment/<id>`, its composer-attachments file ID) or a bundled asset.
 * The model never invents one.
 */
export const IMAGE_PATTERN = /^(https:\/\/\S{1,490}|taku-media:\/\/attachment\/[A-Za-z0-9-]{1,64}|asset:feed\/[A-Za-z0-9_-]+(?:[./][A-Za-z0-9_-]+)*)$/;
const image = z.string().max(500).regex(IMAGE_PATTERN);
const weatherIcon = z.enum(['sun', 'partly-cloudy', 'cloud', 'rain', 'snow', 'storm', 'fog']);
const deviceIcon = z.enum(['lamp', 'thermostat', 'door', 'tv', 'speaker', 'other']);

const endpoint = z.strictObject({code: text(4), time: text(8), date: text(24).optional(), city: text(40).optional()});
export const flightData = z.strictObject({
  airline: text(40), airlineIcon: image.optional(), flightNo: text(12).optional(), status: text(32).optional(),
  from: endpoint, to: endpoint, duration: text(16).optional(), price: text(16).optional(), cabin: text(32).optional(),
});
export const hotelListData = z.strictObject({
  label: text(24).optional(), sourceIcons: z.array(image).max(3).optional(),
  items: z.array(z.strictObject({
    id, title: text(48), image: image.optional(), address: text(80).optional(), rating: text(8).optional(),
    tags: z.array(text(20)).max(6).optional(), price: text(16).optional(), unit: text(12).optional(),
  })).max(10),
  recommended: id.optional(),
});
export const weatherData = z.strictObject({
  city: text(40), temp: text(8), condition: text(32), icon: weatherIcon, high: text(8).optional(), low: text(8).optional(),
  forecast: z.array(z.strictObject({day: text(12), icon: weatherIcon, high: text(8), low: text(8)})).max(7).optional(),
  updatedAt: text(40).optional(),
});
export const orderItemData = z.strictObject({
  brand: text(40), brandIcon: image.optional(), store: text(60).optional(), status: text(24).optional(),
  item: z.strictObject({name: text(48), image: image.optional(), tags: z.array(text(20)).max(6).optional()}),
  options: z.array(z.strictObject({id, label: text(16)})).max(4).optional(), selected: id.optional(),
  lines: z.array(z.strictObject({label: text(32), amount: text(16)})).max(6).optional(), total: text(16).optional(),
});
export const smartHomeData = z.strictObject({
  home: text(40), status: text(40).optional(),
  camera: z.strictObject({image, live: z.boolean().optional()}).optional(),
  devices: z.array(z.strictObject({
    id, name: text(32), icon: deviceIcon, state: text(16), on: z.boolean().optional(),
    level: z.strictObject({value: z.number(), min: z.number(), max: z.number()}).optional(),
  })).max(12),
});
export const listData = z.strictObject({
  app: text(40).optional(), icon: image.optional(), heading: text(80).optional(), subheading: text(120).optional(),
  items: z.array(z.strictObject({
    id, title: text(80), subtitle: text(120).optional(), detail: text(200).optional(),
    value: text(24).optional(), valueNote: text(40).optional(), image: image.optional(),
  })).max(20),
  recommended: id.optional(),
});

export type FlightData = z.infer<typeof flightData>;
export type HotelListData = z.infer<typeof hotelListData>;
export type WeatherData = z.infer<typeof weatherData>;
export type OrderItemData = z.infer<typeof orderItemData>;
export type SmartHomeData = z.infer<typeof smartHomeData>;
export type ListData = z.infer<typeof listData>;

/**
 * choices names the data array whose entries the user picks from (a hotel, a cup size): the broker
 * mirrors it as a `<id>-choice` choices block, so selection and dispatch use the existing path.
 */
export interface PresetDefinition {component: string; data: z.ZodType; choices: {array: 'items' | 'options'; label: 'title' | 'label'} | null; description: string}
export const PRESETS = {
  flight: {component: 'FlightPreset', data: flightData, choices: null,
    description: 'One flight: airline, flight number, status, both ends (airport code, time, date, city), duration, price and cabin. Use for a booked, found or tracked flight.'},
  hotel_list: {component: 'HotelListPreset', data: hotelListData, choices: {array: 'items', label: 'title'},
    description: 'Hotels or stays to choose from, one per page: photo, address, name, tags, rating and nightly price. recommended is the one to show first.'},
  weather: {component: 'WeatherPreset', data: weatherData, choices: null,
    description: 'Weather for one place: current temperature and condition, high/low, up to 7 forecast days and the source update time.'},
  order_item: {component: 'OrderItemPreset', data: orderItemData, choices: {array: 'options', label: 'label'},
    description: 'One product to order or reorder (coffee, a meal, an item): brand and store, product photo, tags, choosable options such as size, price lines and total.'},
  smart_home: {component: 'SmartHomePreset', data: smartHomeData, choices: null,
    description: 'Smart-home devices and their current states as tiles (lamp, thermostat, door, TV, speaker), with an optional live camera image.'},
  list: {component: 'ListPreset', data: listData, choices: {array: 'items', label: 'title'},
    description: 'Any other set of results: one row per item with title, subtitle, detail, a deciding value (price, time, score) and an optional image. Use when no other preset fits.'},
} as const satisfies Record<string, PresetDefinition>;
export type PresetName = keyof typeof PRESETS;
export const PRESET_NAMES = Object.keys(PRESETS) as PresetName[];
export const isPresetName = (value: unknown): value is PresetName => typeof value === 'string' && Object.hasOwn(PRESETS, value);

/** The props of every preset component: the bound lead-in, data and (for choosable presets) the mirrored choices. */
const tagged = z.strictObject({type: z.enum(['text', 'number', 'money', 'boolean', 'instant', 'duration']), value: z.union([z.string(), z.number(), z.boolean(), z.null()]),
  unit: z.string().optional(), currency: z.string().optional(), scale: z.number().optional(), timeZone: z.string().optional()});
const choiceItem = z.strictObject({id: z.string(), label: z.string(), value: tagged, detail: z.string(), url: z.string(), image: z.string(), icon: z.string()});
const plain = <T extends z.ZodType>(data: T) => z.strictObject({text: z.string().optional(), data});
const choosable = <T extends z.ZodType>(data: T) => z.strictObject({text: z.string().optional(), data, options: z.array(choiceItem).optional(), selection: z.array(z.string()).nullish()});
const entry = <P extends z.ZodType>(name: PresetName, props: P) => ({props, slots: ['default'] as string[], description: `Preset ${name}: ${PRESETS[name].description} Children are its action buttons.`});
export const presetComponents = {
  FlightPreset: entry('flight', plain(flightData)),
  HotelListPreset: entry('hotel_list', choosable(hotelListData)),
  WeatherPreset: entry('weather', plain(weatherData)),
  OrderItemPreset: entry('order_item', choosable(orderItemData)),
  SmartHomePreset: entry('smart_home', plain(smartHomeData)),
  ListPreset: entry('list', choosable(listData)),
};

export const choiceBlockId = (presetId: string) => `${presetId}-choice`;

/** The item a choosable preset starts on: its recommendation, else the first entry. */
export function defaultChoice(name: PresetName, data: unknown): string | null {
  const preset: PresetDefinition = PRESETS[name];
  if (!preset.choices || !data || typeof data !== 'object') return null;
  const record = data as Record<string, unknown>, entries = record[preset.choices.array];
  const ids = Array.isArray(entries) ? entries.map(entry => (entry as {id?: unknown}).id).filter((value): value is string => typeof value === 'string') : [];
  const preferred = record[name === 'order_item' ? 'selected' : 'recommended'];
  return typeof preferred === 'string' && ids.includes(preferred) ? preferred : ids[0] ?? null;
}
