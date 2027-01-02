import { host, mount, signal, Text, token, View } from "nsh";
import { DOT_SIGN_NAMES } from "./.taku-deps/taku-ui/dots";
import picture from "./.taku-deps/taku-ui/media/plane.svg";
import {
  TAKU_UI_VERSION, TakuAvatars, TakuBadge, TakuBrandMark, TakuButton, TakuCard, TakuChange, TakuCheckRow, TakuChip, TakuCover, TakuCoverText, TakuDialog, TakuDotGlyph, TakuDotGrid, TakuDotTrend, TakuGlassFrame, TakuIcon, TakuInput, TakuListRow,
  TakuMatrixCell, TakuMetric, TakuMotion, TakuPhotoStack, TakuPill, TakuPressable, TakuProgress, TakuRangeScale, TakuRingGauge, TakuRings, TakuRollingNumber, TakuRoute, TakuSceneCard, TakuSegmented, TakuSegmentedBar, TakuSlider, TakuStatRow, TakuSteps, TakuSurface, TakuSwitch, TakuTabs, TakuTextRoll, TakuTokens, TakuWeekStrip,
} from "taku-ui";
import type { TakuDotGlyphName } from "taku-ui";

/** What moves, on its own so that a test can follow it frame by frame. */
function Moving() {
  const next = signal(false);
  const size = signal("s");
  const then = <T,>(before: T, after: T) => (next() ? after : before);
  const dragged = signal(0);
  const cold = signal(1);
  /** Sets [value] to each of [values], a few milliseconds apart, as a finger on a slider does. */
  const drag = (value: { set(to: number): void }, values: number[]) =>
    values.forEach((to, index) => setTimeout(() => value.set(to), 1500 + index * 8));
  return (
    <TakuSurface>
      <TakuButton label="Next" onPress={() => next.set(!next())} />
      <TakuButton label="Soon" onPress={() => setTimeout(() => next.set(true), 1500)} />
      <TakuButton label="Soon and back" onPress={() => { setTimeout(() => next.set(true), 1500); setTimeout(() => next.set(false), 1600); }} />
      <TakuButton label="Drag" onPress={() => drag(dragged, Array.from({ length: 120 }, (_, index) => index + 1))} />
      <TakuButton label="Below zero" onPress={() => drag(cold, [0, -1])} />
      <TakuButton label="Above zero" onPress={() => drag(cold, [0, 1])} />
      <View testID="dragged" class="flex-row"><TakuRollingNumber value={`${dragged()} min`} /></View>
      <View testID="cold" class="flex-row"><TakuRollingNumber mode="continuous" value={`${cold()}°`} /></View>
      <TakuPill title="Tokyo" trailing={then("31%", "38%")} />
      <TakuPressable size="card" accessibilityLabel="Cover" onPress={() => next.set(!next())} class="self-stretch"><Text>cover</Text></TakuPressable>
      <View testID="price" class="flex-row"><TakuRollingNumber value={then("$1,580.00", "$1,640.00")} /></View>
      <View testID="heat" class="flex-row"><TakuRollingNumber mode="continuous" value={then("8°", "23°")} /></View>
      <View testID="stored" class="flex-row"><TakuRollingNumber mode="continuous" value={then("80", "137")} /></View>
      <View class="flex-row"><TakuRollingNumber mode="continuous" value={then("1,200 m", "1,350 m")} /></View>
      <View testID="gate" class="flex-row"><TakuTextRoll text={then("C52", "C48")} /></View>
      <View testID="word" class="flex-row"><TakuTextRoll text={then("On time", "Delayed")} /></View>
      <TakuChange from={{ label: "Was", value: "B11" }} to={{ label: "Now", value: "B27" }} />
      <TakuSegmented accessibilityLabel="Size" items={[{ id: "s", label: "S" }, { id: "xl", label: "Extra large" }]} value={size()} onChange={size.set} />
      <TakuMatrixCell checked={next()} label="7" accessibilityLabel="Seat 7" onPress={() => next.set(!next())} />
      <View testID="days"><TakuDotGrid value={then(5, 20)} total={30} accessibilityLabel="days" /></View>
      <View testID="sky" class="flex-row"><TakuDotGlyph name={then("sun", "rain")} size={80} /></View>
      <View testID="way"><TakuRoute variant="card" from={{ code: "YHZ", time: "23:00" }} to={{ code: "KIX", time: "09:12" }} number="EK 801" duration="13h 48m" /></View>
      <TakuRingGauge value={then(20, 80)} label="Charge" />
    </TakuSurface>
  );
}

