import { host, Image, mount, signal, Text, View } from "nsh";
import {
  TakuAvatars, TakuBrandMark, TakuButton, TakuCard, TakuCheckRow, TakuCover, TakuCoverText, TakuDotGlyph, TakuDotTrend, TakuIcon, TakuListRow, TakuMetric, TakuPhotoStack, TakuProgress, TakuRangeScale, TakuRings, TakuSteps, TakuSurface, TakuWeekStrip,
} from "taku-ui";
import beach from "./assets/beach.svg";
import cover from "./assets/cover.svg";
import dunes from "./assets/dunes.svg";
import dusk from "./assets/dusk.svg";
import meadow from "./assets/meadow.svg";
import snow from "./assets/snow.svg";

/** A sign the design has no name for, on its grid of nine by nine. */
const GEM = ["....#....", "...###...", "..#####..", ".#######.", "#########", ".#######.", "..#####..", "...###...", "....#...."];
const TASKS = ["Apply for a visa", "Prepare SIM card", "Pack the luggage"];
const WEEK = ["S", "M", "T", "W", "T", "F", "S"].map((label, index) => ({ label, date: 8 + index, marked: index === 0 || index === 3 }));
const MEETINGS: Record<number, string> = { 0: "Feed scope review", 3: "Design handoff" };
const HEART_RATE = [76, 76, 74, 74, 76, 78, 80, 82, 79, 76, 74, 72, 75, 76, 74, 72, 75, 76, 74, 72];
const TODAY = [[{ value: 589, detail: "Active kcal" }, { value: 98, detail: "Exercise mins" }], [{ value: "9,232", detail: "Steps" }, { value: 24, detail: "Standing" }]];

/** What can be done about a post, as a row below it. */
function PostActions(props: { likes: number }) {
  return (
    <View class="flex-row items-center gap-3">
      <View class="flex-row items-center gap-1"><TakuIcon name="heart" /><Text class="text-sm">{props.likes}</Text></View>
      <TakuIcon name="comment" />
      <TakuIcon name="send" />
    </View>
  );
}

function Song() {
  return (
    <View class="flex-1 gap-1">
      <Text class="text-xl font-medium">Harbour Lights</Text>
      <Text class="text-base text-labels-secondary">The Tides</Text>
    </View>
  );
}

