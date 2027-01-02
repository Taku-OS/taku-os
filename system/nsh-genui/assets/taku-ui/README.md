# taku-ui

The Taku design system for NSH TSX projects compiled on the phone. Import from `"taku-ui"`; it is part of the
device's fixed dependency set. `index.d.ts` has every component's props, `tokens.json` every token.

| Component | Use it for |
|---|---|
| `TakuSurface` | The root. Its inset and background fit the surface that shows the project, and text inside takes its color. |
| `TakuCard` | The plain card. `title`, `icon` and `trailing` are one small quiet row; the content is the headline. `title` and `icon` can name the source the data is from; `icon` takes a picture you import, too. In the Feed and in Chat the host draws the frame, and inside another card there is none, so cards are never nested. `tone="accent"` fills it with the brand color for the one thing that cannot wait. |
| `TakuSceneCard` | A card that shows a place: `scene="sky"` (a photograph, day in light and a starry night in dark), `"sunset"`, `"emerald"`, `"aurora"`. Its `title`, `icon` and `trailing` stand on the scene. |
| `TakuGlassFrame` | The frosted frame in a scene card, for its facts. `footer` is the brighter band along the bottom: a price or gate and one `secondary` button. |
| `TakuRoute` | A flight, train or ride: `from` and `to` with `code`, `label` (or `city`, `name`), `time`, `date`; `carrier`, whose mark leads the title row, or a `logo` of your own; `number`, `duration`, `booked` (what is settled in words, or `true`), `status`, `meta` for a seat or a booking, and `progress` once it is under way. Leave out a time that is not known: the code is the large line then. `variant="card"` is the whole scene card with `fact` and `action`, or `times` to choose a departure in it, `"tile"` a square for half the width, `"pill"` one line, led by a plane or your `leading`; without one, only the two ends and the arc. Never redraw a trip from text. `carrier` is the airline's or line's own name and is left out when unknown, never "Flight" or "航班". Look the times up first. When there is a real next step, offer it: `times` for real departures to choose from, else an `action`. An itinerary that only informs has neither, and no button. |
| `TakuChange` | Something that is now something else, `from` and `to`: a gate, a price, a time. The first time it is shown, the new value turns from the old one. On a `TakuCard tone="accent"` when it cannot wait. |
| `TakuMetric` | The number the card is about: `value`, a small `unit` on its baseline ("/200 GB"), `size="xl"` for a card that is only this, `"sm"` in a half-width card, `"xs"` with `align="center"` for one of four in a two by two. A new value turns digit by digit; `mode="continuous"` counts through for what is measured. |
| `TakuRollingNumber`, `TakuTextRoll` | The same turn for a number and for a short code or word (`C52` to `C48`) in text of your own; `class` sets the text. A number follows a `TakuSlider` by itself, without a turn and with the same room for every digit, so what is beside it stands still; set `live` while a gesture of your own changes it. |
| `TakuSegmentedBar` | How a whole divides, as blocks in a tray at its full height of 64, never a thin bar with a legend: `segments`, `total` (what is left is hatched), `legend`. `variant="ticks"` is a fine scale for one share. |
| `TakuRingGauge` | One share of a whole as a ring with its number inside, colored by how much there is; `variant="half"` is an arch, above a button. |
| `TakuRings` | Up to three goals of one day, each a ring in the next, beside their numbers: `rings` with a `value` from 0 to 100, a `label` for a screen reader and an `icon` at the start (`flame`, `run`, `stand`). The first is the outer one, in the brand color. |
| `TakuDotTrend` | How one measure went, as a line of dots: `values` in order, the last one now. `min` and `max` hold the rows still where new values come in. Below a `TakuMetric size="sm"` it is a card of half the width. |
| `TakuRangeScale` | Where a score stands between bad and good, as strokes from red to green: `value`, `min`, `max`, `labels` for the ends. `good="low"` for a noise or a risk, `good="none"` for a scale that is neither. The number stands above it. |
| `TakuDotGrid` | Progress as dots, `value` of `total`: days, sessions, pages. The last one done takes the brand color. |
| `TakuMatrixCell` | One dot of a grid the user fills in: habits by day, seats, slots. `tone="brand"` marks today, checked or not. Never a grid of buttons. |
| `TakuDotGlyph` | One large sign made of dots. Weather: `sun`, `partly-cloudy`, `cloud`, `rain`, `snow`, `bolt`, `wind`, `fog`, `moon` (a clear night), `sunrise`, `sunset`. Health: `sleep`, `heart`, `focus`. Home: `humidity`, `leaf` (air), `flame` (heating), `energy`, `lamp`, `air-conditioner`. Sports: `ball`, `golf`, `hockey`, `racing`, `trophy`, `run`, `walk`. Trips: `plane`, `train`, `car`, `pin`. The rest: `file`, `lock`, `quote` (a summary). A charge is `power-low`, `power-medium` or `power-high`, each in its own color, or a `bolt` with an exact `level`. Leads a pill, stands beside a large number or in the weather sentence. For a sign that has no name give `rows` in place of `name`, written as the design draws its own: nine rows of nine characters for a sign with a dot or a stroke in the middle, ten of ten for one with paired columns or a gap there, never nine one way and ten the other; `"#"` is a dot and `"."` none. A dot is 3 wide and the next one 4 further, in a frame of 40. One plain silhouette: a chart is not a sign. |
| `TakuIcon`, `TakuPlane` | A 16 high glyph for a title row, the one that means the subject: a trip (`plane`, `train`, `car`, `map`, `locate`, `home`, `bed`), food and shops (`utensils`, `coffee`, `bag`), an order on its way (`chef-hat`, `package`, `truck`, `home`), money (`wallet`, `coins`, `budget`, `tag`), time and tasks (`check`, `checklist`, `calendar`, `clock`, `hourglass`, `bell`), health (`dumbbell`, `run`, `stand`, `heart`, `droplet`, `flame`), weather (`sun`, `moon`, `cloud`, `bolt`, `leaf` for the air), media (`book`, `music`, `photos`, `play`, `pause`, `skip-back`, `skip-forward`, `waveform`, `earbuds`), a post (`heart`, `comment`, `send`), the rest (`sliders`, `sparkles` for what Taku does, `file-attachment`, `lock`, `wifi`, `arrow-right`, `arrow-up-right`, `close`). Any other name draws nothing. `TakuPlane` is the airliner that leads a pill about a flight. |
| `TakuBrandMark` | The mark of an airline, a shop or a service by its `name` ("Slack", "Google Calendar", "Figma", "Instagram"), for a card's `icon`; one that is not known gets its first letters. `size` is 16 unless you say so. |
| `TakuStatRow` | A list of amounts: names on the left edge, values on the right, with an optional thin `progress`. |
| `TakuListRow` | One of a list that is more than an amount, on a ground of its own. What it is given decides its form: with `body` a message (`title` is who, `meta` when, `trailing` where, `flag` why it is shown), with an imported photograph as `leading` a stop with a large picture (`tag="Day 1"`, `detail`), else a line such as a meeting, which gets an arrow with `onPress`. `step` and `steps` number the rows of an order along a rail; stack those without a gap. |
| `TakuAvatars` | Who is in it, or where it is from: `items` with a `name` and an imported `image`, overlapping; more than four are counted. Without a picture a known service has its mark and anybody else their first letters. `size={16}` for sources, the first of which is in front, `size={32} shape="square"` for the sender of a message. |
| `TakuSteps` | Where an order, an application or a repair is on its way: two to five `items` with a `label` and an `icon`, and `current`, counted from 0; `items.length` when all are done. |
| `TakuCheckRow` | One line of a list to tick, `label`, `checked`, `onChange={({ checked }) => ...}`: what is done is struck through. Below the last one `TakuProgress` with `value={done} max={total} height={8} tone="positive"`. |
| `TakuWeekStrip` | One week of a calendar: seven `days` with a `label`, a `date` and `marked` where something is on, `selected` for today, `onChange={({ index }) => ...}` to choose one. |
| `TakuPhotoStack` | Two or three posts or pictures as prints on a pile: `items` with an imported `image`, a `name`, an `avatar` and a `footer`. The first is in front; one that is pressed comes forward. |
| `TakuCover` | What music comes in: `name` and an imported `image` as a sleeve with its record half out, or with `record` the record itself, which turns while `playing`. |
| `TakuCoverText` | Words on a photograph, the design's CoverText: an imported `image`, a `meta` line, the `title` and a `detail`, at 14, 24 and 14, white, 16 from the edges. The photo stays sharp above and gradually blurs toward the caption. Omit `shade` for photos. On device the compiler samples the bottom 40% of the original JPEG, PNG, WebP or GIF before cropping, so square and wide covers share a tint for the 40% to 62% gradient. Set `shade` (e.g. `"#7A5C3E"`) only to override that tint. A vector or unavailable sample falls back to a neutral wash. On shader-capable devices only, an exceptionally bright caption area gets extra dimming based on six samples of the blurred picture. It fades in between 88% and 96% average sRGB luma. Ordinary photos retain their tonal range, so local white-text contrast can fall below 4.5:1. Four to three unless `class` says otherwise (`"aspect-square"` for half the width); `onPress` opens what it is about. In the Feed publish a card that is only this with `layout.surface: "media"`. |
| `TakuPill` | One line of state, 64 high, with a `leading` sign and a `trailing` value ("23°") or control. A Feed card published as a control closes around it. |
| `TakuMotion` | Brings its content in once. Give groups a `delay` of 0, 40, 80 to arrive in order. |
| `TakuButton` | An action, 40 high. The default `primary`, black in light and white in dark, for the one the card is for, `secondary` or `ghost` for the rest, `destructive` for a loss, `brand` only for what cannot wait. `loading` while it runs; `compact` in a dense row. `icon` stands before the label, and `iconOnly` makes it a round button of the icon alone. Two share a row in equal halves, each in a `<View class="flex-1">`, the secondary one on the left. On glass `secondary`. There is no `"default"`: leave `variant` out. |
| `TakuPressable` | Any shape of your own that answers a press as the buttons do; `size` is `card`, `tile` or `control`. |
| `TakuChip` | One choice of a few, with `selected`. |
| `TakuTabs`, `TakuSegmented` | Two to four views of the same thing over the full width; two to five short options, each as wide as its word. One fill slides to the chosen one. |
| `TakuInput` | A line of text, with `label` and `error`. |
| `TakuSwitch` | A setting that takes effect at once: `checked`, `onChange={({ checked }) => ...}`, `label`. |
| `TakuSlider`, `TakuProgress` | A value in a range the user sets, with the `TakuMetric` it changes above it: `value`, `min`, `max`, `step`, `onChange={({ value }) => ...}`. It goes with the finger at every pixel and comes to rest on a step; save in `onChangeEnd`. How far something is: `value` from 0 to 100, or `value` of `max` (`value={1} max={3}`), with `tone` and `height`. |
| `TakuBadge` | An exceptional state: `tone="warning"`, `"destructive"`, ... |
| `TakuKeyValue`, `TakuSectionHeader`, `TakuDivider`, `TakuEmptyState` | Facts, a group's title, a separation space cannot make, nothing to show. |
| `TakuDialog` | A decision that cannot be undone. |