/** Numbers that follow a finger or turn on a press, trips that are not all known, and the marks of who runs them. */
function Following() {
  const stored = signal(168);
  const budget = signal(45000);
  const live = signal(3);
  const said = signal<number[]>([]);
  const kept = signal<number[]>([]);
  const chosen = signal<number[]>([]);
  const soon = (change: () => void) => () => setTimeout(change, 1500);
  return (
    <TakuSurface>
      <TakuButton label="To 80" onPress={soon(() => stored.set(80))} />
      <TakuButton label="To 125" onPress={soon(() => stored.set(125))} />
      <TakuButton label="To 46,500" onPress={soon(() => budget.set(46500))} />
      <TakuButton label="Live" onPress={soon(() => live.set(12))} />
      <TakuMetric value={stored()} unit="/200 GB" />
      <TakuMetric value={budget().toLocaleString("en-US")} unit="/80,000" />
      {(["direct", "continuous"] as const).map((mode) => (
        <View testID={mode} class="flex-row items-baseline"><TakuRollingNumber mode={mode} value={stored()} /><Text>{`GB ${mode}`}</Text></View>
      ))}
      <View class="flex-row"><TakuRollingNumber live value={`${live()} days`} /></View>
      <TakuSlider accessibilityLabel="Storage" value={stored()} max={200} step={25}
        onChange={({ value }) => { stored.set(value); said.update((all) => [...all, value]); }} onChangeEnd={({ value }) => kept.update((all) => [...all, value])} />
      <Text>{`said ${said().join(" ")}`}</Text>
      <Text>{`kept ${kept().join(" ")}`}</Text>
      <View testID="open"><TakuRoute variant="card" carrier=" " number="12月30日 周三" from={{ code: "HND", city: "东京羽田", name: "东京羽田", time: "" }} to={{ code: "KIX", label: "大阪关西", time: " " }}
        times={[{ from: "08:10", to: "09:25", label: "Morning" }, { from: "13:30", to: "14:45" }]} onChoose={({ index }) => chosen.update((all) => [...all, index])} /></View>
      <Text>{`chosen ${chosen().join(" ")}`}</Text>
      <View testID="placed"><TakuRoute from={{ name: "Kyoto" }} to={{ code: "", city: "Nara", time: "09:12" }} /></View>
      <View testID="carried"><TakuRoute variant="card" carrier="Air Canada" from={{ code: "YHZ" }} to={{ code: "KIX" }} action={<TakuButton label="Details" variant="secondary" />} /></View>
      <View testID="drawn"><TakuRoute variant="card" carrier="Air Canada" logo={<Text>own logo</Text>} from={{ code: "YYZ" }} to={{ code: "HNL" }} /></View>
      <TakuBrandMark name="Harbour Coffee Roasters" size={40} />
      <TakuBrandMark name="JR 东海" size={40} />
      <TakuBrandMark name="小城面馆" size={40} />
    </TakuSurface>
  );
}

/** One change and nothing else that moves. */
function Changing() {
  return (
    <TakuSurface>
      <TakuButton label="Next" />
      <TakuChange from={{ label: "Was", value: "B11" }} to={{ label: "Now", value: "B27" }} />
    </TakuSurface>
  );
}

