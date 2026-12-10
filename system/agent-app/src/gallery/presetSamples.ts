/** Sample preset replies for the gallery and tests: content from the Figma frames and TAKU-555. */
import type {UiAction, UiBlock, UiRequest} from '../model/genui.ts';
import {PRESETS, choiceBlockId, type PresetDefinition, type PresetName} from '../model/presets.ts';

const empty = {type: 'text', value: null} as const;
const block = (id: string, patch: Partial<UiBlock>): UiBlock => ({id, kind: 'preset', title: '', text: '', value: empty, image: '', url: '', items: [], config: {}, ...patch});
const action = (id: string, label: string, style: UiAction['style']): UiAction => ({id, label, reply: label, style, actionRef: `sample-${id}`});

/** Sample content from the Figma frames (Conversation 300:862, Feed 1:1901, Panel 1:5821) and TAKU-555. */
export const SAMPLES: {name: PresetName; text: string; data: Record<string, unknown>; actions: UiAction[]}[] = [
  {name: 'flight', text: 'Done. Flight is booked.', actions: [action('detail', 'View detail', 'secondary')], data: {
    airline: 'Air Canada', flightNo: 'EK 801', status: 'Flight booked', duration: '13h 48m', price: '$580', cabin: 'Premium Economic',
    from: {code: 'YHZ', time: '23:00', date: 'Nov 2', city: 'Halifax'}, to: {code: 'KIX', time: '09:12', date: 'Nov 3', city: 'Kyoto'}}},
  {name: 'hotel_list', text: 'Here are the hotels I found for you.', actions: [action('read', 'Mark as read', 'secondary'), action('book', 'Book', 'primary')], data: {
    label: 'Hotels', items: [
      {id: 'cozy', title: 'Cozy Cabin', image: 'asset:feed/presets/sample-hotel.jpg', address: '1234 Rd, Kyoto, Japan', rating: '4.9', tags: ['2 Bedrooms', 'No Pets', 'Smoking free', 'Wifi'], price: '$280', unit: 'night'},
      {id: 'machiya', title: 'Gion Machiya', address: 'Higashiyama, Kyoto', rating: '4.7', tags: ['1 Bedroom', 'Garden'], price: '$240', unit: 'night'},
      {id: 'station', title: 'Station Hotel', address: 'Shimogyo, Kyoto', rating: '4.5', tags: ['Breakfast'], price: '$190', unit: 'night'},
    ]}},
  {name: 'weather', text: 'Here is the weather in San Francisco.', actions: [], data: {
    city: 'San Francisco', temp: '18°', condition: 'Partly cloudy', icon: 'partly-cloudy', high: '20°', low: '13°', updatedAt: 'Updated 09:30',
    forecast: [{day: 'Tue', icon: 'sun', high: '21°', low: '13°'}, {day: 'Wed', icon: 'partly-cloudy', high: '19°', low: '12°'}, {day: 'Thu', icon: 'cloud', high: '17°', low: '12°'},
      {day: 'Fri', icon: 'rain', high: '16°', low: '11°'}, {day: 'Sat', icon: 'sun', high: '20°', low: '12°'}]}},
  {name: 'order_item', text: 'Your usual is ready to order.', actions: [action('customize', 'Customize', 'secondary'), action('order', 'Order now', 'primary')], data: {
    brand: 'Starbucks', brandIcon: 'asset:feed/starbucks/logo.svg', store: 'Spring Garden Rd 5244',
    item: {name: 'Iced Latte', image: 'asset:feed/starbucks/iced-latte.webp', tags: ['2% Milk', '2 Shots', 'Espresso']},
    options: [{id: 'tall', label: 'Tall'}, {id: 'grande', label: 'Grande'}, {id: 'venti', label: 'Venti'}], total: '$5.5'}},
  {name: 'smart_home', text: 'Your home is all set.', actions: [action('lights', 'Turn off lights', 'primary')], data: {
    home: 'My Home', status: '5 Devices connected', camera: {image: 'asset:feed/home/wallpaper.jpg', live: true}, devices: [
      {id: 'lamp', name: 'Smart Lamp', icon: 'lamp', state: 'On', on: true}, {id: 'temp', name: 'Temperature', icon: 'thermostat', state: '18°', level: {value: 18, min: 10, max: 30}},
      {id: 'door', name: 'Smart Door', icon: 'door', state: 'Locked', on: true}, {id: 'tv', name: 'Smart TV', icon: 'tv', state: 'Off', on: false},
      {id: 'speaker', name: 'Marshall Speaker', icon: 'speaker', state: 'On', on: true}]}},
  {name: 'ride', text: 'A Comfort car can pick you up in 4 minutes.', actions: [action('edit', 'Change address', 'secondary'), action('request', 'Request ride', 'primary')], data: {
    provider: 'Uber', status: 'Waiting for you', origin: {label: 'Current location', address: 'Century Ave, Pudong, Shanghai'}, destination: {label: 'Home', address: 'Lujiazui, Pudong, Shanghai'},
    vehicles: [{id: 'comfort', name: 'Comfort', image: 'asset:feed/uber/car-uberx.webp', eta: '4 min', seats: '4 seats', price: '¥32–40', badge: 'Faster'},
      {id: 'x', name: 'UberX', image: 'asset:feed/uber/car-uberx.webp', eta: '6 min', seats: '4 seats', price: '¥26–31'}], recommended: 'comfort'}},
  {name: 'flight_list', text: 'Three nonstop flights on May 20.', actions: [action('book', 'Book this flight', 'primary')], data: {
    route: 'SFO → JFK', date: 'Tue, May 20', items: [
      {id: 'ua', flightNo: 'UA 1916', airline: 'United', from: 'SFO', to: 'JFK', depart: '09:40', arrive: '18:05', duration: '5h 25m', stops: 'Nonstop', price: '$289'},
      {id: 'b6', flightNo: 'B6 416', airline: 'JetBlue', from: 'SFO', to: 'JFK', depart: '13:15', arrive: '21:52', duration: '5h 37m', stops: 'Nonstop', price: '$254', note: 'Lowest'},
      {id: 'dl', flightNo: 'DL 707', airline: 'Delta', from: 'SFO', to: 'JFK', depart: '22:30', arrive: '06:58', arriveDay: '+1', duration: '5h 28m', stops: 'Nonstop', price: '$231'}]}},
  {name: 'train_list', text: 'Two good trains to Shanghai tomorrow.', actions: [action('buy', 'Buy ticket', 'primary')], data: {
    source: '12306', from: 'Beijing South', to: 'Shanghai Hongqiao', date: 'Oct 12', items: [
      {id: 'g1', number: 'G1', from: 'Beijing South', to: 'Shanghai Hongqiao', depart: '07:00', arrive: '11:29', duration: '4h 29m', seat: '2nd class', price: '¥662', availability: '21 left'},
      {id: 'g7', number: 'G7', from: 'Beijing South', to: 'Shanghai Hongqiao', depart: '09:00', arrive: '13:37', duration: '4h 37m', seat: '2nd class', price: '¥626', availability: 'Few left'}]}},
  {name: 'product_list', text: 'The coat you saved, from three shops.', actions: [action('open', 'Open in Taobao', 'primary')], data: {
    source: 'Taobao', query: 'Belted wool coat', items: [
      {id: 'a', title: 'Belted wool-blend trench coat, camel', shop: 'Official store', price: '¥899', sold: '2k+ sold', delivery: 'Free delivery · arrives Thu'},
      {id: 'b', title: 'Camel belted coat, double-breasted', shop: 'Overseas direct', price: '¥846', priceNote: '+¥40 shipping', sold: '600+ sold'}]}},
  {name: 'place_list', text: 'Dinner spots near SoMa for four.', actions: [action('reserve', 'Reserve', 'primary')], data: {
    source: 'Dianping', query: 'Dinner · SoMa', items: [
      {id: 'kazu', title: 'Kazu Modern Japanese', rating: '4.6', reviews: '892 reviews', price: '$48/person', category: 'Japanese', area: 'SoMa', distance: '0.6 km'},
      {id: 'oak', title: 'Oak & Ember', rating: '4.8', reviews: '1.2k reviews', price: '$52/person', category: 'American', area: 'SoMa', distance: '0.9 km', note: 'Vegetarian options'}]}},
  {name: 'food_order', text: 'Lunch under ¥30, not spicy, to the office.', actions: [action('switch', 'Try another', 'secondary'), action('order', 'Place order', 'primary')], data: {
    store: {name: 'Garden Chicken Rice', eta: '30 min', rating: '4.8 · 800+ monthly'}, status: 'Confirm', constraints: ['≤ ¥30', 'Not spicy', 'To office'],
    items: [{id: 'hainan', title: 'Hainan chicken rice', note: 'Classic pick', price: '¥24'}, {id: 'pepper', title: 'Black pepper beef rice', note: 'Popular', price: '¥26'}],
    lines: [{label: 'Hainan chicken rice', amount: '¥24'}, {label: 'Delivery', amount: '¥4'}], total: '¥28', withinBudget: true, address: 'Office (address to confirm)'}},
  {name: 'price_watch', text: 'Three of four prices are verified.', actions: [action('keep', 'Keep tracking', 'primary'), action('pause', 'Pause', 'secondary')], data: {
    product: {title: 'The coat you saved last week'}, checked: '3/4',
    offers: [{id: 'a', merchant: 'Store A', kind: 'Official store', price: '$149', note: 'Tax and shipping included', lowest: true},
      {id: 'b', merchant: 'Store B', kind: 'Overseas direct', price: '$159', note: '+$12 shipping'},
      {id: 'c', merchant: 'Store C', kind: 'Official store', price: '$155'}, {id: 'd', merchant: 'Store D', kind: 'Individual seller', pending: true, note: 'Checking…'}],
    alert: {threshold: 'Alert below $145', enabled: true, note: 'When any verified landed price drops below $145'}}},
  {name: 'recommendation', text: 'Something light but warm and crispy.', actions: [action('more', 'Another idea', 'secondary'), action('eat', 'Have this', 'primary')], data: {
    label: "Today's pick", headline: 'Light, but hot and crispy', tags: ['No soup', 'Less oil', 'Hot', 'Crispy'],
    pick: {title: 'Roast chicken with greens', reason: 'Roasted with little oil and served with fresh vegetables.'},
    alternatives: [{id: 'salmon', title: 'Salmon salad'}, {id: 'chicken', title: 'Crispy chicken plate'}]}},
  {name: 'poll', text: 'The poll is ready to share.', actions: [action('source', 'See the chat', 'secondary'), action('share', 'Share poll', 'primary')], data: {
    title: 'Saturday dinner for four', status: 'Draft', deadline: 'Fri 18:00', meta: 'SoMa · $50 per person',
    members: [{name: 'Me', availability: 'Going', pref: 'No beef'}, {name: 'Maya', availability: 'Going', pref: 'Spicy'}, {name: 'Leo', availability: 'No reply', pref: 'Vegetarian'}, {name: 'Jun', availability: 'Going'}],
    options: [{id: 'oak', title: 'Oak & Ember', meta: 'American · 4.8 (1.2k)', time: 'Sat 19:00'}, {id: 'kazu', title: 'Kazu Modern Japanese', meta: 'Japanese · 4.6 (892)', time: 'Sat 20:00'}],
    confirmed: '2 of 4 confirmed from the group chat', recommended: 'oak'}},
  {name: 'parcel', text: 'Two parcels arrived today.', actions: [action('codes', 'Pickup details', 'secondary')], data: {
    title: '2 parcels today', subtitle: 'Pick them up before they time out', items: [
      {id: 'shoes', name: 'Running shoes', code: '378612', station: 'Sunshine Garden station', carrier: 'Cainiao', deadline: 'By 18:00', urgent: true},
      {id: 'books', name: 'Two books', code: '524409', station: 'Sunshine Garden station', carrier: 'Cainiao', deadline: 'By 20:00', picked: true}]}},
  {name: 'recurring_plan', text: 'Your weekday coffee is set for 09:00.', actions: [action('later', 'Later', 'secondary'), action('now', 'Order now', 'primary')], data: {
    merchant: 'Studio North', label: 'Coffee plan', schedule: 'Weekdays · 09:00', changed: 'Changed from 08:50',
    item: {name: 'Oat latte', image: 'asset:feed/starbucks/iced-latte.webp', note: 'Confirm before each order'},
    today: {status: 'Waiting for you', note: 'Usually reminds you at 09:00'}, last: 'Yesterday · Completed', next: 'Tomorrow 09:00 · Weekdays'}},
  {name: 'bill_split', text: 'Here is how Saturday splits.', actions: [action('request', 'Send requests', 'primary')], data: {
    title: 'Saturday · SoMa · 4 people', meta: 'Dinner · Mar 9', budget: '$50 per person',
    members: [{name: 'Me'}, {name: 'Maya'}, {name: 'Leo'}, {name: 'Jun'}],
    costs: [{label: 'Food', amount: '$144', rule: 'Split four ways · $36 each'}, {label: 'Drinks', amount: '$24', rule: 'Maya and Jun · $12 each'}],
    total: '$168', shares: [{id: 'me', name: 'Me', amount: '$36', note: 'Food'}, {id: 'maya', name: 'Maya', amount: '$48', note: 'Food + drinks', paid: true},
      {id: 'leo', name: 'Leo', amount: '$36', note: 'Food'}, {id: 'jun', name: 'Jun', amount: '$48', note: 'Food + drinks'}],
    summary: 'Owed to Maya: $120 in total'}},
  {name: 'photo_style', text: 'Black and white at 70%.', actions: [action('shoot', 'Take photo', 'secondary'), action('apply', 'Apply style', 'primary')], data: {
    source: 'asset:feed/presets/sample-hotel.jpg', styles: [{id: 'warm', name: 'Warm film'}, {id: 'mono', name: 'Black & white'}], selected: 'mono', strength: '70%'}},
  {name: 'camera_guide', text: 'Step back to keep the stairs in the frame.', actions: [action('shoot', 'Take photo', 'primary')], data: {
    image: 'asset:feed/presets/sample-hotel.jpg', hint: 'Step back · keep the stairs', status: 'Align', framings: [{id: 'half', label: 'Half'}, {id: 'full', label: 'Full'}], selected: 'full'}},
  {name: 'video_translation', text: 'Translating the travel video.', actions: [action('open', 'Open video', 'secondary')], data: {
    title: 'Travel diary', duration: '03:21', poster: 'asset:feed/home/wallpaper.jpg', position: '00:42', status: 'Translating',
    current: {source: 'We can start here.', translated: '我们可以从这里开始。'},
    subtitles: [{time: '00:18', source: 'The view here is amazing.', translated: '这里的风景真棒。'}, {time: '00:42', source: 'We can start here.', translated: '我们可以从这里开始。', active: true}]}},
  {name: 'meeting_notes', text: 'Notes from the product review.', actions: [action('share', 'Share notes', 'primary')], data: {
    state: 'done', title: 'Office product requirements', meta: 'Wed, Jun 12 · 14:00–15:00 · 5 people',
    decisions: ['Ship the export feature in the June release', 'Keep the free plan limit at 3 projects'],
    todos: [{id: 'spec', text: 'Write the export spec', assignee: 'Zhang', status: 'To confirm', at: '04:12'}, {id: 'design', text: 'Update the pricing page', assignee: 'Li', at: '08:35'}]}},
  {name: 'briefing', text: "Today's briefing is ready.", actions: [action('pause', 'Pause briefing', 'secondary')], data: {
    title: 'Daily briefing', schedule: 'Every day 08:00 · local time', status: 'On',
    sources: [{name: 'X', note: 'Selected posts'}, {name: 'Figma Blog', note: 'Official blog'}],
    items: [{id: 'a', title: 'A more visual way to collaborate on design is emerging', time: '2 h ago', source: 'Figma Blog'},
      {id: 'b', title: 'New growth for the creator economy', time: '5 h ago', source: 'X'}], history: ['4/21', '4/20', '4/19']}},
  {name: 'task_followup', text: 'Here is what needs you across Slack and Linear.', actions: [action('connect', 'Connect Slack', 'primary')], data: {
    title: 'Follow-ups', subtitle: 'From Slack and Linear', total: '20', groups: [
      {label: 'Needs me', tone: 'info', tasks: [{id: 'a', title: 'Review the onboarding copy', app: 'Slack', ref: '#product', assignee: 'YL', due: 'Today 17:00'}]},
      {label: 'Overdue', tone: 'alert', tasks: [{id: 'b', title: 'Fix the export crash', app: 'Linear', ref: 'ENG-142', assignee: 'ZZ', due: '3 days ago', overdue: true}]}],
    notice: {app: 'Slack not connected', text: 'Connect Slack to sync your tasks from it'}}},
  {name: 'music', text: 'Playing on your speaker.', actions: [action('pause', 'Pause', 'secondary')], data: {
    title: 'The Visit', artist: 'Agar Agar', state: 'playing', app: 'Spotify', elapsed: '2:22', remaining: '-1:48', progress: 0.57}},
  {name: 'message_digest', text: 'Two messages need you.', actions: [action('task', 'Add to tasks', 'secondary'), action('reply', 'Reply', 'primary')], data: {
    app: 'Slack', icon: 'asset:feed/slack/logo.svg', items: [
      {id: 'm1', author: 'Maya', time: '10:24', channel: '#design', text: 'Can you check the new onboarding flow before 3pm? @You', tag: 'Relevant'},
      {id: 'm2', author: 'Leo', time: '09:58', channel: '#eng', text: 'The release branch is cut; please review the changelog.'}]}},
  {name: 'checklist', text: "Today's list.", actions: [], data: {
    title: 'Today', items: [{id: 'a', text: 'Book the hotel', done: true}, {id: 'b', text: 'Pay electricity bill', done: true}, {id: 'c', text: 'Call the dentist', done: false}, {id: 'd', text: 'Pick up parcels', done: false}]}},
  {name: 'vehicle_status', text: 'Your car is at 31%.', actions: [action('charge', 'Find a charger', 'primary')], data: {
    name: 'Model Y', level: 0.31, levelText: '31%', range: '102 km range', status: 'Parked · Locked'}},
  {name: 'media_digest', text: 'New posts from people you follow.', actions: [], data: {
    app: 'Instagram', summary: '3 new posts from friends since this morning', images: ['asset:feed/presets/sample-hotel.jpg', 'asset:feed/home/wallpaper.jpg', 'asset:feed/presets/flight-sky.jpg']}},
  {name: 'itinerary', text: 'Your Kyoto plan is ready.', actions: [action('edit', 'Edit this day', 'secondary')], data: {
    title: 'Kyoto', dateRange: 'Nov 2 to 6', cover: 'asset:feed/presets/sample-hotel.jpg', selected: 'd2', days: [
      {id: 'd1', label: 'D1', date: 'Nov 2', stops: [{time: '15:00', title: 'Check in at Cozy Cabin', note: 'Near Kyoto Station'}]},
      {id: 'd2', label: 'D2', date: 'Nov 3', stops: [{time: '09:00', title: 'Kiyomizu-dera', note: 'Temple visit, autumn leaves', image: 'asset:feed/presets/sample-hotel.jpg'},
        {time: '13:00', title: 'Gion', note: 'Walk Hanamikoji Street'}, {time: '18:00', title: 'Pontocho', note: 'Dinner by the river', warning: 'Reservation not confirmed'}]},
      {id: 'd3', label: 'D3', date: 'Nov 4', stops: [{time: '08:30', title: 'Fushimi Inari', note: 'Go early to avoid crowds'}]}],
    bookings: [{kind: 'Hotel', title: 'Cozy Cabin · Nov 2', status: 'Confirmed'}, {kind: 'Dinner', title: 'Pontocho · Nov 3', status: 'Pending'}]}},
  {name: 'device', text: 'Your robot dog is online.', actions: [action('settings', 'Settings', 'secondary'), action('walk', 'Start walk', 'primary')], data: {
    name: 'Robot Dog', subtitle: 'Living room', status: [{label: 'Live', tone: 'green'}, {label: '64%'}, {label: 'Locked'}],
    tiles: [{id: 'lamp', name: 'Smart Lamp', state: 'On', icon: 'lamp'}, {id: 'tv', name: 'Smart TV', state: 'Off', icon: 'tv'}]}},
  {name: 'app_group', text: 'Apps for this trip.', actions: [], data: {
    title: 'Kyoto · Nov 2 to 6', apps: [{name: 'Hotel'}, {name: 'Travel'}, {name: 'Eat'}, {name: 'Cash'}]}},
  {name: 'list', text: 'Three ways home tonight.', actions: [action('choose', 'Book this ride', 'primary')], data: {
    app: 'Rides', heading: 'Home · 12 min', items: [
      {id: 'comfort', title: 'Comfort', subtitle: 'Roomier car · 4 min away', value: '$32–40', valueNote: 'Estimate'},
      {id: 'shared', title: 'Shared', subtitle: 'Up to 2 stops · 7 min away', value: '$18', valueNote: 'Estimate'},
      {id: 'black', title: 'Black', subtitle: 'Premium · 9 min away', detail: 'Leather seats, bottled water', value: '$61'}],
    recommended: 'comfort'}},
];