## Styling your own views

Write `class="..."`; NSH has no `className`. Classes read the design system's tokens and follow light and dark by themselves.

- **Type:** `font-display` (Space Grotesk) for the one large number or code, with `tracking-tight`; it has one weight, so size it
  and do not embolden it, and its `tabular-nums` 1 has a foot, so leave that to small figures in columns. Everything else is Hanken Grotesk without a class. `font-mono` for identifiers.
- **Text:** `text-xs` 12, `text-sm` 14, `text-base` 16, `text-xl` 20, `text-3xl` 28, `text-5xl` 40, `text-6xl` 48, with
  `font-medium` or `font-semibold`. `text-foreground` for content, `text-muted-foreground` for the rest.
- **Surfaces:** `bg-muted` with `rounded-md` to `rounded-xl` for a part that stands apart inside a card, `bg-secondary` for a control, `border-border` for a hairline.
- **Scene:** the parts of `TakuSceneCard` for a drawing of your own: `bg-scene-glass-fill` with `border border-scene-glass-rim`, `bg-scene-glass-inner`
  for the band, and `token("scene-sky-high")`, `-middle`, `-low` for a gradient. The text on a scene keeps its usual classes.
- **Signal:** `bg-accent` with `text-accent-foreground` for the one thing that matters now. `bg-status-positive`,
  `bg-status-warning`, `bg-status-critical` and `text-labels-destructive` only say a state.