/** One of each control, reporting what it was asked to do. */
function App() {
  const log = signal<string[]>([]);
  const did = (what: string) => log.update((all) => [...all, what]);
  const tab = signal("day");
  const on = signal(false);
  const name = signal("");
  const asking = signal(false);
  const saving = signal(false);
  const run = signal(false);
  const share = signal(36);
  const urgent = signal(false);
  const late = signal(false);
  return (
    <TakuSurface>
      <TakuCard title="Outer" class="self-stretch">
        <Text>{`version ${TAKU_UI_VERSION}`}</Text>
        <TakuCard title="Inner">
          <Text testID="ink" style={{ color: TakuTokens.colors.textPrimary }}>{`ink ${TakuTokens.colors.textPrimary}`}</Text>
        </TakuCard>
        <TakuButton label="Go" variant="brand" onPress={() => did("go")} />
        <TakuButton label="Sending…" loading onPress={() => did("sent twice")} />
        <TakuButton label="Off" disabled compact onPress={() => did("off")} />
        <TakuChip label="Tall" selected onPress={() => did("tall")} />
        <TakuBadge label="Late" tone="warning" />
        <TakuTabs items={[{ id: "day", label: "Day" }, { id: "week", label: "Week" }]} value={tab()} onChange={(id) => { tab.set(id); did(id); }} />
        <TakuSwitch label="Alerts" checked={on()} onChange={({ checked }) => { on.set(checked); did(`alerts ${checked}`); }} />
        <TakuInput label="Name" value={name()} onChange={name.set} error={name() ? undefined : "Enter a name"} />
        <TakuSlider value={20} accessibilityLabel="Share" />
        <TakuProgress value={40} accessibilityLabel="Charge" />
        <TakuButton label="Delete plan" variant="destructive" onPress={() => asking.set(true)} />
        <TakuButton label="Save plan" onPress={() => saving.set(true)} />
        <TakuMetric label="Left" value="¥8,000" unit="of ¥50,000" detail="4 days to go" />
        <TakuRoute
          from={{ code: "PVG", label: "Shanghai Pudong", time: "18:20", detail: "T2 · D85" }}
          to={{ code: "NRT", label: "Tokyo Narita", time: "21:27" }}
          duration="2h 7m"
          status="12 min late"
          progress={share()}
          meta="Seat 32A"
        />
        <TakuMatrixCell checked={run()} tone="brand" label="Mon" accessibilityLabel="Mon run" onPress={() => { run.set(!run()); did(`run ${run()}`); }} />
        <TakuMatrixCell checked={false} disabled label="4" accessibilityLabel="Seat 4" onPress={() => did("seat")} />
        <TakuSegmentedBar legend total={100} segments={[{ value: 36, label: "Food", detail: "¥18,000" }, { value: 13, label: "Rides", tone: "warning" }]} />
        <TakuSegmentedBar variant="ticks" total={100} segments={[{ value: 43 }]} accessibilityLabel="Week" />
        <TakuRingGauge value={share()} label="Move" />
        <TakuRingGauge value={130} display="7.2" unit="h" size={token("space-screen")} label="Sleep" />
        <TakuStatRow label="Shopping" value="¥18,000" detail="36%" progress={share()} tone="brand" />
        <TakuPill title="Door locked" subtitle="8 min ago" onPress={() => { did("pill"); share.set(80); }} trailing={<TakuBadge label="Low" tone="warning" />} />
        <TakuMotion enter="scaleIn" delay={40}><Text>arrived</Text></TakuMotion>
        <Text>plain</Text>
        <TakuCard tone="accent" title="Gate changed" class="self-stretch">
          <Text>on accent</Text>
          <TakuButton label="Navigate" variant="brand" />
          <TakuButton label="Later" variant="ghost" />
        </TakuCard>
        <TakuCard tone={urgent() ? "accent" : "default"} title="Boarding" subtitle="Gate 12" class="self-stretch">
          <View testID="boarding">
            <Text>on changing card</Text>
            <TakuMetric label="Closes in" value="25" unit="min" tone="brand" />
            <TakuButton label="Show pass" variant="brand" />
            <TakuCard tone="subtle" title="Seat 14A" />
          </View>
        </TakuCard>
        <TakuPill title="Washer" subtitle="12 min left" tone={late() ? "brand" : "default"} leading={late() ? <Text>!</Text> : undefined} onPress={() => late.set(!late())} />
        <TakuChange title="EK 801" note="9 min walk" from={{ label: "Old gate", value: "C52" }} to={{ label: "New gate", value: "C48", detail: "From 1:40 pm" }} />
        <TakuDotGrid value={41} accessibilityLabel="41 of 100 days" />
        <TakuButton label="Now urgent" onPress={() => urgent.set(!urgent())} />
        <View testID="ground" style={{ height: token("size-divider"), backgroundColor: token("card") }} />
      </TakuCard>
      <View testID="flight">
        <TakuRoute variant="card" carrier="Air Canada" number="EK 801" booked="Flight booked" duration={late() ? "14h 20m" : "13h 48m"}
          from={{ code: "YHZ", time: "23:00", date: "Nov 2", label: "Halifax" }} to={{ code: "KIX", time: "09:12", date: "Nov 3", label: "Kyoto" }}
          fact={{ value: "$580", label: "Premium Economic" }} action={<TakuButton label="View detail" variant="secondary" onPress={() => did("detail")} />} />
      </View>
      <View testID="tile" style={{ width: 182 }}>
        <TakuRoute variant="tile" carrier="KLM" number="KL 862" duration="14h" from={{ code: "AMS", time: "14:40" }} to={{ code: "TPE", time: "10:35", date: "Nov 4", label: "Taipei" }} />
      </View>
      <TakuRoute variant="pill" from={{ code: "SFO", date: "Nov 9" }} to={{ code: "JFK" }} duration="5h 30m" />
      <TakuRoute variant="pill" from={{ code: "TYO" }} to={{ code: "KYO" }} duration="2h 14m" meta="Car 7" leading={<Text>N700</Text>} />
      <TakuSceneCard scene="sunset" title="Sunset" icon={<TakuIcon name="locate" />} trailing="Today">
        <TakuGlassFrame><TakuDotGlyph name="sun" level={50} /><Text>on a scene</Text></TakuGlassFrame>
      </TakuSceneCard>
      <TakuDialog open={asking()} title="Delete this plan?" confirmLabel="Delete" destructive
        onConfirm={() => { did("deleted"); asking.set(false); }} onClose={() => { did("kept"); asking.set(false); }} />
      <TakuDialog open={saving()} title="Save this plan?" onConfirm={() => { did("saved"); saving.set(false); }} />
      <Text>{`did ${log().join(", ")}`}</Text>
      <Text>{`on ${String(host.params.surface)}`}</Text>
    </TakuSurface>
  );
}