/** The cards of the design's Panel page, each composed of the library's rows and small parts. */
function App() {
  const saved = host.params?.state as { done?: string[]; day?: number } | undefined;
  const done = signal(saved?.done ?? [TASKS[0]!]);
  const day = signal(saved?.day ?? 0);
  const playing = signal(true);
  const keep = () => void host.call("taku.state", { state: { done: done(), day: day() }, operations: [] });
  const act = (actionId: string) => () => void host.call("taku.action", { actionId });
  const meeting = () => MEETINGS[day()];
  const toggle = () => { playing.set(!playing()); act(playing() ? "play" : "pause")(); };
  return (
    <TakuSurface class="gap-3">
      <TakuCard title="Slack" icon={<TakuBrandMark name="Slack" />} trailing="Message 2/3">
        <TakuListRow flag="Relevant" title="Mary" meta="10:42 AM" trailing="#Product" leading={<TakuAvatars items={[{ name: "Mary" }]} size={32} shape="square" />}
          body="The Feed scope is still open for today's review. We need to decide whether the travel flow is part of this prototype." />
        <View class="flex-row gap-2">
          <View class="flex-1"><TakuButton variant="secondary" label="Add to tasks" onPress={act("add-task")} /></View>
          <View class="flex-1"><TakuButton icon="sparkles" label="Reply" onPress={act("reply")} /></View>
        </View>
      </TakuCard>
      <TakuCard title="Ramen Zen" icon={<TakuIcon name="locate" />} trailing="Order 77">
        <View class="gap-1">
          <Text class="font-display text-2xl tracking-tighter">Arriving in <Text class="text-accents-brand">8</Text> min</Text>
          <Text class="text-sm text-labels-secondary">Bubble Tea x1</Text>
        </View>
        <TakuSteps current={2} items={[{ label: "Cooking", icon: "chef-hat" }, { label: "Packed", icon: "package" }, { label: "On the way", icon: "truck" }, { label: "Home", icon: "home" }]} />
      </TakuCard>
      <TakuCard title="Itinerary" icon={<TakuIcon name="map" />}>
        <View>
          <TakuListRow step={1} steps={3} tag="Day 1" title="Gion" detail="Kiyomizu, Ninenzaka, tea at 15:00" trailing={<TakuAvatars size={16} items={[{ name: "Instagram" }, { name: "TikTok" }, { name: "X" }]} />} />
          <TakuListRow step={2} steps={3} tag="Day 2" title="Arashiyama" detail="Bamboo grove early, Tenryu-ji" />
          <TakuListRow step={3} steps={3} tag="Day 3" title="Nara" detail="Day trip · 45 min by train" />
        </View>
      </TakuCard>
      <TakuCard title="Today" icon={<TakuIcon name="checklist" />} trailing="Kyoto trip">
        <TakuMetric size="xl" value={done().length} unit={`/${TASKS.length} done`} />
        {TASKS.map((task) => (
          <TakuCheckRow label={task} checked={done().includes(task)} onChange={({ checked }) => { done.update((all) => (checked ? [...all, task] : all.filter((other) => other !== task))); keep(); }} />
        ))}
        <TakuProgress value={done().length} max={TASKS.length} height={8} tone="positive" accessibilityLabel="Done" />
      </TakuCard>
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
      <TakuCard title="Google Calendar" icon={<TakuBrandMark name="Google Calendar" />}>
        <View class="gap-2">
          <TakuWeekStrip title="Nov 2026" days={WEEK} selected={day()} onChange={({ index }) => { day.set(index); keep(); }} />
          <If when={meeting()}>{(title) => <TakuListRow title={title()} detail="6:30 PM · Mary" leading={<TakuAvatars items={[{ name: "Kim" }, { name: "Alex" }, { name: "Mary" }]} />} />}</If>
        </View>
      </TakuCard>
      <View class="flex-row gap-3">
        <View class="flex-1">
          <TakuCard title="Heart rate" icon={<TakuIcon name="heart" />}>
            <TakuMetric size="sm" value={72} unit="BPM" />
            <TakuDotTrend values={HEART_RATE} min={70} max={90} accessibilityLabel="Heart rate, the last 20 readings" />
          </TakuCard>
        </View>
        <View class="flex-1" />
      </View>
      <TakuCard title="Training" icon={<TakuIcon name="dumbbell" />} trailing="Dec 6">
        <View class="flex-row items-center gap-6">
          <View class="flex-1 gap-4">
            {TODAY.map((row) => (
              <View class="flex-row gap-3">{row.map(({ value, detail }) => <View class="flex-1"><TakuMetric size="xs" align="center" value={value} detail={detail} /></View>)}</View>
            ))}
          </View>
          <TakuRings rings={[{ value: 67, label: "Active kcal", icon: "flame" }, { value: 80, label: "Exercise", icon: "run" }, { value: 33, label: "Standing", icon: "stand" }]} />
        </View>
      </TakuCard>
      <TakuCard title="Instagram" icon={<TakuBrandMark name="Instagram" />} trailing="3 posts for you">
        <TakuPhotoStack items={[
          { image: beach, name: "Malicool", footer: <PostActions likes={12} /> },
          { image: meadow, name: "Alex", footer: <PostActions likes={8} /> },
          { image: dunes, name: "Dizzy", footer: <PostActions likes={36} /> },
        ]} />
      </TakuCard>
      <TakuCard>
        <View class="flex-row items-center gap-3">
          <TakuCover name="Harbour Lights" image={cover} />
          <Song />
          <TakuButton iconOnly icon="play" label="Play" onPress={act("play")} />
        </View>
        <View class="flex-row gap-2 rounded-full bg-secondary p-2">
          {[beach, dunes, meadow, dusk, snow].map((picture) => <Image src={picture} class="aspect-square flex-1 rounded-full object-cover" />)}
        </View>
      </TakuCard>
      <TakuCard>
        <View class="flex-row gap-3">
          <TakuCover record playing={playing()} name="Harbour Lights" image={cover} />
          <View class="flex-1 justify-center"><Song /></View>
          <View class="pt-2"><TakuIcon name="waveform" size={28} /></View>
        </View>
        <View class="flex-row items-center gap-2">
          <Text class="text-xs text-muted-foreground">00:54</Text>
          <View class="flex-1"><TakuProgress value={23} height={6} accessibilityLabel="Progress" /></View>
          <Text class="text-xs text-muted-foreground">03:54</Text>
        </View>
        <View class="flex-row items-center justify-center gap-6">
          <TakuButton iconOnly variant="ghost" icon="skip-back" label="Previous" onPress={act("previous")} />
          <TakuButton iconOnly icon={playing() ? "pause" : "play"} label={playing() ? "Pause" : "Play"} onPress={toggle} />
          <TakuButton iconOnly variant="ghost" icon="skip-forward" label="Next" onPress={act("next")} />
          <View class="absolute right-0 opacity-50"><TakuIcon name="earbuds" size={24} /></View>
        </View>
      </TakuCard>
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
      <TakuCoverText image={dusk} shade="#3B3A6B" accessibilityLabel="The sun going down over the sea" meta="Lisbon" title="The last light on the Tagus"
        detail="Sunset at 17:42, clear until midnight" onPress={act("open-story")} />
      <TakuCard title="Stones" icon={<TakuIcon name="tag" />}>
        <View class="flex-row items-center gap-3">
          <TakuDotGlyph size={64} rows={GEM} />
          <TakuMetric value={41} unit="carats" />
        </View>
      </TakuCard>
    </TakuSurface>
  );
}

mount(App);
