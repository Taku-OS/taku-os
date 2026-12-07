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
 * (`taku-media://attachment/<id>`, its composer-attachments file ID), a picture the agent cropped
 * from its screen or fetched from an entity's page (`taku-media://crop|cache/<sha256>`, broker
 * CardMedia), the icon of an app installed on the phone (`taku-media://app-icon/<packageName>`, used
 * for brand and app logos) or a bundled asset.
 * The model never invents one.
 */
export const IMAGE_PATTERN = /^(https:\/\/\S{1,490}|taku-media:\/\/attachment\/[A-Za-z0-9-]{1,64}|taku-media:\/\/(?:crop|cache)\/[a-f0-9]{64}|taku-media:\/\/app-icon\/[A-Za-z][A-Za-z0-9_]{0,63}(?:\.[A-Za-z0-9_]{1,64}){1,8}|asset:feed\/[A-Za-z0-9_-]+(?:[./][A-Za-z0-9_-]+)*)$/;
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

const link = z.string().max(500).regex(/^https:\/\/\S{1,490}$/);
const line = z.strictObject({label: text(32), amount: text(16)});
const stop = z.strictObject({label: text(40), address: text(80).optional()});
export const rideData = z.strictObject({
  provider: text(40), providerIcon: image.optional(), status: text(24).optional(), origin: stop, destination: stop, map: image.optional(),
  vehicles: z.array(z.strictObject({id, name: text(24), image: image.optional(), eta: text(16).optional(), seats: text(8).optional(),
    price: text(16), note: text(40).optional(), badge: text(12).optional()})).max(6),
  recommended: id.optional(),
});
export const flightListData = z.strictObject({
  route: text(40).optional(), date: text(24).optional(), source: text(40).optional(), sourceIcon: image.optional(),
  items: z.array(z.strictObject({id, flightNo: text(12), airline: text(40), airlineIcon: image.optional(), from: text(4), to: text(4),
    depart: text(8), arrive: text(8), arriveDay: text(8).optional(), duration: text(16).optional(), stops: text(24).optional(),
    price: text(16), note: text(40).optional()})).max(10),
  recommended: id.optional(),
});
const leg = z.strictObject({number: text(12), from: text(24), to: text(24), depart: text(8), arrive: text(8)});
export const trainListData = z.strictObject({
  date: text(24).optional(), from: text(24).optional(), to: text(24).optional(), source: text(40).optional(),
  items: z.array(z.strictObject({id, number: text(12), from: text(24), to: text(24), depart: text(8), arrive: text(8), arriveDay: text(8).optional(),
    duration: text(16).optional(), seat: text(24).optional(), price: text(16).optional(), availability: text(24).optional(),
    legs: z.array(leg).max(3).optional(), note: text(60).optional()})).max(10),
  recommended: id.optional(),
});
export const productListData = z.strictObject({
  source: text(40).optional(), sourceIcon: image.optional(), query: text(60).optional(),
  items: z.array(z.strictObject({id, title: text(80), image: image.optional(), shop: text(40).optional(), price: text(16),
    priceNote: text(24).optional(), sold: text(24).optional(), delivery: text(40).optional(), note: text(60).optional()})).max(10),
  recommended: id.optional(),
});
export const placeListData = z.strictObject({
  source: text(40).optional(), sourceIcon: image.optional(), query: text(60).optional(),
  items: z.array(z.strictObject({id, title: text(60), image: image.optional(), rating: text(8).optional(), reviews: text(16).optional(),
    price: text(16).optional(), category: text(24).optional(), area: text(32).optional(), distance: text(16).optional(), note: text(60).optional()})).max(10),
  recommended: id.optional(),
});
export const foodOrderData = z.strictObject({
  store: z.strictObject({name: text(40), image: image.optional(), eta: text(24).optional(), rating: text(32).optional()}),
  status: text(24).optional(), constraints: z.array(text(20)).max(6).optional(),
  items: z.array(z.strictObject({id, title: text(40), image: image.optional(), note: text(40).optional(), price: text(16)})).max(6),
  recommended: id.optional(), lines: z.array(line).max(6).optional(), total: text(16).optional(), withinBudget: z.boolean().optional(), address: text(60).optional(),
});
export const priceWatchData = z.strictObject({
  product: z.strictObject({title: text(60), image: image.optional(), link: link.optional()}), checked: text(16).optional(),
  offers: z.array(z.strictObject({id, merchant: text(32), icon: image.optional(), kind: text(24).optional(), price: text(16).optional(),
    note: text(40).optional(), lowest: z.boolean().optional(), pending: z.boolean().optional()})).max(8),
  alert: z.strictObject({threshold: text(16), enabled: z.boolean(), note: text(80).optional()}).optional(),
});
export const recommendationData = z.strictObject({
  label: text(24).optional(), headline: text(60), tags: z.array(text(16)).max(6).optional(),
  pick: z.strictObject({title: text(48), image: image.optional(), reason: text(120).optional()}),
  alternatives: z.array(z.strictObject({id, title: text(48), image: image.optional()})).max(3).optional(),
});
export const pollData = z.strictObject({
  title: text(48), status: text(24).optional(), deadline: text(32).optional(), meta: text(60).optional(),
  members: z.array(z.strictObject({name: text(24), avatar: image.optional(), availability: text(16).optional(), pref: text(20).optional()})).max(8).optional(),
  options: z.array(z.strictObject({id, title: text(48), image: image.optional(), meta: text(60).optional(), time: text(24).optional()})).max(6),
  confirmed: text(60).optional(), recommended: id.optional(),
});