/** A number alone, which is sent on to another one before it is there, and one that a slider is dragged for. */
function Interrupted() {
  const value = signal(0);
  const budget = signal(45400);
  return (
    <TakuSurface>
      {["80 125 80", "168 80 125", "80 85 125", "80 125 80 168", "9.5 10 9.5", "10010 9500 9000 8000"].map((way) => (
        <TakuButton label={way} onPress={() => {
          const [first, ...next] = way.split(" ").map(Number);
          value.set(first!);
          next.forEach((to, index) => setTimeout(() => value.set(to), 1500 + index * 150));
        }} />
      ))}
      <View testID="number" class="flex-row items-baseline"><TakuRollingNumber value={value().toLocaleString("en-US")} /><Text>beside</Text></View>
      <View class="flex-row"><TakuRollingNumber value={budget().toLocaleString("en-US")} /></View>
      <TakuSlider accessibilityLabel="Budget" value={budget()} min={20000} max={80000} step={1000} onChange={({ value }) => budget.set(value)} />
    </TakuSurface>
  );
}

/** A price that a gesture of the card's own changes, with its unit beside it. */
function Priced() {
  const held = signal(true);
  const price = signal("33,710");
  return (
    <TakuSurface>
      {["43,820", "51,300", "61,610"].map((next) => <TakuButton label={`To ${next}`} onPress={() => price.set(next)} />)}
      <TakuButton label="Let go" onPress={() => held.set(false)} />
      <TakuButton label="Let go on 62,000" onPress={() => { held.set(false); price.set("62,000"); }} />
      <TakuMetric live={held()} value={price()} unit="日元" />
    </TakuSurface>
  );
}