export function sampleRequest({name, text, data, actions}: typeof SAMPLES[number]): UiRequest {
  const id = name.replace(/_/g, '-'), choices = (PRESETS[name] as PresetDefinition).choices;
  const entries = choices ? (data[choices.array] as {id: string}[] | undefined) ?? [] : [];
  const blocks = [block(id, {text, data, config: {preset: name}})];
  // As the broker mirrors it: a checklist's choice is multiple, each item holding its done mark.
  const checked = choices?.checked;
  if (choices && entries.length) blocks.push(block(choiceBlockId(id), {kind: 'choices', config: checked ? {multi: true} : {}, items: entries.map(entry => ({
    id: entry.id, label: String((entry as Record<string, unknown>)[choices.label]), detail: '', url: '', image: '', icon: '',
    value: checked ? {type: 'boolean' as const, value: (entry as Record<string, unknown>)[checked] === true} : empty}))}));
  return {version: 2, key: `gallery-${id}`, mode: 'card', title: '', summary: '', blocks, actions};
}

/** A Panel page of several modules (Figma Panel Kyoto 1:5124), each a sample with its span. */
export function samplePanel(modules: {name: PresetName; span?: 'full' | 'half'}[]): UiRequest {
  const blocks: UiBlock[] = [], actions: UiAction[] = [];
  for (const {name, span} of modules) {
    const sample = SAMPLES.find(item => item.name === name)!, single = sampleRequest(sample);
    const moduleActions = single.actions.map(a => ({...a, id: `${single.blocks[0].id}-${a.id}`}));
    blocks.push({...single.blocks[0], text: '', config: {...single.blocks[0].config, span: span ?? 'full', actions: moduleActions.map(a => a.id)}}, ...single.blocks.slice(1));
    actions.push(...moduleActions);
  }
  return {version: 2, key: 'gallery-panel', mode: 'panel', title: 'Kyoto', summary: '', blocks, actions};
}