export const parcelData = z.strictObject({
  title: text(40), subtitle: text(60).optional(),
  items: z.array(z.strictObject({id, name: text(40), code: text(16), station: text(60), carrier: text(24).optional(), icon: image.optional(),
    deadline: text(24).optional(), urgent: z.boolean().optional(), picked: z.boolean().optional()})).max(8),
});
export const recurringPlanData = z.strictObject({
  merchant: text(40), icon: image.optional(), label: text(24).optional(), schedule: text(40), changed: text(40).optional(),
  item: z.strictObject({name: text(40), image: image.optional(), note: text(60).optional()}),
  today: z.strictObject({status: text(24), note: text(60).optional()}).optional(), last: text(60).optional(), next: text(60).optional(),
});
export const billSplitData = z.strictObject({
  title: text(48), meta: text(60).optional(), budget: text(24).optional(),
  members: z.array(z.strictObject({name: text(24), avatar: image.optional()})).max(8).optional(),
  costs: z.array(z.strictObject({label: text(32), amount: text(16), rule: text(40).optional()})).max(6).optional(), total: text(16),
  shares: z.array(z.strictObject({id, name: text(24), amount: text(16), note: text(60).optional(), paid: z.boolean().optional()})).max(8),
  summary: text(80).optional(),
});
export const photoStyleData = z.strictObject({
  source: image, preview: image.optional(), styles: z.array(z.strictObject({id, name: text(16), image: image.optional()})).max(6),
  selected: id.optional(), strength: text(8).optional(),
});
export const cameraGuideData = z.strictObject({
  image: image.optional(), hint: text(60), status: text(24).optional(),
  framings: z.array(z.strictObject({id, label: text(12)})).max(3).optional(), selected: id.optional(),
});
export const videoTranslationData = z.strictObject({
  title: text(48), duration: text(12).optional(), poster: image.optional(), position: text(12).optional(), status: text(24).optional(),
  current: z.strictObject({source: text(120), translated: text(120)}).optional(),
  subtitles: z.array(z.strictObject({time: text(12), source: text(200), translated: text(200), active: z.boolean().optional()})).max(20),
});
export const meetingNotesData = z.strictObject({
  state: z.enum(['recording', 'done']), elapsed: text(12).optional(), title: text(60), meta: text(80).optional(),
  decisions: z.array(text(120)).max(8).optional(),
  todos: z.array(z.strictObject({id, text: text(120), assignee: text(24).optional(), status: text(16).optional(), at: text(12).optional(), done: z.boolean().optional()})).max(12).optional(),
});
export const briefingData = z.strictObject({
  title: text(40), schedule: text(60).optional(), status: text(24).optional(),
  sources: z.array(z.strictObject({name: text(32), note: text(40).optional(), icon: image.optional()})).max(6).optional(),
  items: z.array(z.strictObject({id, title: text(100), time: text(24).optional(), source: text(32).optional(), image: image.optional()})).max(10),
  history: z.array(text(12)).max(7).optional(),
});
export const taskFollowupData = z.strictObject({
  title: text(40), subtitle: text(60).optional(), total: text(8).optional(),
  groups: z.array(z.strictObject({label: text(24), tone: z.enum(['info', 'alert', 'waiting']).optional(),
    tasks: z.array(z.strictObject({id, title: text(100), app: text(24).optional(), icon: image.optional(), ref: text(40).optional(),
      assignee: text(8).optional(), due: text(24).optional(), overdue: z.boolean().optional()})).max(6)})).max(4),
  notice: z.strictObject({app: text(24), text: text(100)}).optional(),
});
export const musicData = z.strictObject({
  title: text(60), artist: text(60), artwork: image.optional(), state: z.enum(['playing', 'paused', 'stopped']), app: text(24).optional(),
  elapsed: text(8).optional(), remaining: text(8).optional(), progress: z.number().min(0).max(1).optional(),
});
export const messageDigestData = z.strictObject({
  app: text(24), icon: image.optional(),
  items: z.array(z.strictObject({id, author: text(32), avatar: image.optional(), time: text(16).optional(), channel: text(32).optional(),
    text: text(400), tag: text(16).optional()})).max(6),
});
export const checklistData = z.strictObject({
  title: text(40), items: z.array(z.strictObject({id, text: text(80), done: z.boolean()})).max(12),
});
export const vehicleStatusData = z.strictObject({
  name: text(32), icon: image.optional(), image: image.optional(), level: z.number().min(0).max(1), levelText: text(8),
  range: text(24).optional(), status: text(40).optional(),
});
export const mediaDigestData = z.strictObject({
  app: text(24), icon: image.optional(), summary: text(120), images: z.array(image).max(3), authors: z.array(text(24)).max(3).optional(),
});