/** Attributes as a model writes them, which nothing on the phone checks. */
function Handed() {
  const loose = (attributes: object) => attributes;
  const ends = { from: { code: "HND" }, to: { code: "KIX" } };
  return (
    <TakuSurface>
      <TakuButton label="Plain" />
      <TakuButton label="Default" {...loose({ variant: "default" })} />
      <TakuButton label="Inherited" {...loose({ variant: "toString" })} />
      <View testID="open"><TakuRoute variant="card" {...ends} carrier="ANA" number="NH 21" booked={false} /></View>
      <View testID="settled"><TakuRoute variant="card" {...ends} carrier="ANA" number="NH 23" booked={true} /></View>
      <View testID="blank"><TakuRoute variant="card" {...ends} carrier="ANA" number="NH 25" booked=" " /></View>
      <View testID="said"><TakuRoute variant="card" {...ends} carrier="ANA" number="NH 27" booked=" 已值机 " /></View>
      <View testID="numbers"><TakuRoute variant="card" {...ends} {...loose({ carrier: 12, number: 801, status: false, meta: 7, brand: true })} /></View>
      <TakuBrandMark {...loose({ name: 7 }) as { name: string }} />
      <TakuTextRoll {...loose({ text: 42 }) as { text: string }} />
      <TakuMetric label="Left" value={42} unit="days" {...loose({ detail: true })} />
      <TakuMetric label="Unknown" {...loose({ value: undefined, unit: false }) as { value: string }} />
    </TakuSurface>
  );
}

/** Rows, steps, ticks and a week, as the cards of the design's Panel page are made of them. */
function Rows() {
  const log = signal<string[]>([]);
  const did = (what: string) => log.update((all) => [...all, what]);
  const loose = (attributes: object) => attributes;
  const step = signal(1);
  const packed = signal(false);
  const day = signal(0);
  const people = ["Kim", "Alex", "Mary"].map((name) => ({ name }));
  const week = ["S", "M", "T", "W", "T", "F", "S"].map((label, index) => ({ label, date: 21 + index, marked: index === 3 }));
  const stages = (["Cooking", "Packed", "On the way", "Home"] as const).map((label, index) => ({ label, icon: (["chef-hat", "package", "truck", "home"] as const)[index] }));
  return (
    <TakuSurface>
      <View testID="message"><TakuListRow flag="Relevant" title="Mary" meta="10:42" trailing="#Product" body="What it says" leading={picture} /></View>
      <View testID="stop"><TakuListRow step={1} steps={2} tag="Day 1" title="Gion" detail="Tea at 15:00" leading={picture} trailing={<TakuAvatars size={16} items={people} />} /></View>
      <View testID="final"><TakuListRow step={2} steps={2} title="Nara" /></View>
      <View testID="meeting"><TakuListRow title="Scope review" detail="6:30 PM" leading={<TakuAvatars items={people} />} onPress={() => did("open")} /></View>
      <View testID="many" class="flex-row"><TakuAvatars items={["A", "B", "C", "D", "E", "F"].map((name) => ({ name }))} /></View>
      <TakuButton label="Next" onPress={() => step.set(step() + 1)} />
      <TakuSteps current={step()} items={stages} />
      <TakuCheckRow label="Luggage" checked={packed()} onChange={({ checked }) => { packed.set(checked); did(`luggage ${checked}`); }} />
      <TakuCheckRow label="Closed" checked={false} disabled onChange={() => did("closed")} />
      <TakuWeekStrip title="Nov 2026" days={week} selected={day()} onChange={({ index }) => { day.set(index); did(`day ${index}`); }} />
      <TakuWeekStrip days={[{ label: "Mon", date: 30 }]} />
      <TakuButton iconOnly icon="arrow-up-right" label="Open it" onPress={() => did("round")} />
      <TakuButton iconOnly compact icon="close" label="Close it" />
      <TakuButton icon="sparkles" label="Ask Taku" />
      <TakuButton iconOnly label="No such icon" {...loose({ icon: "rocket" })} />
      <View testID="small" class="flex-row"><TakuMetric size="xs" align="center" value="148" detail="Heart" /><TakuMetric size="sm" value="72" /><TakuMetric value="955" {...loose({ size: "huge" })} /></View>
      <View testID="marks" class="flex-row">{["Slack", "Figma", "Google Calendar", "Instagram", "TikTok", "X", "Mary"].map((name) => <View testID={name}><TakuBrandMark name={name} /></View>)}</View>
      <Text>{`did ${log().join(", ")}`}</Text>
    </TakuSurface>
  );
}