- **Space:** `gap-1` inside a control, `gap-2` between related items, `gap-4` between groups. **Corners:** `rounded-md`,
  `rounded-lg`, `rounded-xl`, `rounded-full`; an inner corner is the outer one minus the padding.
- **Where no class goes** (a Canvas, a chart's `fill`): `token("chart-1")` to `token("chart-5")` from `"nsh"`, or `TakuTokens`.

## Your own drawings and motion

The components are a start. When the user wants a look of their own, build it: `Canvas` for any drawing, `Plot` from
`"nsh/base/plot"` for charts, `TakuPressable` to make any shape pressable.

- **What the components do by themselves:** a press gives in 90 ms and is back in 190; a changed number or code turns; the fill of
  `TakuSegmented` slides; a route is drawn and dots light up one after the other, once, when a new card is first seen. Only give them the new value.
- **A state change:** `class="transition-all duration-200 ease-out"`.
- **An entrance:** `TakuMotion`. **An accent:** `const m = createMotion()` with `style={m.style}`, then `m.play("shake")`.
- **A value that moves:** `const x = createAnimatedValue(0)`, bound in a `style` or used as a number in a Canvas, then `x.spring(1)` or
  `x.timing(1, { duration: 300 })`. **A layout that changes:** `LayoutAnimation.easeInEaseOut()` before the change.

All of it runs on the UI thread. Move `transform`, `opacity` and `clipPath`. Most changes take 200 to 350 ms, a drawing that unfolds up to
640; a small overshoot lands what springs. An entrance or a demonstration plays once: `host.params.entered` is true when this card has been
seen before. `host.params.onScreen` is false while the card is only prepared, on the page next to the one the user is on; the event
`taku.onScreen` says when it is seen. Only what is going on now may loop. Use `reduceMotion()` to put a value you drive yourself where it ends.

## What the user sets has to last

A card is mounted again whenever its surface comes back to it. The host keeps the last `state` a project reported and gives it
back as `host.params.state`: read it once at the start, and report after every change. That holds in Chat, on a Panel and on
an ordinary Feed card, until the card is published with another `params.state`.

## Example

A Panel about something with several sides: a card for each, all from the same signal.

```tsx
import { host, mount, signal, Text, View } from "nsh";
import { TakuCard, TakuDotGrid, TakuIcon, TakuMatrixCell, TakuMetric, TakuRingGauge, TakuSurface } from "taku-ui";

const HABITS = ["Run", "Read", "Sleep early"];
const DAYS = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"];
const TODAY = 3;

function App() {
  const saved = host.params?.state as { done?: string[] } | undefined;
  const done = signal(saved?.done ?? []);
  const isDone = (habit: string, day: string) => done().includes(`${habit} ${day}`);
  const toggle = (cell: string) => {
    done.update((all) => (all.includes(cell) ? all.filter((other) => other !== cell) : [...all, cell]));
    void host.call("taku.state", { state: { done: done() }, operations: [] });
  };
  const today = () => HABITS.filter((habit) => isDone(habit, DAYS[TODAY]!)).length;
  return (
    <TakuSurface class="gap-3">
      <TakuCard title="This week" icon={<TakuIcon name="calendar" />}>
        <TakuMetric value={done().length} unit={`/${HABITS.length * DAYS.length} times`} />
        <TakuDotGrid value={done().length} total={HABITS.length * DAYS.length} columns={7} accessibilityLabel="Times this week" />
      </TakuCard>
      <TakuCard title="Habits" icon={<TakuIcon name="checklist" />}>
        {HABITS.map((habit) => (
          <View class="gap-1">
            <Text class="text-sm text-muted-foreground">{habit}</Text>
            <View class="flex-row justify-between">
              {DAYS.map((day, index) => (
                <TakuMatrixCell
                  label={day.slice(0, 2)}
                  tone={index === TODAY ? "brand" : "primary"}
                  checked={isDone(habit, day)}
                  accessibilityLabel={`${habit} ${day}`}
                  onPress={() => toggle(`${habit} ${day}`)}
                />
              ))}
            </View>
          </View>
        ))}
      </TakuCard>
      <TakuCard title="Today" icon={<TakuIcon name="flame" />}>
        <TakuRingGauge value={(today() * 100) / HABITS.length} label={`${today()} of ${HABITS.length}`} />
      </TakuCard>
    </TakuSurface>
  );
}

mount(App);
```

## Cards put together

No component is a whole card: these are the same few parts, in a `TakuCard`.

The weather now is one sentence, its numbers in the display face and its other words quieter:

```tsx
<TakuCard title="Halifax" icon={<TakuIcon name="locate" />} trailing="10 min ago">
  <Text class="font-display text-5xl tracking-tighter">
    <Text class="text-accents-brand">23°</Text>
    <Text class="font-sans text-4xl tracking-tight text-muted-foreground"> now, feels </Text>19° <TakuDotGlyph name="rain" tone="brand" />{"\n"}rain
    <Text class="font-sans text-4xl tracking-tight text-muted-foreground"> from </Text>3 pm
  </Text>
  <View class="flex-row justify-between">
    <Text class="text-sm text-muted-foreground">High 24°</Text>
    <Text class="text-sm text-muted-foreground">Low 14°</Text>
  </View>
</TakuCard>
```

A message, with what can be done about it:

```tsx
<TakuCard title="Slack" icon={<TakuBrandMark name="Slack" />} trailing="Message 2/3">
  <TakuListRow flag="Relevant" title="Mary" meta="10:42 AM" trailing="#Product" body={message}
    leading={<TakuAvatars items={[{ name: "Mary", image: mary }]} size={32} shape="square" />} />
  <View class="flex-row gap-2">
    <View class="flex-1"><TakuButton variant="secondary" label="Add to tasks" onPress={add} /></View>
    <View class="flex-1"><TakuButton icon="sparkles" label="Reply" onPress={reply} /></View>
  </View>
</TakuCard>
```

An order on its way:

```tsx
<TakuCard title="Ramen Zen" icon={<TakuIcon name="locate" />} trailing="Order 77">
  <Text class="font-display text-2xl tracking-tighter">Arriving in <Text class="text-accents-brand">8</Text> min</Text>
  <TakuSteps current={2} items={[{ label: "Cooking", icon: "chef-hat" }, { label: "Packed", icon: "package" }, { label: "On the way", icon: "truck" }, { label: "Home", icon: "home" }]} />
</TakuCard>
```

A flight, with real departures to choose from (`index` counts in `times`; the choice also changes `number` and `duration` to that departure's):

```tsx
<TakuRoute variant="card" carrier="ANA" number="NH 15" duration="1h 15m" booked="Checked in"
  from={{ code: "HND", label: "Tokyo Haneda", time: "08:10" }} to={{ code: "ITM", label: "Osaka Itami", time: "09:25" }}
  fact={{ value: "$580", label: "Premium" }}
  times={[{ from: "08:10", to: "09:25", label: "Morning" }, { from: "13:40", to: "14:55", label: "Afternoon" }]}
  onChoose={({ index }) => choose(index)} />
```

A story, on its photograph:

```tsx
<TakuCoverText image={cover} accessibilityLabel="A street in Gion at dusk"
  meta="Kyoto" title="Gion at dusk" detail="Tea at 15:00, then the lanterns" onPress={open} />
```

A sign there is no name for, beside its number:

```tsx
<View class="flex-row items-center gap-3">
  <TakuDotGlyph size={64} rows={["....#....", "...###...", "..#####..", ".#######.", "#########", ".#######.", "..#####..", "...###...", "....#...."]} />
  <TakuMetric value={41} unit="carats" />
</View>
```

A measure with its trend, half as wide as the card:

```tsx
<TakuCard title="Heart rate" icon={<TakuIcon name="heart" />}>
  <TakuMetric size="sm" value={72} unit="BPM" />
  <TakuDotTrend values={readings()} min={50} max={110} accessibilityLabel="Heart rate, the last 20 readings" />
</TakuCard>
```

A score between bad and good:

```tsx
<TakuCard title="Air quality" icon={<TakuIcon name="leaf" />} trailing="10 min ago">
  <View class="flex-row items-end justify-between">
    <TakuMetric size="xl" value={80} unit="/100" />
    <View class="items-end gap-1 pb-2">
      <Text class="text-base font-medium">GOOD</Text>
      <Text class="text-sm text-muted-foreground">Safe to run outside</Text>
    </View>
  </View>
  <TakuRangeScale value={80} />
</TakuCard>
```

What is playing, where the card can really control it:

```tsx
<TakuCard>
  <View class="flex-row items-center gap-3">
    <TakuCover record playing={playing()} name="brat" image={cover} />
    <View class="flex-1 gap-1">
      <Text class="text-xl font-medium">365</Text>
      <Text class="text-base text-labels-secondary">Charli xcx</Text>
    </View>
  </View>
  <View class="flex-row items-center gap-2">
    <Text class="text-xs text-muted-foreground">00:54</Text>
    <View class="flex-1"><TakuProgress value={23} height={6} accessibilityLabel="Progress" /></View>
    <Text class="text-xs text-muted-foreground">03:54</Text>
  </View>
  <View class="flex-row items-center justify-center gap-6">
    <TakuButton iconOnly variant="ghost" icon="skip-back" label="Previous" onPress={previous} />
    <TakuButton iconOnly icon={playing() ? "pause" : "play"} label={playing() ? "Pause" : "Play"} onPress={toggle} />
    <TakuButton iconOnly variant="ghost" icon="skip-forward" label="Next" onPress={next} />
  </View>
</TakuCard>
```