export const itineraryData = z.strictObject({
  title: text(40), dateRange: text(40).optional(), cover: image.optional(),
  days: z.array(z.strictObject({id, label: text(12), date: text(16).optional(),
    stops: z.array(z.strictObject({time: text(12), title: text(48), note: text(80).optional(), image: image.optional(), warning: text(60).optional()})).max(8)})).max(7),
  selected: id.optional(),
  bookings: z.array(z.strictObject({kind: text(16), title: text(48), status: text(16).optional()})).max(4).optional(),
  notice: text(120).optional(),
});
export const deviceData = z.strictObject({
  name: text(32), subtitle: text(40).optional(), image: image.optional(),
  status: z.array(z.strictObject({label: text(16), tone: z.enum(['green', 'brand', 'info']).optional()})).max(4).optional(),
  tiles: z.array(z.strictObject({id, name: text(24), state: text(16), icon: deviceIcon.optional()})).max(6).optional(),
});
export const appGroupData = z.strictObject({
  title: text(40).optional(), apps: z.array(z.strictObject({name: text(16), icon: image.optional()})).max(8),
});

export type FlightData = z.infer<typeof flightData>;
export type ItineraryData = z.infer<typeof itineraryData>;
export type DeviceData = z.infer<typeof deviceData>;
export type AppGroupData = z.infer<typeof appGroupData>;
export type ParcelData = z.infer<typeof parcelData>;
export type RecurringPlanData = z.infer<typeof recurringPlanData>;
export type BillSplitData = z.infer<typeof billSplitData>;
export type PhotoStyleData = z.infer<typeof photoStyleData>;
export type CameraGuideData = z.infer<typeof cameraGuideData>;
export type VideoTranslationData = z.infer<typeof videoTranslationData>;
export type MeetingNotesData = z.infer<typeof meetingNotesData>;
export type BriefingData = z.infer<typeof briefingData>;
export type TaskFollowupData = z.infer<typeof taskFollowupData>;
export type MusicData = z.infer<typeof musicData>;
export type MessageDigestData = z.infer<typeof messageDigestData>;
export type ChecklistData = z.infer<typeof checklistData>;
export type VehicleStatusData = z.infer<typeof vehicleStatusData>;
export type MediaDigestData = z.infer<typeof mediaDigestData>;
export type RideData = z.infer<typeof rideData>;
export type FlightListData = z.infer<typeof flightListData>;
export type TrainListData = z.infer<typeof trainListData>;
export type ProductListData = z.infer<typeof productListData>;
export type PlaceListData = z.infer<typeof placeListData>;
export type FoodOrderData = z.infer<typeof foodOrderData>;
export type PriceWatchData = z.infer<typeof priceWatchData>;
export type RecommendationData = z.infer<typeof recommendationData>;
export type PollData = z.infer<typeof pollData>;
export type HotelListData = z.infer<typeof hotelListData>;
export type WeatherData = z.infer<typeof weatherData>;
export type OrderItemData = z.infer<typeof orderItemData>;
export type SmartHomeData = z.infer<typeof smartHomeData>;
export type ListData = z.infer<typeof listData>;