/** The same, given what a model writes and nothing on the phone checks. */
function LooseRows() {
  const loose = (attributes: object) => attributes;
  return (
    <TakuSurface>
      <TakuAvatars {...loose({ items: undefined }) as { items: [] }} />
      <TakuAvatars {...loose({ items: [null, "Ada", { name: 7 }, {}] }) as { items: [] }} />
      <TakuListRow {...loose({ title: 42, meta: false, detail: 8, step: "x" }) as { title: string }} />
      <TakuSteps {...loose({ items: "none", current: 1 }) as { items: []; current: number }} />
      <TakuSteps {...loose({ items: [{ label: "Sent", icon: "rocket" }, { label: 2 }, null], current: undefined }) as { items: []; current: number }} />
      <TakuCheckRow {...loose({ label: 3, checked: undefined }) as { label: string; checked: boolean }} />
      <TakuWeekStrip {...loose({ days: {}, selected: 9 }) as { days: [] }} />
      <Text>all of it stands</Text>
    </TakuSurface>
  );
}

/** Drawings of data, and what music and posts are shown as. */
function Charts() {
  const log = signal<string[]>([]);
  const rate = signal([70, 72, 71]);
  const playing = signal(false);
  return (
    <TakuSurface>
      <View testID="half" style={{ width: 158 }}><TakuDotTrend values={rate()} accessibilityLabel="Heart rate" /></View>
      <TakuButton label="Next reading" onPress={() => rate.update((all) => [...all, 74])} />
      <View testID="rings" class="flex-row"><TakuRings rings={[{ value: 67, label: "Move", icon: "flame" }, { value: 140, label: "Exercise" }, { value: 0, label: "Stand" }, { value: 5, label: "Fourth" }]} /></View>
      <TakuRangeScale value={80} />
      <TakuRangeScale value={3} min={1} max={5} good="low" labels={["Calm", "Loud"]} accessibilityLabel="Noise, 3 of 5" />
      <View testID="pile"><TakuPhotoStack items={["Ada", "Bo", "Cy", "Di"].map((name) => ({ image: picture, name, footer: <Text>{`by ${name}`}</Text> }))} onChange={({ index }) => log.update((all) => [...all, `front ${index}`])} /></View>
      <View testID="sleeve" class="flex-row"><TakuCover name="Blue Train" /></View>
      <View testID="record" class="flex-row"><TakuCover record playing={playing()} name="Kind of Blue" image={picture} size={96} /></View>
      <TakuButton iconOnly icon={playing() ? "pause" : "play"} label={playing() ? "Pause" : "Play"} onPress={() => playing.set(!playing())} />
      <View testID="people" class="flex-row"><TakuAvatars items={[{ name: "Kim" }, { name: "Lee" }]} /></View>
      <View testID="sources" class="flex-row"><TakuAvatars size={16} items={[{ name: "Kim" }, { name: "Lee" }]} /></View>
      <TakuMetric value={72} unit="BPM" />
      <TakuMetric value={80} unit="/100" />
      <View testID="headline" style={{ width: 356 }}>
        <TakuCoverText image={picture} shade="#4A7FB5" accessibilityLabel="A street in Gion" meta="Kyoto" title="Gion at dusk" detail="Tea at 15:00, then the lanterns" />
      </View>
      <View testID="tile" style={{ width: 182 }}>
        <TakuCoverText class="aspect-square" image={picture} title="Without a shade" onPress={() => log.update((all) => [...all, "opened"])} />
      </View>
      <TakuCard><View testID="in a card"><TakuCoverText image={picture} title="In a card" /></View></TakuCard>
      <Text>{`did ${log().join(", ")}`}</Text>
    </TakuSurface>
  );
}

/** The same, given what a model writes and nothing on the phone checks. */
function LooseCharts() {
  const loose = (attributes: object) => attributes;
  return (
    <TakuSurface>
      <TakuDotTrend {...loose({ values: "none", accessibilityLabel: "No list" }) as { values: []; accessibilityLabel: string }} />
      <TakuDotTrend {...loose({ values: [null, "7", {}, NaN, 7], min: "low", accessibilityLabel: "Some numbers" }) as { values: []; accessibilityLabel: string }} />
      <TakuRings {...loose({ rings: undefined }) as { rings: [] }} />
      <TakuRings {...loose({ rings: [null, { value: "40", label: 9, icon: "rocket" }, {}] }) as { rings: [] }} />
      <TakuRangeScale {...loose({ value: "high", labels: "none" }) as { value: number }} />
      <TakuRangeScale {...loose({ value: 5, min: 9, max: 1 }) as { value: number }} />
      <TakuPhotoStack {...loose({ items: null }) as { items: [] }} />
      <TakuPhotoStack {...loose({ items: [{ name: 5 }, null, { name: "Eve" }], index: 9 }) as { items: [] }} />
      <TakuCover {...loose({ name: undefined }) as { name: string }} />
      <TakuDotGlyph {...loose({ rows: "sun" })} />
      <TakuDotGlyph {...loose({ rows: [7, null, "#.#"] })} />
      <TakuCoverText {...loose({ image: picture, title: 7, shade: "blue", meta: 5, detail: null }) as { image: typeof picture; title: string }} />
      <TakuCover {...loose({ name: 7, record: true, playing: "yes" }) as { name: string }} />
      <Text>all of it stands</Text>
    </TakuSurface>
  );
}

/** Sizes a model writes that are no length. */
const NO_SIZES: Record<string, unknown> = { word: "sm", none: 0, less: -8, endless: Infinity, unknown: NaN, empty: "" };
function LooseSizes() {
  const loose = (size: unknown) => ({ size }) as { size?: number };
  const pair = [{ name: "Kim" }, { name: "Lee" }];
  const all = (size: { size?: number }) => (
    <>
      <TakuCover name="Blue Train" {...size} />
      <TakuCover record name="Kind of Blue" {...size} />
      <TakuAvatars items={pair} {...size} />
      <TakuAvatars items={["A", "B", "C", "D", "E"].map((name) => ({ name }))} {...size} />
      <TakuRings rings={[{ value: 40, label: "Move", icon: "flame" }]} {...size} />
      <TakuIcon name="heart" {...size} />
      <TakuBrandMark name="Mary" {...size} />
      <TakuBrandMark name="Slack" {...size} />
      <TakuRingGauge value={40} {...size} />
      <TakuDotGlyph name="sun" {...size} />
    </>
  );
  return (
    <TakuSurface>
      <View testID="usual" class="items-start">{all({})}</View>
      {Object.entries(NO_SIZES).map(([name, size]) => <View testID={`size-${name}`} class="items-start">{all(loose(size))}</View>)}
      <View testID="size-1" class="items-start">{all({ size: 1 })}</View>
      <Text>all of it stands</Text>
    </TakuSurface>
  );
}

/** Callbacks a model writes that are no function. */
function LooseCallbacks() {
  const loose = (attributes: object) => attributes;
  const name = signal<unknown>(42);
  return (
    <TakuSurface>
      <View testID="loose cover"><TakuCoverText image={picture} title="Loose cover" {...loose({ onPress: "open" })} /></View>
      <View testID="pressed cover"><TakuCoverText image={picture} title="Pressed cover" onPress={() => undefined} /></View>
      <TakuDotGlyph name={name() as TakuDotGlyphName} />
      <TakuDotGlyph {...loose({ name: false })} />
      <TakuDotGlyph {...loose({ name: "constructor" })} />
      <TakuDotGlyph {...loose({ rows: ["🔴".repeat(9), "#🔴#", 7] })} />
      <TakuButton label="Name it" onPress={() => name.set("sun")} />
      <Text>named {String(name())}</Text>
      <TakuListRow title="Row" {...loose({ onPress: "open" })} />
      <TakuCheckRow label="Tick" checked={false} {...loose({ onChange: "tick" })} />
      <TakuWeekStrip days={[{ label: "Mon", date: 30 }]} {...loose({ onChange: {} })} />
      <TakuPhotoStack items={["Ada", "Bo"].map((name) => ({ image: picture, name }))} {...loose({ onChange: true })} />
      <Text>all of it stands</Text>
    </TakuSurface>
  );
}