/**
 * choices names the data array whose entries the user picks from (a hotel, a cup size): the broker
 * mirrors it as a `<id>-choice` choices block, so selection and dispatch use the existing path.
 * checked makes it a multiple choice the user ticks (a checklist): the selection is the set of
 * entries whose checked field is true, and starts as that set in the data.
 */
export interface PresetDefinition {component: string; data: z.ZodType; choices: {array: 'items' | 'options' | 'vehicles' | 'styles' | 'framings' | 'days'; label: 'title' | 'label' | 'name' | 'flightNo' | 'number' | 'author' | 'text'; checked?: 'done'} | null; description: string;
  /** Small enough to share a Panel row with another half-width module. */
  half?: boolean}
export const PRESETS = {
  flight: {component: 'FlightPreset', data: flightData, choices: null,
    description: 'One flight: airline, flight number, status, both ends (airport code, time, date, city), duration, price and cabin. Use for a booked, found or tracked flight.'},
  hotel_list: {component: 'HotelListPreset', data: hotelListData, choices: {array: 'items', label: 'title'},
    description: 'Hotels or stays to choose from, one per page: photo, address, name, tags, rating and nightly price. recommended is the one to show first.'},
  weather: {half: true, component: 'WeatherPreset', data: weatherData, choices: null,
    description: 'Weather for one place: current temperature and condition, high/low, up to 7 forecast days and the source update time.'},
  order_item: {component: 'OrderItemPreset', data: orderItemData, choices: {array: 'options', label: 'label'},
    description: 'One product to order or reorder (coffee, a meal, an item): brand and store, product photo, tags, choosable options such as size, price lines and total.'},
  smart_home: {component: 'SmartHomePreset', data: smartHomeData, choices: null,
    description: 'Smart-home devices and their current states as tiles (lamp, thermostat, door, TV, speaker), with an optional live camera image.'},
  ride: {component: 'RidePreset', data: rideData, choices: {array: 'vehicles', label: 'name'},
    description: 'A ride (taxi, ride-hailing): provider, pickup and drop-off, an optional route map image, and vehicle classes with ETA and price to choose from.'},
  flight_list: {component: 'FlightListPreset', data: flightListData, choices: {array: 'items', label: 'flightNo'},
    description: 'Flights to choose from for one route and date: airline, flight number, departure and arrival times and airports, duration, stops and price.'},
  train_list: {component: 'TrainListPreset', data: trainListData, choices: {array: 'items', label: 'number'},
    description: 'Trains to choose from (e.g. 12306): train number, stations, times, duration, seat class, price and availability; transfers list their legs.'},
  product_list: {component: 'ProductListPreset', data: productListData, choices: {array: 'items', label: 'title'},
    description: 'Products to choose from in a shop or marketplace (e.g. Taobao): photo, title, shop, price, sales and delivery.'},
  place_list: {component: 'PlaceListPreset', data: placeListData, choices: {array: 'items', label: 'title'},
    description: 'Restaurants or places to choose from (e.g. Dianping): photo, name, rating and reviews, price per person, category, area and distance.'},
  food_order: {component: 'FoodOrderPreset', data: foodOrderData, choices: {array: 'items', label: 'title'},
    description: 'A food delivery order from one store: store photo, ETA and rating, the user\'s constraints, dishes to choose from, price lines, total, budget fit and address.'},
  price_watch: {component: 'PriceWatchPreset', data: priceWatchData, choices: null,
    description: 'One product compared across stores: product photo, how many prices are verified, each store\'s price and notes (lowest marked, pending ones), and a price alert.'},
  recommendation: {component: 'RecommendationPreset', data: recommendationData, choices: null,
    description: 'One recommendation (a dish, a place, an item) with a photo, the reason, the preferences it fits and up to three alternatives.'},
  poll: {component: 'PollPreset', data: pollData, choices: {array: 'options', label: 'title'},
    description: 'A group decision: the draft status and deadline, members with availability and preferences, and options to choose from with time and details.'},
  parcel: {component: 'ParcelPreset', data: parcelData, choices: null,
    description: 'Parcels to pick up today: name, pickup code (shown masked until tapped), station, deadline, urgency and whether it was picked up.'},
  recurring_plan: {component: 'RecurringPlanPreset', data: recurringPlanData, choices: null,
    description: 'A recurring order or plan (a weekday coffee): merchant, schedule and change, the item, today\'s status, the last order and the next reminder.'},
  bill_split: {component: 'BillSplitPreset', data: billSplitData, choices: null,
    description: 'A shared bill: members, cost categories and how each is split, the total, each person\'s share with paid marks, and who owes whom.'},
  photo_style: {component: 'PhotoStylePreset', data: photoStyleData, choices: {array: 'styles', label: 'name'},
    description: 'A camera or photo style: the original and the preview side by side, styles to choose from and the strength.'},
  camera_guide: {component: 'CameraGuidePreset', data: cameraGuideData, choices: {array: 'framings', label: 'label'},
    description: 'Composition guidance for a photo: the frame with a rule-of-thirds grid, the hint, the alignment status and framings to choose from (half, full body).'},
  video_translation: {component: 'VideoTranslationPreset', data: videoTranslationData, choices: null,
    description: 'A translated video: poster, position and status, the current bilingual caption and the subtitle list with the active line.'},
  meeting_notes: {component: 'MeetingNotesPreset', data: meetingNotesData, choices: null,
    description: 'Meeting notes: while recording, the elapsed time; when done, the title, time and attendees, decisions, and to-dos with owners and audio timestamps.'},
  briefing: {component: 'BriefingPreset', data: briefingData, choices: null,
    description: 'A scheduled briefing or digest: its schedule, sources, the latest items with source and time, and earlier editions.'},
  task_followup: {component: 'TaskFollowupPreset', data: taskFollowupData, choices: null,
    description: 'Work to follow up across apps (Slack, Linear): groups such as mine, overdue and waiting, each task\'s source, assignee and due time, and a missing-connection notice.'},
  music: {half: true, component: 'MusicPreset', data: musicData, choices: null,
    description: 'What is playing: artwork, title, artist, state and progress. Show only playback the player actually reported.'},
  message_digest: {component: 'MessageDigestPreset', data: messageDigestData, choices: {array: 'items', label: 'author'},
    description: 'Messages that need attention from one app (Slack, email), one per page: author, channel, time, text and a relevance tag.'},
  checklist: {half: true, component: 'ChecklistPreset', data: checklistData, choices: {array: 'items', label: 'text', checked: 'done'},
    description: 'A to-do list with done marks and progress; the user ticks rows on the card, and the ticked set is its selection.'},
  vehicle_status: {half: true, component: 'VehicleStatusPreset', data: vehicleStatusData, choices: null,
    description: 'A vehicle or device battery: charge level as a gauge, range and status.'},
  media_digest: {component: 'MediaDigestPreset', data: mediaDigestData, choices: null,
    description: 'New posts or photos from one app (Instagram) as a fanned stack with a one-line summary.'},
  itinerary: {component: 'ItineraryPreset', data: itineraryData, choices: {array: 'days', label: 'label'},
    description: 'A trip itinerary (Figma Panel Kyoto): a cover and date range, day tabs, each day\'s stops on a timeline with time, photo, note and warnings, and booking states.'},
  device: {component: 'DevicePreset', data: deviceData, choices: null,
    description: 'One device page (Figma Panel My Device): a large name over its photo, status pills such as Live or battery, and control tiles.'},
  app_group: {component: 'AppGroupPreset', data: appGroupData, choices: null,
    description: 'A row of related apps for a Panel (Figma Panel Kyoto: Hotel, Travel, Eat, Cash), each an icon and a name.'},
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
/** span places a module in a Panel grid: half shares a row with the next half module. */
const span = z.enum(['full', 'half']).optional();
const plain = <T extends z.ZodType>(data: T) => z.strictObject({text: z.string().optional(), data, span});
const choosable = <T extends z.ZodType>(data: T) => z.strictObject({text: z.string().optional(), data, span, options: z.array(choiceItem).optional(), selection: z.array(z.string()).nullish()});
const entry = <P extends z.ZodType>(name: PresetName, props: P) => ({props, slots: ['default'] as string[], description: `Preset ${name}: ${PRESETS[name].description} Children are its action buttons.`});
export const presetComponents = {
  FlightPreset: entry('flight', plain(flightData)),
  HotelListPreset: entry('hotel_list', choosable(hotelListData)),
  WeatherPreset: entry('weather', plain(weatherData)),
  OrderItemPreset: entry('order_item', choosable(orderItemData)),
  SmartHomePreset: entry('smart_home', plain(smartHomeData)),
  RidePreset: entry('ride', choosable(rideData)),
  FlightListPreset: entry('flight_list', choosable(flightListData)),
  TrainListPreset: entry('train_list', choosable(trainListData)),
  ProductListPreset: entry('product_list', choosable(productListData)),
  PlaceListPreset: entry('place_list', choosable(placeListData)),
  FoodOrderPreset: entry('food_order', choosable(foodOrderData)),
  PriceWatchPreset: entry('price_watch', plain(priceWatchData)),
  RecommendationPreset: entry('recommendation', plain(recommendationData)),
  PollPreset: entry('poll', choosable(pollData)),
  ParcelPreset: entry('parcel', plain(parcelData)),
  RecurringPlanPreset: entry('recurring_plan', plain(recurringPlanData)),
  BillSplitPreset: entry('bill_split', plain(billSplitData)),
  PhotoStylePreset: entry('photo_style', choosable(photoStyleData)),
  CameraGuidePreset: entry('camera_guide', choosable(cameraGuideData)),
  VideoTranslationPreset: entry('video_translation', plain(videoTranslationData)),
  MeetingNotesPreset: entry('meeting_notes', plain(meetingNotesData)),
  BriefingPreset: entry('briefing', plain(briefingData)),
  TaskFollowupPreset: entry('task_followup', plain(taskFollowupData)),
  MusicPreset: entry('music', plain(musicData)),
  MessageDigestPreset: entry('message_digest', choosable(messageDigestData)),
  ChecklistPreset: entry('checklist', choosable(checklistData)),
  VehicleStatusPreset: entry('vehicle_status', plain(vehicleStatusData)),
  MediaDigestPreset: entry('media_digest', plain(mediaDigestData)),
  ItineraryPreset: entry('itinerary', choosable(itineraryData)),
  DevicePreset: entry('device', plain(deviceData)),
  AppGroupPreset: entry('app_group', plain(appGroupData)),
  ListPreset: entry('list', choosable(listData)),
};

export const choiceBlockId = (presetId: string) => `${presetId}-choice`;

/** The entries a ticked preset (a checklist) starts with: those marked done in its data; null for any other preset. */
export function checkedChoices(name: PresetName, data: unknown): string[] | null {
  const choices: PresetDefinition['choices'] = PRESETS[name].choices;
  if (!choices?.checked || !data || typeof data !== 'object') return null;
  const entries = (data as Record<string, unknown>)[choices.array], field = choices.checked;
  return Array.isArray(entries) ? entries.filter(entry => entry && typeof entry === 'object' && (entry as Record<string, unknown>)[field] === true)
    .map(entry => (entry as {id?: unknown}).id).filter((value): value is string => typeof value === 'string') : [];
}

/** The item a choosable preset starts on: its recommendation, else the first entry. A ticked preset has none. */
export function defaultChoice(name: PresetName, data: unknown): string | null {
  const preset: PresetDefinition = PRESETS[name];
  if (!preset.choices || preset.choices.checked || !data || typeof data !== 'object') return null;
  const record = data as Record<string, unknown>, entries = record[preset.choices.array];
  const ids = Array.isArray(entries) ? entries.map(entry => (entry as {id?: unknown}).id).filter((value): value is string => typeof value === 'string') : [];
  const preferred = record[name === 'order_item' || name === 'photo_style' || name === 'camera_guide' || name === 'itinerary' ? 'selected' : 'recommended'];
  return typeof preferred === 'string' && ids.includes(preferred) ? preferred : ids[0] ?? null;
}