/** Bars of a list that is ticked off, and ones a model gave what is no number. */
function Bars() {
  const ticked = signal(0);
  const loose = (attributes: object) => attributes;
  return (
    <TakuSurface>
      <TakuProgress value={ticked()} max={3} accessibilityLabel="Ticked" />
      <TakuButton label="Tick one" onPress={() => ticked.update((count) => count + 1)} />
      <TakuProgress value={1} accessibilityLabel="One of 100" />
      <TakuProgress {...loose({ value: "none", max: "all" })} accessibilityLabel="Words" />
      <TakuProgress {...loose({ value: null, max: null })} accessibilityLabel="Nothing" />
      <TakuProgress value={NaN} max={0} accessibilityLabel="No tasks" />
    </TakuSurface>
  );
}

const LONG = "这是一段在窄卡片里放不下的很长的中文说明文字";
/** Long texts at the ends of a line, in a card of half the width. */
function Narrow() {
  return (
    <TakuSurface>
      <View testID="narrow" class="gap-(--space-small)" style={{ width: 158 }}>
        <View testID="plain"><TakuListRow title="评审会议" trailing={LONG} leading={<TakuAvatars items={[{ name: "Kim" }]} />} /></View>
        <View testID="photo"><TakuListRow title="祇园" tag="第一天" trailing={LONG} leading={picture} /></View>
        <View testID="message"><TakuListRow title="Mary" meta={LONG} body="内容" leading={picture} /></View>
        <View testID="everything"><TakuListRow title={LONG} meta={LONG} trailing={LONG} body="内容" leading={picture} /></View>
        <View testID="scale"><TakuRangeScale value={3} labels={["低", LONG]} /></View>
        <View testID="long-scale"><TakuRangeScale value={3} labels={[LONG, LONG]} /></View>
      </View>
      <View testID="wide"><TakuListRow title="Al" meta="Yesterday 10:42" trailing="#Product" body="What it says" leading={picture} /></View>
      <View class="flex-row"><Text class="text-sm tabular-nums">Yesterday 10:43</Text></View>
    </TakuSurface>
  );
}

/** Steps on the brand color. */
function UrgentSteps() {
  return <TakuCard tone="accent"><TakuSteps current={1} items={[{ label: "Sent" }, { label: "Near" }, { label: "There" }]} /></TakuCard>;
}

/** One trip, by whoever [host] says runs it. */
function Carried() {
  return <TakuRoute variant="card" from={{ code: "HND" }} to={{ code: "KIX" }} carrier={String(host.params.carrier)} brand={host.params.brand as string | undefined} />;
}

/** Every sign made of dots, on the page and on the brand color. */
function Signs() {
  const names: TakuDotGlyphName[] = DOT_SIGN_NAMES;
  const signs = (ground: string) => <View class="flex-row flex-wrap">{names.map((name) => <View testID={`${ground} ${name}`}><TakuDotGlyph name={name} /></View>)}</View>;
  return (
    <TakuSurface>
      {signs("page")}
      <TakuCard tone="accent" title="Signs">{signs("accent")}</TakuCard>
      <View testID="charged"><TakuDotGlyph name="bolt" tone="positive" level={62} size={64} /></View>
      <View testID="own"><TakuDotGlyph rows={["....#....", "...###...", "..#####..", ".#######.", "#########", ".#######.", "..#####..", "...###...", "....#...."]} /></View>
      <View testID="own or named"><TakuDotGlyph name="sun" rows={["##", "##"]} size={64} /></View>
      <View testID="neither"><TakuDotGlyph /></View>
      <Text>all signs</Text>
    </TakuSurface>
  );
}

mount(host.params.rows === "loose" ? LooseRows : host.params.rows === "urgent" ? UrgentSteps : host.params.rows === "charts" ? Charts : host.params.rows === "loose charts" ? LooseCharts : host.params.rows === "loose sizes" ? LooseSizes : host.params.rows === "loose callbacks" ? LooseCallbacks : host.params.rows === "narrow" ? Narrow : host.params.rows === "bars" ? Bars : host.params.rows ? Rows : host.params.signs ? Signs : host.params.carrier ? Carried : host.params.priced ? Priced : host.params.handed ? Handed : host.params.interrupted ? Interrupted : host.params.moving ? Moving : host.params.following ? Following : host.params.changing ? Changing : App);
