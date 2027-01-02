/**
 * taku-ui: the Taku design system for NSH projects compiled on the phone.
 *
 * Every color, length, typeface and text size is a token of tokens.json, which the render host sets as
 * the theme, so a card follows the appearance of the surface around it. Behavior, focus and screen
 * reader semantics come from `nsh/base`. What moves runs on the UI thread and changes only what the compositor
 * draws, but for a number that turns, which is laid out anew with every frame so that what is beside it goes along.
 * Nothing that moves blocks a touch, and all of it holds still for a user who asks for less motion.
 */
import { Canvas, cleanup, colorScheme, context, createAnimatedValue, createMotion, effect, host, Image, locale, Path2D, pixelRatio, reduceMotion, ShaderEffect, shadersAvailable, signal, Text, token, untracked, View } from "nsh";
import type { AnimatedNode, AnimatedValue, CanvasRenderingContext2D, Easing, ImageAsset, JSX, MotionOptions, Signal, Tokens } from "nsh";
import { Button, Checkbox, Dialog, Input, Progress, Slider, Switch, Tab, Tabs } from "nsh/base";
import type { ProgressProps, SliderProps, SwitchProps } from "nsh/base";
import { amount, percent, sized } from "./amounts";
import brands from "./brands.json";
import coverColors from "./cover-colors.json";
import { brightCoverDim, COVER_EFFECT, coverWash } from "./cover";
import { dotKey, dotKeySign } from "./dots";
import type { Dot, DotSign } from "./dots";
import glyphs from "./icons.json";
import lines from "./lines.json";
import sky from "./media/flight-sky.jpg";
import plane from "./media/plane.svg";
import manifest from "./package.json";
import { alike, along, countingTime, eased, evenly, evens, extents, inset, LAND, numeral, SOFT_EDGE, TURN_MS, turnTo } from "./rolling";
import type { Place } from "./rolling";

export const TAKU_UI_VERSION: string = manifest.version;

/** Token values for a `style`, a Canvas or a chart. Read them where they are used: they follow light and dark. */
export const TakuTokens = {
  colors: {
    get canvas(): string { return token("background"); },
    get surfaceDefault(): string { return token("card"); },
    get surfaceSecondary(): string { return token("muted"); },
    get foreground(): string { return token("labels-solid"); },
    get textPrimary(): string { return token("foreground"); },
    get textSecondary(): string { return token("labels-secondary"); },
    get textTertiary(): string { return token("muted-foreground"); },
    get brand(): string { return token("accents-brand"); },
    get positive(): string { return token("status-positive"); },
    get destructive(): string { return token("labels-destructive"); },
    get strokeHairline(): string { return token("border"); },
    get onInverse(): string { return token("primary-foreground"); },
  },
  radius: {
    get sm(): number { return token("radius-sm"); },
    get md(): number { return token("radius-md"); },
    get lg(): number { return token("radius-lg"); },
    get xl(): number { return token("radius-xl"); },
    get pill(): number { return token("radius-full"); },
  },
  /** Text without a family has `body`. As classes: `font-sans`, `font-display`, `font-mono`. */
  fonts: {
    /** Space Grotesk, for the number or code a card is about. It has one weight, and its tabular 1 has a foot: size it, no bold and no `tabular-nums`. */
    get display(): string { return token("font-display"); },
    /** Hanken Grotesk, with the phone's own Noto Sans for Chinese. */
    get body(): string { return token("font-sans"); },
    /** JetBrains Mono, for identifiers and code. */
    get mono(): string { return token("font-mono"); },
  },
  spacing: {
    get xs(): number { return token("space-tight"); },
    get sm(): number { return token("space-small"); },
    get md(): number { return token("space-regular"); },
    get lg(): number { return token("space-standard"); },
    get xl(): number { return token("space-relaxed"); },
    get xxl(): number { return token("space-section"); },
  },
};

const FOCUS_RING = "focus-visible:ring-(length:--space-extra-tight) focus-visible:ring-ring";

/** Settles without overshoot. */
const SETTLE: Easing = [0.22, 1, 0.36, 1];
const TRANSITION = "transition-all duration-[190ms] ease-out motion-reduce:transition-none";
/** What gives under the finger, by how much of the card it is: the smaller, the further, for the eye to see it. */
export type TakuPressSize = "card" | "tile" | "control";
const PRESS_SCALE: Record<TakuPressSize, number> = { card: 0.985, tile: 0.98, control: 0.965 };
/** Gives in 90 ms and is back in the 190 of `TRANSITION`. It stays as solid as it was. */
const pressed = (size: TakuPressSize) => (reduceMotion() ? {} : { transform: [{ scale: PRESS_SCALE[size] }], transitionDuration: 90 });

/**
 * Whether what shows how the card came to be is played now. The host says when this card has been seen before:
 * it is mounted again whenever it scrolls in, and that is no news.
 */
const isNew = () => untracked(() => host.params?.entered !== true && !reduceMotion());
/** Whether the user has the card before them. The host prepares the cards of the next page too, and says when it is turned to. */
const onScreen = signal(host.params?.onScreen !== false);
host.on("taku.onScreen", () => onScreen.set(true));
/** Runs [play] once the card is before the user. */
const whenSeen = (play: () => void) => {
  effect(() => {
    if (onScreen()) untracked(play);
  });
};
/** The host takes its veil off the card meanwhile. */
const UNVEILED_MS = 180;

/** From 0 to 1 once, when a new card is seen; 1 from the start otherwise. */
function createEntrance(duration: number, easing: Easing, delay = UNVEILED_MS): AnimatedValue {
  const plays = isNew();
  const value = createAnimatedValue(plays ? 0 : 1);
  if (plays) whenSeen(() => void value.timing(1, { duration, easing, delay }));
  return value;
}

/** What a fill says. `primary` says nothing: it is the ink. */
export type TakuTone = "primary" | "brand" | "positive" | "warning" | "destructive";
const TONE = {
  primary: "primary",
  brand: "accents-brand",
  positive: "status-positive",
  warning: "status-warning",
  destructive: "status-critical",
} as const satisfies Record<TakuTone, keyof Tokens>;

/**
 * True on a fill of the brand color, which has one ink in light and dark. An accessor, because the
 * component that draws the fill may change its tone while what stands on it stays.
 */
const OnAccent = context<() => boolean>(() => false);

/**
 * The colors to draw with where a component stands. Call it while the component is set up, and read each
 * color where it is drawn, so it follows the ground.
 */
function inks() {
  const onAccent = OnAccent();
  return {
    onAccent,
    strong: () => (onAccent() ? "text-accent-foreground" : "text-foreground"),
    soft: () => (onAccent() ? "text-accent-foreground" : "text-labels-secondary"),
    quiet: () => (onAccent() ? "text-accent-foreground/80" : "text-muted-foreground"),
    /** The fill of [tone]: on the brand color itself only its ink stands out. */
    fill: (tone: TakuTone): string => token(onAccent() && (tone === "primary" || tone === "brand") ? "accent-foreground" : TONE[tone]),
  };
}

/** An opaque [paint] at [alpha]. */
const faded = (paint: string, alpha: number) => paint.slice(0, 7) + Math.round(alpha * 255).toString(16).padStart(2, "0");

/** Extends a control lower than the touch target to it, and one that is [round] to its sides too, without changing its look. */
const touchSlop = (height: number, round = false) => {
  const slop = Math.max(0, (token("size-touch-target") - height) / 2);
  return { top: slop, bottom: slop, ...(round ? { left: slop, right: slop } : {}) };
};

const shownIn = (...surfaces: string[]) => surfaces.includes(String(host.params.surface));
/** True below a card's own frame, where another card's frame would nest one whole card in another. */
const InsideCard = context(false);

export interface TakuSurfaceProps {
  children?: JSX.Element;
  /** Around the content. By default none in the Feed and in Chat, whose card already has it, and in a Panel, whose cards stand on its page. */
  padding?: number;
  gap?: number;
  class?: string;
}

/**
 * The root of a project. It paints a background only on a screen of its own; elsewhere the host's shows.
 * Text inside takes its color, where text outside any surface is black in light and dark alike.
 */
export function TakuSurface(props: TakuSurfaceProps): JSX.Element {
  return (
    <View
      class={`flex-1 text-foreground ${shownIn("chat", "panels", "feed", "inline") ? "" : "bg-background"} ${props.class ?? ""}`}
      style={{
        padding: props.padding ?? token(shownIn("feed", "panels", "chat") ? "space-none" : "space-standard"),
        gap: props.gap ?? token("space-regular"),
      }}
    >
      {props.children}
    </View>
  );
}

export type TakuIconName =
  | "plane" | "train" | "car" | "map" | "locate" | "home" | "bed" | "utensils" | "coffee" | "bag"
  | "chef-hat" | "package" | "truck"
  | "wallet" | "coins" | "budget" | "tag"
  | "check" | "checklist" | "calendar" | "clock" | "hourglass" | "bell"
  | "dumbbell" | "run" | "stand" | "heart" | "droplet" | "flame" | "leaf" | "moon" | "sun" | "cloud" | "bolt"
  | "play" | "pause" | "skip-back" | "skip-forward" | "waveform" | "earbuds" | "comment" | "send"
  | "book" | "music" | "photos" | "sliders" | "sparkles" | "file-attachment" | "lock" | "wifi" | "arrow-right" | "arrow-up-right" | "close";

/** A plane seen from above, flying right, around (0, 0). */
const PLANE = "M8 0C8-1 6.6-1.3 5.4-1.3L2-1.3-1.6-7-3.4-7-1.7-1.3-4.8-1.3-6.2-3.2-7.6-3.2-6.7 0-7.6 3.2-6.2 3.2-4.8 1.3-1.7 1.3-3.4 7-1.6 7 2 1.3 5.4 1.3C6.6 1.3 8 1 8 0Z";

export interface TakuIconProps {
  name: TakuIconName;
  /** By default 16, as beside a card's title. */
  size?: number;
}

/** A small glyph in the ink of the text beside it. */
export function TakuIcon(props: TakuIconProps): JSX.Element {
  const { fill } = inks();
  return <Glyph name={props.name} size={sized(props.size, token("space-standard"))} ink={fill("primary")} />;
}

/** Whether [name] is drawn. A card is not type checked, and one with a name of its own has no icon. */
const isIcon = (name: unknown): name is TakuIconName => typeof name === "string" && (name === "plane" || [lines.paths, lines.fills, glyphs.paths].some((paths) => Object.hasOwn(paths, name)));

function Glyph(props: { name: TakuIconName; size: number; ink: string }): JSX.Element {
  return (
    <Canvas
      style={{ width: props.size, height: props.size }}
      draw={(cx, { width }) => {
        if (isIcon(props.name)) drawGlyph(cx, props.name, width, props.ink);
      }}
    />
  );
}

/** One line that comes back to where it began. */
const OUTLINE = /^M[^M]*z$/i;

/** [name] in a square of [size] at the origin. A [solid] one is a shape, for a size at which a line is lost: its own, or its outline filled. */
function drawGlyph(cx: CanvasRenderingContext2D, name: TakuIconName, size: number, ink: string, solid = false) {
  cx.fillStyle = cx.strokeStyle = ink;
  const line = (lines.paths as Record<string, string>)[name];
  const shape = !line || solid ? { ...lines.fills, ...glyphs.paths }[name as string] : undefined;
  if (!line && !shape) {
    cx.translate(size / 2, size / 2);
    cx.rotate(-Math.PI / 4);
    cx.scale(size / 18, size / 18);
    return cx.fill(new Path2D(PLANE));
  }
  cx.scale(size / lines.grid, size / lines.grid);
  if (shape) return cx.fill(new Path2D(shape));
  cx.lineWidth = lines.width;
  cx.lineCap = cx.lineJoin = "round";
  if (solid && OUTLINE.test(line!)) cx.fill(new Path2D(line!));
  cx.stroke(new Path2D(line!));
}

interface Brand {
  names: string[];
  /** What a round mark stands on. One without it is a shape of its own. */
  ground?: string;
  /** Several colors run from the lower left to the upper right. */
  shapes: { d: string; color: string | string[]; line?: number }[];
}

/** A card is not type checked, so a text can arrive as anything: a number is read as it is written, and what is no text is none. */
const wording = (value: unknown): string => (typeof value === "string" ? value : typeof value === "number" ? String(value) : "");
/** What a card is handed is often an empty string where nothing is known, which takes no room here. */
const given = (value: unknown) => wording(value).trim() || undefined;
/** What a card is handed to call: nothing, where it is no function. */
const handler = <T extends (event: never) => void>(value: T | undefined): T | undefined => (typeof value === "function" ? value : undefined);

const plainName = (name: string) => wording(name).trim().toLowerCase().replace(/\s+/g, " ");
/** "Delta" and "Delta Air Lines", and "国泰航空公司", but not a name that only has another in it. */
const brandOf = (name: string): Brand | undefined => {
  const said = plainName(name);
  return (brands.marks as Brand[]).find(({ names }) => names.some((known) => said === known || said.startsWith(`${known} `) || (/[^\x00-\x7f]/.test(known) && said.startsWith(known))));
};
/** "HC" of "Harbour Coffee", "JR" of "JR 东海", and the first character of a name that is not Latin. */
const initials = (name: string) => {
  const said = wording(name).trim();
  const words = said.split(/\s+/).filter((word, index, all) => /^[a-z0-9]/i.test(word) && /^[a-z0-9]/i.test(all[0]!));
  if (!words.length) return [...said][0] ?? "";
  return /^[A-Z0-9]{2}$/.test(words[0]!) ? words[0]! : words.slice(0, 2).map((word) => word[0]!.toUpperCase()).join("");
};
/** Whether its mark is a shape of its own, which needs room around it on any ground. */
const standsFree = (name: string) => brandOf(name)?.ground === undefined && brandOf(name) !== undefined;
const groundOf = (name: string) => brands.grounds[[...plainName(name)].reduce((sum, character) => (sum * 31 + character.codePointAt(0)!) % 9973, 7) % brands.grounds.length]!;

export interface TakuBrandMarkProps {
  /** As people say it: "Air Canada", "国泰航空", "Starbucks". A name that is not known gets its first letters. */
  name: string;
  /** By default 16, as beside a card's title. */
  size?: number;
}

/** The mark of an airline, a shop or a service, for a title row. The name stands beside it in words. */
export function TakuBrandMark(props: TakuBrandMarkProps): JSX.Element {
  return <Mark name={props.name} size={sized(props.size, token("space-standard"))} corner="rounded-full" />;
}

function Mark(props: { name: string; size: number; corner: string }): JSX.Element {
  const brand = () => brandOf(props.name);
  const ground = () => (brand() ? brand()!.ground : groundOf(props.name));
  return (
    <View
      testID="brand-mark"
      accessibilityElementsHidden
      importantForAccessibility="no-hide-descendants"
      class={`items-center justify-center ${ground() ? `overflow-hidden ${props.corner}` : ""}`}
      style={{ width: props.size, height: props.size, backgroundColor: ground() ?? "transparent" }}
    >
      <If when={brand()} else={<Letters name={props.name} size={props.size} />}>
        {(known) => (
          <Canvas
            class="absolute inset-(--space-none)"
            draw={(cx, { width }) => {
              cx.scale(width / brands.grid, width / brands.grid);
              cx.lineCap = cx.lineJoin = "round";
              for (const { d, color, line } of known().shapes) {
                cx.fillStyle = cx.strokeStyle = typeof color === "string" ? color : slope(cx, color);
                cx.lineWidth = line ?? 0;
                if (line) cx.stroke(new Path2D(d));
                else cx.fill(new Path2D(d));
              }
            }}
          />
        )}
      </If>
    </View>
  );
}

/** The first letters of a name in a square of [size], on its ground. */
function Letters(props: { name: string; size: number }): JSX.Element {
  return <Text class="font-semibold" style={{ color: brands.ink, fontSize: props.size * (initials(props.name).length > 1 ? 0.42 : 0.56), lineHeight: props.size }}>{initials(props.name)}</Text>;
}

/** [colors] across a mark, evenly apart. */
function slope(cx: CanvasRenderingContext2D, colors: string[]) {
  const gradient = cx.createLinearGradient(0, brands.grid, brands.grid, 0);
  colors.forEach((color, index) => gradient.addColorStop(index / (colors.length - 1), color));
  return gradient;
}

/** A picture of the project's own, imported ("./assets/logo.png"), or anything drawn. */
export type TakuLogo = ImageAsset | JSX.Element;
const isPicture = (logo: TakuLogo): logo is ImageAsset => typeof logo === "object" && logo !== null && "url" in logo;

function Logo(props: { logo: TakuLogo }): JSX.Element {
  return <>{isPicture(props.logo) ? <Image src={props.logo} fadeDuration={0} class="size-(--space-standard) rounded-full object-contain" /> : props.logo}</>;
}

export interface TakuCardProps {
  children?: JSX.Element;
  /** What the card is, small and quiet: its content is the headline. */
  title?: string;
  subtitle?: string;
  /** Before the title, 16 high: a `TakuIcon`, a `TakuBrandMark`, or an imported picture of the source's logo. */
  icon?: TakuLogo;
  /**
   * `accent` fills the card with the brand color, for the one thing that cannot wait; `subtle` sets a part
   * apart. In the Feed publish an `accent` card with `layout.surface: "media"`, so it reaches the frame's edge.
   */
  tone?: "default" | "accent" | "subtle";
  /** At the end of the title row: a word or two ("Today", "41%"), a badge or one compact control. */
  trailing?: JSX.Element;
  padding?: number;
  gap?: number;
  class?: string;
}

/** The edge of a card: one pixel, as Home draws it around a card of the Feed. */
const cardEdge = () => ({ borderWidth: 1 / pixelRatio(), borderColor: token("separators-card-edge") });
const CARD_FILL = { default: "bg-card", accent: "bg-accent", subtle: "bg-muted" };
const CARD_INK = { default: "text-foreground", accent: "text-accent-foreground", subtle: "" };

/** One card. In the Feed, in Chat and inside another card, one without a tone keeps its content and draws no second frame. */
export function TakuCard(props: TakuCardProps): JSX.Element {
  const inside = InsideCard();
  const groundOnAccent = OnAccent();
  const tone = () => props.tone ?? "default";
  const framed = () => tone() !== "default" || (!inside && !shownIn("feed", "chat"));
  // A part of a card has the corner that is concentric with the card's.
  const corner = inside ? "rounded-(--radius-medium-elements)" : "rounded-(--radius-cards-and-menus)";
  return (
    <OnAccent.Provider value={() => tone() === "accent" || (tone() === "subtle" && groundOnAccent())}>
      <InsideCard.Provider value={true}>
        <View
          class={`${CARD_INK[tone()]} ${framed() ? `${corner} ${CARD_FILL[tone()]}` : ""} ${props.class ?? ""}`}
          style={{
            padding: props.padding ?? token(framed() ? "space-regular" : "space-none"),
            gap: props.gap ?? token("space-regular"),
            ...(framed() && tone() === "default" ? cardEdge() : {}),
          }}
        >
          <If when={props.title || props.subtitle || props.icon || props.trailing}>
            <CardHeader title={props.title} subtitle={props.subtitle} icon={props.icon} trailing={props.trailing} />
          </If>
          {props.children}
        </View>
      </InsideCard.Provider>
    </OnAccent.Provider>
  );
}

function CardHeader(props: Pick<TakuCardProps, "title" | "subtitle" | "icon" | "trailing">): JSX.Element {
  const { soft, quiet } = inks();
  return (
    <View class="flex-row items-center justify-between gap-(--space-regular)">
      <View class="shrink gap-(--space-extra-tight)">
        <View class="flex-row items-center gap-(--space-tight)">
          <If when={props.icon}><Logo logo={props.icon} /></If>
          <If when={props.title}>
            <Text role="header" class={`shrink truncate text-sm ${soft()}`}>{props.title}</Text>
          </If>
        </View>
        <If when={props.subtitle}>
          <Text class={`text-xs ${quiet()}`}>{props.subtitle}</Text>
        </If>
      </View>
      {typeof props.trailing === "string" ? <Text class={`text-sm tabular-nums ${soft()}`}>{props.trailing}</Text> : props.trailing}
    </View>
  );
}

/** The sky is a photograph by day and by night; the others are light alone. All of them follow the appearance. */
export type TakuScene = "sky" | "sunset" | "emerald" | "aurora";
const SCENE = {
  sky: ["scene-sky-high", "scene-sky-middle", "scene-sky-low"],
  sunset: ["scene-sunset-high", "scene-sunset-middle", "scene-sunset-low"],
  emerald: ["scene-emerald-high", "scene-emerald-middle", "scene-emerald-low"],
  aurora: ["scene-aurora-high", "scene-aurora-middle", "scene-aurora-low"],
} as const satisfies Record<TakuScene, readonly (keyof Tokens)[]>;

export interface TakuSceneCardProps extends Pick<TakuCardProps, "children" | "title" | "icon" | "trailing" | "class"> {
  scene?: TakuScene;
}

/**
 * A card that shows a place: a scene to its edge, its title on the scene, and a `TakuGlassFrame` below for
 * the facts. In the Feed publish it with `layout.surface: "media"`. One on a page, never one in another card.
 */
export function TakuSceneCard(props: TakuSceneCardProps): JSX.Element {
  return (
    <InsideCard.Provider value={true}>
      <View class={`gap-(--space-tight) overflow-hidden rounded-(--radius-cards-and-menus) p-(--space-tight) text-foreground ${props.class ?? ""}`}>
        <Canvas class="absolute inset-(--space-none)" draw={(cx, { width, height }) => drawScene(cx, width, height, props.scene ?? "sky")} />
        <If when={props.title || props.icon || props.trailing}>
          <View class="p-(--space-small)">
            <CardHeader title={props.title} icon={props.icon} trailing={props.trailing} />
          </View>
        </If>
        {props.children}
      </View>
    </InsideCard.Provider>
  );
}

function drawScene(cx: CanvasRenderingContext2D, width: number, height: number, scene: TakuScene) {
  const ground = cx.createLinearGradient(0, 0, 0, height);
  SCENE[scene].forEach((name, step) => ground.addColorStop(step / 2, token(name)));
  const cover = () => {
    cx.fillStyle = ground;
    cx.fillRect(0, 0, width, height);
  };
  cover();
  if (scene === "sky") {
    const scale = Math.max(width / sky.size.width, height / sky.size.height);
    const [wide, high] = [sky.size.width * scale, sky.size.height * scale];
    const photograph = () => cx.drawImage(sky, (width - wide) / 2, (height - high) / 2, wide, high);
    photograph();
    if (colorScheme() === "dark") {
      // Night is the same clouds: more contrast, no color of their own, and then the color of moonlight.
      cx.globalCompositeOperation = "multiply";
      photograph();
      photograph();
      cx.globalCompositeOperation = "saturation";
      cx.fillStyle = "black";
      cx.fillRect(0, 0, width, height);
      cx.globalCompositeOperation = "multiply";
      cover();
      cx.globalCompositeOperation = "source-over";
      drawStars(cx, width, height * 0.4);
    }
  } else {
    // Light from one corner, so the gradient is a sky and not a swatch.
    const glow = cx.createRadialGradient(width * 0.85, height, 0, width * 0.85, height, width * 0.8);
    glow.addColorStop(0, faded(token(SCENE[scene][2]), 0.9));
    glow.addColorStop(1, faded(token(SCENE[scene][2]), 0));
    cx.fillStyle = glow;
    cx.fillRect(0, 0, width, height);
  }
  const sheen = cx.createLinearGradient(0, 0, 0, height);
  sheen.addColorStop(0, token("scene-sheen"));
  sheen.addColorStop(1, faded(token("scene-sheen"), 0));
  cx.fillStyle = sheen;
  cx.fillRect(0, 0, width, height);
}

/** The same stars each time: steps of the golden ratio never line up. */
function drawStars(cx: CanvasRenderingContext2D, width: number, height: number) {
  cx.fillStyle = token("labels-tertiary");
  for (let star = 1; star <= width / 8; star++) {
    cx.globalAlpha = 0.25 + ((star * 7) % 10) / 14;
    cx.beginPath();
    cx.arc(((star * 0.618) % 1) * width, ((star * 0.7549) % 1) ** 1.6 * height, star % 6 ? 0.4 : 0.7, 0, Math.PI * 2);
    cx.fill();
  }
  cx.globalAlpha = 1;
}

export interface TakuGlassFrameProps {
  children?: JSX.Element;
  /** The brighter band along the bottom, in one row: the price or the gate on the left, one button on the right. */
  footer?: JSX.Element;
  class?: string;
}

/** Frosted glass over a scene, with a lit rim. Only in a `TakuSceneCard`: on a plain card there is nothing to frost. */
export function TakuGlassFrame(props: TakuGlassFrameProps): JSX.Element {
  return (
    <View
      class={`gap-(--space-tight) overflow-hidden border border-scene-glass-rim bg-scene-glass-fill p-(--space-tight) ${props.class ?? ""}`}
      style={{
        // Concentric with the card around it.
        borderRadius: token("radius-cards-and-menus") - token("space-tight"),
        backdropFilter: `blur(${token("blur-lg")}px)`,
        // Hides nothing. A masked blur is a plain one, where the platform's own material would gray the scene.
        maskImage: "linear-gradient(black, black)",
      }}
    >
      <View class={`flex-1 ${props.footer ? "p-(--space-small)" : "p-(--space-tight)"}`}>{props.children}</View>
      <If when={props.footer}>
        <View class="flex-row items-center justify-between gap-(--space-regular) rounded-(--radius-compact-cards) bg-scene-glass-inner p-(--space-regular)">
          {props.footer}
        </View>
      </If>
    </View>
  );
}

/** `primary` is the one action a card is for; the others stay quiet. `brand` is only for what cannot wait. */
export type TakuButtonVariant = "primary" | "brand" | "secondary" | "ghost" | "destructive";
const BUTTON_FILL: Record<TakuButtonVariant, string> = {
  primary: "bg-primary disabled:bg-fills-tag-background",
  brand: "bg-accent disabled:bg-fills-tag-background",
  secondary: "bg-secondary disabled:bg-fills-tag-background",
  ghost: "",
  destructive: "bg-destructive disabled:bg-fills-tag-background",
};
/** On the brand color the main button is ink in light and dark, as everything there is. */
const ON_ACCENT_FILL = "bg-accent-foreground disabled:bg-fills-tag-background";
const BUTTON_INK = {
  primary: "primary-foreground",
  brand: "accent-foreground",
  secondary: "secondary-foreground",
  ghost: "foreground",
  destructive: "destructive-foreground",
} as const satisfies Record<TakuButtonVariant, keyof Tokens>;

export interface TakuButtonProps {
  /** What happens, in one to three words: "Reply", "Pay $12". With `iconOnly` it is what a screen reader says. */
  label: string;
  onPress?: () => void;
  /** Before the label: `sparkles` for what Taku does. */
  icon?: TakuIconName;
  /** A round button of the icon alone, 48 wide, for what everybody knows by its sign. */
  iconOnly?: boolean;
  /** By default `primary`, also where a card names one that does not exist. */
  variant?: TakuButtonVariant;
  disabled?: boolean;
  /** Its action is running: it takes no presses and screen readers say it is busy. Say so in `label` ("Sending…"). */
  loading?: boolean;
  /** 32 high instead of 40, and 32 wide with `iconOnly`; it still takes presses over the full touch target. */
  compact?: boolean;
  accessibilityLabel?: string;
}

export function TakuButton(props: TakuButtonProps): JSX.Element {
  const { onAccent } = inks();
  const variant = (): TakuButtonVariant => {
    const asked = props.variant;
    // The brand color does not show on itself.
    return asked === undefined || !Object.hasOwn(BUTTON_FILL, asked) || (onAccent() && asked === "brand") ? "primary" : asked;
  };
  const inked = () => onAccent() && variant() === "primary";
  const off = () => props.disabled || props.loading;
  const ink = (): string => {
    if (off()) return token("labels-placeholder");
    if (inked()) return token("labels-on-ink");
    return token(onAccent() && (variant() === "secondary" || variant() === "ghost") ? "accent-foreground" : BUTTON_INK[variant()]);
  };
  const round = () => Boolean(props.iconOnly) && isIcon(props.icon);
  const height = () => token(props.compact ? "size-button-compact" : round() ? "size-button-comfortable" : "size-button-default");
  const shape = () => (round() ? "self-center" : `gap-(--space-tight) ${props.compact ? "px-(--space-regular)" : "px-(--space-standard)"}`);
  return (
    <Button
      disabled={off()}
      busy={props.loading}
      onPress={() => props.onPress?.()}
      accessibilityLabel={props.accessibilityLabel ?? props.label}
      hitSlop={touchSlop(height(), round())}
      class={`flex-row items-center justify-center rounded-full ${shape()} ${TRANSITION} ${FOCUS_RING} ${inked() ? ON_ACCENT_FILL : BUTTON_FILL[variant()]}`}
      style={{ minHeight: height(), ...(round() ? { width: height() } : {}) }}
      activeStyle={pressed("control")}
    >
      <If when={isIcon(props.icon) ? props.icon : undefined}>
        {(name) => <Glyph name={name()} size={token(round() && !props.compact ? "space-section" : "space-standard")} ink={ink()} />}
      </If>
      <If when={!round()}>
        <Text class={`shrink truncate font-medium ${props.compact ? "text-sm" : "text-base"}`} style={{ color: ink() }}>{props.label}</Text>
      </If>
    </Button>
  );
}

export interface TakuPressableProps {
  children?: JSX.Element;
  onPress?: () => void;
  /** How much of the card it is, which says how far it gives. By default a `control`. */
  size?: TakuPressSize;
  /** What a press does, where the texts inside do not say it. */
  accessibilityLabel?: string;
  selected?: boolean;
  disabled?: boolean;
  class?: string;
}

/** Any shape of your own that answers a press as the buttons do: a photograph, a row, a drawn dial. */
export function TakuPressable(props: TakuPressableProps): JSX.Element {
  return (
    <Button
      selected={props.selected}
      disabled={props.disabled}
      onPress={() => props.onPress?.()}
      accessibilityLabel={props.accessibilityLabel}
      class={`${TRANSITION} ${FOCUS_RING} ${props.class ?? ""}`}
      activeStyle={pressed(props.size ?? "control")}
      disabledStyle={{ opacity: token("opacity-disabled") }}
    >
      {props.children}
    </Button>
  );
}

export interface TakuChipProps {
  label: string;
  selected?: boolean;
  disabled?: boolean;
  onPress?: () => void;
  accessibilityLabel?: string;
}

/** One choice of a few, or a filter. Not a label: a chip answers a press. */
export function TakuChip(props: TakuChipProps): JSX.Element {
  return (
    <Button
      selected={props.selected}
      disabled={props.disabled}
      onPress={() => props.onPress?.()}
      accessibilityLabel={props.accessibilityLabel ?? props.label}
      hitSlop={touchSlop(token("size-button-compact"))}
      class={`group min-h-(--size-button-compact) flex-row items-center justify-center rounded-full bg-secondary px-(--space-regular) selected:bg-primary disabled:bg-fills-tag-background ${TRANSITION} ${FOCUS_RING}`}
      activeStyle={pressed("control")}
    >
      <Text
        class="truncate text-sm font-medium text-secondary-foreground group-selected:text-primary-foreground group-disabled:text-labels-placeholder"
      >
        {props.label}
      </Text>
    </Button>
  );
}

export type TakuBadgeTone = "neutral" | "brand" | "positive" | "warning" | "destructive";
const BADGE_DOT: Record<Exclude<TakuBadgeTone, "neutral">, string> = {
  brand: "bg-accents-brand",
  positive: "bg-status-positive",
  warning: "bg-status-warning",
  destructive: "bg-status-critical",
};

export interface TakuBadgeProps {
  label: string;
  tone?: TakuBadgeTone;
}

/** A state worth noticing: late, failed, low. The words say it; the dot's color only repeats it. */
export function TakuBadge(props: TakuBadgeProps): JSX.Element {
  const dot = () => (props.tone && props.tone !== "neutral" ? BADGE_DOT[props.tone] : null);
  return (
    <View class="flex-row">
      <View class="flex-row items-center gap-(--space-tight) rounded-full bg-secondary px-(--space-small) py-(--space-extra-tight)">
        <If when={dot()}>
          <View class={`size-(--size-status-dot) rounded-full ${dot()}`} />
        </If>
        <Text class="truncate text-xs font-medium text-labels-secondary">{props.label}</Text>
      </View>
    </View>
  );
}

export interface TakuInputProps {
  value: string;
  onChange: (value: string) => void;
  onSubmit?: () => void;
  /** An example value; `label` names the field. */
  placeholder?: string;
  label?: string;
  /** What is wrong and how to fix it. */
  error?: string;
  disabled?: boolean;
}

export function TakuInput(props: TakuInputProps): JSX.Element {
  return (
    <View class="gap-(--space-small)" style={{ opacity: props.disabled ? token("opacity-disabled") : 1 }}>
      <If when={props.label}>
        <Text class="text-xs text-labels-secondary">{props.label}</Text>
      </If>
      <Input
        value={props.value}
        disabled={props.disabled}
        onChange={({ value }) => props.onChange(value)}
        onSubmit={() => props.onSubmit?.()}
        placeholder={props.placeholder}
        accessibilityLabel={props.label ?? props.placeholder}
        accessibilityState={{ invalid: Boolean(props.error) }}
        class="min-h-(--size-field-height) rounded-full bg-input px-(--space-standard) py-(--space-regular) text-base text-foreground caret-ring placeholder:text-labels-placeholder"
      />
      <If when={props.error}>
        <Text accessibilityLiveRegion="polite" class="text-xs text-labels-destructive">{props.error}</Text>
      </If>
    </View>
  );
}

export interface TakuTabItem {
  id: string;
  label: string;
}

export interface TakuTabsProps {
  items: TakuTabItem[];
  value: string;
  onChange: (id: string) => void;
}

/** Two to four views of the same thing, over the full width. */
export function TakuTabs(props: TakuTabsProps): JSX.Element {
  return <SegmentTrack items={props.items} value={props.value} onChange={props.onChange} even />;
}

export interface TakuSegmentedProps {
  items: TakuTabItem[];
  value: string;
  onChange: (id: string) => void;
  /** What is chosen: "Size". */
  accessibilityLabel?: string;
}

/** One of two to five short options, each as wide as its word: a size, a unit, a range. */
export function TakuSegmented(props: TakuSegmentedProps): JSX.Element {
  return <SegmentTrack items={props.items} value={props.value} onChange={props.onChange} accessibilityLabel={props.accessibilityLabel} />;
}

/**
 * Labels with one fill that travels to the selected one. The fill and the labels in its ink are a layer over the
 * others, seen through one clip: a label the fill is half way across is in both colors, split where the edge is.
 */
function SegmentTrack(props: TakuSegmentedProps & { even?: boolean }): JSX.Element {
  const track = signal(0);
  const cells = signal<Record<string, { left: number; width: number }>>({});
  const cell = () => `min-h-(--size-button-compact) items-center justify-center ${props.even ? "flex-1 px-(--space-small)" : "shrink px-(--space-standard)"}`;
  const label = "truncate text-sm font-medium";
  const night = () => colorScheme() === "dark";
  const opening = () => {
    const at = cells()[props.value];
    return at && track() > 0 ? `inset(0px ${track() - at.left - at.width}px 0px ${at.left}px round ${token("radius-full")}px)` : undefined;
  };
  return (
    <View class={`rounded-full bg-secondary p-(--space-tight) ${props.even ? "" : "self-start"}`} accessibilityLabel={props.accessibilityLabel}>
      <Tabs class="flex-row">
        <Each of={props.items} key={(item) => item.id}>
          {(item) => (
            <Tab
              selected={item().id === props.value}
              onPress={() => {
                if (item().id !== props.value) props.onChange(item().id);
              }}
              hitSlop={touchSlop(token("size-button-compact"))}
              class={`${cell()} rounded-full ${TRANSITION} ${FOCUS_RING}`}
              activeStyle={pressed("control")}
            >
              <Text class={`${label} text-muted-foreground`}>{item().label}</Text>
            </Tab>
          )}
        </Each>
      </Tabs>
      <View
        testID="segment-ink"
        accessibilityElementsHidden
        importantForAccessibility="no-hide-descendants"
        onLayout={({ bounds }) => track.set(bounds.size.width)}
        class="absolute inset-(--space-tight) flex-row"
        style={{
          pointerEvents: "none",
          opacity: opening() ? 1 : 0,
          backgroundColor: token(night() ? "primary" : "backgrounds-primary"),
          clipPath: opening() ?? "none",
          transitionProperty: "clip-path",
          transitionDuration: reduceMotion() ? 0 : 300,
          transitionTimingFunction: "cubic-bezier(0.3, 0, 0.1, 1)",
        }}
      >
        <Each of={props.items} key={(item) => item.id}>
          {(item) => (
            <View class={cell()} onLayout={({ bounds }) => cells.update((all) => ({ ...all, [item().id]: { left: bounds.origin.x, width: bounds.size.width } }))}>
              <Text class={label} style={{ color: token(night() ? "primary-foreground" : "foreground") }}>{item().label}</Text>
            </View>
          )}
        </Each>
      </View>
    </View>
  );
}

export interface TakuDialogProps {
  open: boolean;
  /** The decision: "Delete this plan?". */
  title: string;
  /** Only a consequence the title does not say. */
  body?: string;
  /** The result, as a verb: "Delete". */
  confirmLabel?: string;
  cancelLabel?: string;
  destructive?: boolean;
  /** The confirmed action is running. */
  loading?: boolean;
  /** Without it the dialog only closes. */
  onConfirm?: () => void;
  onClose?: () => void;
  children?: JSX.Element;
}

export function TakuDialog(props: TakuDialogProps): JSX.Element {
  return (
    <Dialog
      open={props.open}
      animation="fade"
      role={props.destructive ? "alertdialog" : "dialog"}
      accessibilityLabel={props.title}
      accessibilityDescription={props.body}
      onOpenChange={({ open }) => {
        if (!open) props.onClose?.();
      }}
      backdropClass="bg-overlays-scrim"
      class="m-auto w-(--size-dialog-width) max-w-full gap-(--space-standard) rounded-(--radius-sheets) bg-popover p-(--space-standard)"
    >
      <Text role="header" class="text-center text-base font-medium text-popover-foreground">{props.title}</Text>
      <If when={props.body}>
        <Text class="text-base text-labels-secondary">{props.body}</Text>
      </If>
      {props.children}
      <View class="flex-row gap-(--space-small)">
        <If when={props.onClose}>
          <View class="flex-1">
            <TakuButton label={props.cancelLabel ?? "Cancel"} variant="secondary" onPress={() => props.onClose?.()} />
          </View>
        </If>
        <If when={props.onConfirm}>
          <View class="flex-1">
            <TakuButton
              label={props.confirmLabel ?? "Confirm"}
              variant={props.destructive ? "destructive" : "primary"}
              loading={props.loading}
              onPress={() => props.onConfirm?.()}
            />
          </View>
        </If>
      </View>
    </Dialog>
  );
}

export interface TakuSectionHeaderProps {
  title: string;
  detail?: string;
}

export function TakuSectionHeader(props: TakuSectionHeaderProps): JSX.Element {
  const { strong, quiet } = inks();
  return (
    <View class="flex-row items-baseline justify-between gap-(--space-small)">
      <Text role="header" class={`text-sm font-medium ${strong()}`}>{props.title}</Text>
      <If when={props.detail}>
        <Text class={`text-xs tabular-nums ${quiet()}`}>{props.detail}</Text>
      </If>
    </View>
  );
}

export interface TakuKeyValueProps {
  label: string;
  value: string;
  /** The one row the reader came for: a heavier value, not a colored one. */
  accent?: boolean;
}

export function TakuKeyValue(props: TakuKeyValueProps): JSX.Element {
  const { strong, quiet } = inks();
  return (
    <View class="flex-row items-baseline justify-between gap-(--space-standard)">
      <Text class={`text-sm ${quiet()}`}>{props.label}</Text>
      <Text class={`shrink text-right text-sm tabular-nums ${strong()} ${props.accent ? "font-semibold" : ""}`}>{props.value}</Text>
    </View>
  );
}

/** Between groups that space alone does not separate. */
export function TakuDivider(): JSX.Element {
  return <View class="h-(--size-divider) bg-border" />;
}

export interface TakuEmptyStateProps {
  title: string;
  message?: string;
}

export function TakuEmptyState(props: TakuEmptyStateProps): JSX.Element {
  return (
    <View class="items-center gap-(--space-tight) py-(--space-section)">
      <Text class="text-center text-base font-medium text-foreground">{props.title}</Text>
      <If when={props.message}>
        <Text class="text-center text-sm text-muted-foreground">{props.message}</Text>
      </If>
    </View>
  );
}

export interface TakuSwitchProps extends Pick<SwitchProps, "checked" | "disabled" | "onChange" | "accessibilityLabel"> {
  /** Before the switch, on one row that answers a press anywhere. Without it, give `accessibilityLabel`. */
  label?: string;
}

/** A setting that takes effect at once: `checked`, and `onChange={({ checked }) => ...}`. */
export function TakuSwitch(props: TakuSwitchProps): JSX.Element {
  return (
    <Switch
      checked={props.checked}
      disabled={props.disabled}
      onChange={(event) => props.onChange?.(event)}
      accessibilityLabel={props.accessibilityLabel ?? props.label}
      hitSlop={touchSlop(token(props.label ? "size-touch-target" : "size-toggle-medium-height"))}
      class={`${props.label ? "min-h-(--size-touch-target) flex-row-reverse items-center justify-between gap-(--space-regular)" : ""} rounded-full ${FOCUS_RING}`}
      disabledStyle={{ opacity: token("opacity-toggle-disabled") }}
      trackClass="h-(--size-toggle-medium-height) w-(--size-toggle-medium-width) rounded-full bg-separators-default p-(--space-tight) transition-colors checked:bg-accents-brand motion-reduce:transition-none"
      thumbClass="size-(--size-toggle-medium-thumb) rounded-full bg-backgrounds-primary transition-transform checked:translate-x-(--size-toggle-medium-thumb) checked:bg-labels-solid motion-reduce:transition-none"
    >
      <If when={props.label}>
        <Text class="shrink text-base text-foreground">{props.label}</Text>
      </If>
    </Switch>
  );
}

export interface TakuSliderProps extends Pick<SliderProps, "min" | "max" | "disabled" | "accessibilityLabel"> {
  value: number;
  /** What the value is a whole number of once the finger is up, counted from `min`; 1 by default, and 0 for any value. The thumb never moves in steps. */
  step?: number;
  /** Many times during a drag, with round numbers between the steps too: show them as they are. At the end once more, with the step it comes to rest on. */
  onChange?: (event: { value: number }) => void;
  /** Once, on a step, where the user let go: save here. */
  onChangeEnd?: (event: { value: number }) => void;
}

const decimals = (value: number) => (/\.(\d+)/.exec(String(value))?.[1] ?? "").length;
/** The value nearest [value] that a range takes, which counts in [step] from [min] and ends at [max] whatever that is. */
const onStep = (value: number, min: number, max: number, step: number) => {
  if (step <= 0) return value;
  const below = min + Math.floor((value - min) / step) * step;
  const above = Math.min(max, below + step);
  return Number((value - below < above - value ? below : above).toFixed(Math.max(decimals(min), decimals(max), decimals(step))));
};
/** [value] in a power of ten well below [step], and in no more decimals: a price that is dragged has no cents. */
const betweenSteps = (value: number, min: number, max: number, step: number) => {
  if (step <= 0) return value;
  const power = Math.max(-decimals(step), Math.ceil(Math.log10(step)) - 2);
  return Math.min(max, Math.max(min, Number((Math.round(value / 10 ** power) * 10 ** power).toFixed(Math.max(0, -power)))));
};
/** How long the thumb takes from where it was let go to its step. */
const SNAP_MS = 190;

/**
 * A value picked along a track. The thumb is where the finger is at every pixel, whatever the step, and slides to the
 * nearest one when it is let go; the numbers of the card say each value on the way and turn to the last.
 */
export function TakuSlider(props: TakuSliderProps): JSX.Element {
  const [min, max, step] = [() => props.min ?? 0, () => props.max ?? 100, () => props.step ?? 1];
  /** Between touch and release NSH takes any value. A key or a screen reader has no finger down and goes by steps. */
  const touched = signal(false);
  const sliding = signal<number | undefined>(undefined);
  let changes = 0;
  let said: number | undefined;
  const say = (value: number) => {
    if (value === said) return;
    said = value;
    props.onChange?.({ value });
  };
  const letGo = () => {
    changes = 0;
    touched.set(false);
    touching.set(false);
    letGoAt = performance.now();
    dragging.set(false);
  };
  const slide = (from: number, to: number) => {
    const began = performance.now();
    const frame = () => {
      if (touched()) return;
      const left = Math.max(0, 1 - (performance.now() - began) / SNAP_MS);
      sliding.set(left > 0 ? to + (from - to) * left ** 3 : undefined);
      if (left > 0) requestAnimationFrame(frame);
    };
    frame();
  };
  return (
    <View
      onTouchStartCapture={() => {
        said = undefined;
        sliding.set(undefined);
        touched.set(true);
        touching.set(true);
      }}
      onTouchEndCapture={() => {
        touched.set(false);
        touching.set(false);
      }}
      onTouchCancelCapture={letGo}
    >
      <Slider
        value={sliding() ?? props.value}
        min={min()}
        max={max()}
        step={touched() ? 0 : step()}
        disabled={props.disabled}
        accessibilityLabel={props.accessibilityLabel}
        onChange={({ value }) => {
          // The first change may be a press on the track, which is a jump the numbers turn to.
          if (++changes > 1) dragging.set(true);
          say(betweenSteps(Number(value), min(), max(), step()));
        }}
        onChangeEnd={({ value }) => {
          const [from, to] = [Number(value), onStep(Number(value), min(), max(), step())];
          letGo();
          say(to);
          said = undefined;
          if (from !== to && !reduceMotion()) slide(from, to);
          props.onChangeEnd?.({ value: to });
        }}
        disabledStyle={{ opacity: token("opacity-disabled") }}
        trackClass="h-(--size-touch-target) justify-center"
        indicatorClass="h-(--space-tight) rounded-full bg-secondary"
        rangeClass="rounded-full bg-primary"
        thumbClass={`size-(--space-section) rounded-full bg-primary transition-transform duration-[190ms] ease-out data-dragging:scale-115 motion-reduce:transition-none ${FOCUS_RING}`}
      />
    </View>
  );
}

export interface TakuProgressProps extends Pick<ProgressProps, "accessibilityLabel"> {
  /** From 0 to 100, or to `max`. */
  value?: number;
  /** What `value` is when all is done, such as the number of tasks; 100 by default. */
  max?: number;
  tone?: TakuTone;
  /** In points; by default a thin line. */
  height?: number;
}

/** How far something is: `value={40}` of 100, `value={1} max={3}` of three. */
export function TakuProgress(props: TakuProgressProps): JSX.Element {
  const { fill } = inks();
  const done = () => percent(props.value, props.max);
  return (
    <Progress
      value={done()}
      accessibilityLabel={props.accessibilityLabel}
      trackClass="overflow-hidden rounded-full bg-secondary"
      trackStyle={{ height: props.height ?? token("space-tight") }}
      // Full width and clipped to the value: a change moves the clip and lays nothing out.
      indicatorClass={`h-full w-full ${TRANSITION}`}
      indicatorStyle={{ backgroundColor: fill(props.tone ?? "primary"), clipPath: `inset(0% ${100 - done()}% 0% 0% round ${token("radius-full")}px)` }}
    />
  );
}

/** One place of a text that turns: what passes through its window, the character it ends on last. */
interface Reel {
  strip: string[];
  /** The slot the first of [strip] has on the reel. */
  first: number;
  /** Which slot is in the window. */
  at: AnimatedValue;
}

const lastSlot = (reel: Reel) => reel.first + reel.strip.length - 1;

/** [reel] stopped at [at] and sent on to [now]: only what is in the window stays before it, however often this happens. */
function sentOn(reel: Reel, at: number, now: string): Reel {
  const inWindow = reel.strip.map((_, index) => index).filter((index) => Math.abs(reel.first + index - at) < 1);
  const [start, end] = [inWindow[0]!, inWindow.at(-1)!];
  const strip = reel.strip.slice(start, end + 1);
  const arrives = end === reel.strip.length - 1 && strip.at(-1) === now;
  return { strip: arrives ? strip : [...strip, now], first: reel.first + start, at: reel.at };
}

/** A code turns character by character; a text of another length is another word and turns as one. */
const characterPlaces = (from: string, to: string) => {
  const [old, next] = [[...from], [...to]];
  return old.length === next.length ? next.map((now, index) => ({ was: old[index]!, now })) : [{ was: from, now: to }];
};

const TEXT_TURN = { duration: 280, easing: [0.25, 0.1, 0.2, 1] as Easing, stagger: 28 };

interface CodeReelsProps {
  text: string;
  /** What stood here before the component did. */
  from?: string;
  class: string;
  /** At rest the text is made smaller where it does not fit; one that long is not turned. */
  fit?: boolean;
}

/**
 * A text whose places turn from what they were to what they are, and pass nothing in between. At rest it is
 * plain text. A change while it turns sends the reels on from where they are, so nothing jumps.
 */
function CodeReels(props: CodeReelsProps): JSX.Element {
  const turning = signal<Reel[] | undefined>(undefined);
  const height = signal(0);
  const resting = signal(untracked(() => (props.from && isNew() ? props.from : props.text)));
  let shown = untracked(resting);
  let latest = 0;
  let delay = shown === untracked(() => props.text) ? 0 : UNVEILED_MS;
  /** The reels have been stopped to be sent on, and where they stand is not known yet. */
  let stopping = false;
  const rest = (text: string) => {
    latest++;
    stopping = false;
    shown = text;
    resting.set(text);
    turning.set(undefined);
  };
  /** Turns from [shown] to [next]. [stops] says where the reels that turned were stopped. */
  const turn = (next: string, stops: number[]) => {
    const [from, running, started] = [shown, turning(), ++latest];
    shown = next;
    const places = characterPlaces(from, next);
    const moves: Promise<unknown>[] = [];
    const reels = places.map(({ was, now }, index): Reel => {
      const slot = index - places.length;
      const before = running?.at(slot);
      const reel = before && before.strip.at(-1) === was
        ? sentOn(before, stops.at(slot)!, now)
        : { strip: now === was ? [now] : [was, now], first: 0, at: createAnimatedValue(0) };
      if (reel.strip.length > 1) {
        moves.push(reel.at.timing(lastSlot(reel), { duration: TEXT_TURN.duration, easing: TEXT_TURN.easing, delay: delay + TEXT_TURN.stagger * moves.length }));
      }
      return reel;
    });
    delay = 0;
    if (moves.length === 0) return rest(next);
    turning.set(reels);
    void Promise.all(moves).then(() => {
      if (started === latest) rest(next);
    });
  };
  effect(() => {
    // How far a place turns is known once the text it starts from has been laid out.
    const [next, ready] = [props.text, height() > 0 && onScreen()];
    untracked(() => {
      if (next === shown && !stopping) return;
      if (shown === "" || reduceMotion() || (props.fit && next.length > FITS)) return rest(next);
      // Whatever comes while the reels are being stopped is read once they have.
      if (!ready || stopping) return;
      const running = turning();
      if (!running) return turn(next, []);
      stopping = true;
      const stopped = ++latest;
      void Promise.all(running.map((reel) => reel.at.stop())).then((stops) => {
        if (stopped !== latest) return;
        stopping = false;
        turn(untracked(() => props.text), stops.map(({ value }) => value));
      });
    });
  });
  return (
    <If
      when={turning()}
      else={
        <Text
          adjustsFontSizeToFit={props.fit}
          minimumFontScale={props.fit ? 0.5 : undefined}
          onLayout={({ bounds }) => height.set(bounds.size.height)}
          class={`${props.fit ? "self-stretch truncate text-center" : "shrink"} ${props.class}`}
        >
          {resting()}
        </Text>
      }
    >
      {(now) => (
        <View accessible accessibilityLabel={props.text} class="flex-row overflow-hidden" style={{ height: height() || undefined, maskImage: REEL_WINDOW }}>
          {now().map((reel) => <ReelWindow {...reel} height={height()} class={props.class} />)}
        </View>
      )}
    </If>
  );
}

/** Characters that fit beside another side of a card in the largest text they are set in. */
const FITS = 6;
/** Characters come and go through a soft edge, above and below where any character reaches. The window is one line high. */
const REEL_WINDOW = `linear-gradient(transparent, black ${SOFT_EDGE * 100}%, black ${100 - SOFT_EDGE * 100}%, transparent)`;

/** A space at the edge of a text has no width, and here each character is a text. */
const unbroken = (text: string) => text.replaceAll(" ", "\u00a0");

function ReelWindow(props: Reel & { height: number; class: string }): JSX.Element {
  const last = lastSlot(props);
  return (
    <View>
      {props.strip.map((text, index) => {
        const slot = props.first + index;
        // The one it ends on holds the place open, the others pass over it.
        return (
          <View
            class={slot === last ? "" : "absolute top-(--space-none) left-(--space-none)"}
            style={props.strip.length === 1 ? undefined : { transform: [{ translateY: props.at.interpolate({ inputRange: [slot - 1, slot, slot + 1], outputRange: [props.height, 0, -props.height] }) }] }}
          >
            <Text class={props.class}>{unbroken(text)}</Text>
          </View>
        );
      })}
    </View>
  );
}

/** Changes that come closer together than this follow something, a finger or a clock, and are shown as they come. */
const FOLLOWS_MS = 80;

/** A `TakuSlider` of the card is being dragged. No number turns meanwhile: each says where the finger is. */
const dragging = signal(false);
/** A finger is on one: its next change is the first that numbers follow, so they learn before it how wide digits are. */
const touching = signal(false);
/** When a finger last let go of one. The change it leaves behind is the last of nothing that follows it, however soon it comes. */
let letGoAt = -Infinity;

/**
 * Lays [texts] out once, unseen, each as it would stand in a line of [class], and tells how large each is. It has no
 * size itself, so the host does not take it for content. And it is scaled to nothing rather than transparent: the
 * runtime only guesses how wide a text is that a list has not come to yet, but not one below a scale.
 */
function Measure(props: { class: string; texts: string[]; onMeasured: (text: string, size: { width: number; height: number }) => void }): JSX.Element {
  return (
    <View accessibilityElementsHidden importantForAccessibility="no-hide-descendants" class="absolute top-(--space-none) left-(--space-none) size-(--space-none) items-start" style={{ pointerEvents: "none", transform: [{ scale: 0 }] }}>
      {props.texts.map((text) => <Text class={`shrink-0 whitespace-nowrap ${props.class}`} onLayout={({ bounds }) => props.onMeasured(text, bounds.size)}>{unbroken(text)}</Text>)}
    </View>
  );
}

interface RollingProps {
  /** Aligned to the end or the center by its class, it grows away from there. */
  class: string;
  text: string;
  mode?: "direct" | "continuous";
  live?: boolean;
  /** How long a change takes, where something else moves with the number. */
  duration?: number;
  /** Behind the number, on its line, and moved by it. */
  unit?: string;
  unitClass?: string;
}

/**
 * A number that turns to its next value, see `rolling.ts`. At rest it is plain text, and while it follows a finger all
 * its digits have the same room, so that nothing beside it moves as they change. What it takes in its line is laid
 * out with every frame, so the unit, and whatever a card has beside the number, moves with it, and only sideways: what
 * stands in the line never changes its height.
 */
function Rolling(props: RollingProps): JSX.Element {
  const turning = signal<{ places: Place[]; progress: Signal<number> } | undefined>(undefined);
  const resting = signal(untracked(() => props.text));
  /** The number that is turned to as soon as its characters have been laid out, and what is known of them. */
  const awaited = signal<string | undefined>(undefined);
  let widths: Record<string, number> = {};
  let line = 0;
  let shown = untracked(resting);
  let asked = shown;
  let changed = -FOLLOWS_MS;
  let coming: number | undefined;
  /** It shows each value as it comes, and is not back at rest since. */
  const following = signal(false);
  /** How wide the characters are that a number is made of while it follows. */
  const even: Record<string, number> = {};
  /** Nothing tells the last of the changes that come close together, but that no other follows. */
  const calm = signal(0);
  let calming: ReturnType<typeof setTimeout> | undefined;
  const passes = () => props.mode === "continuous";
  const needed = (next: string) => untracked(() => [...new Set([...(turning() ? [] : extents(shown, passes())), ...extents(next, passes())])]);
  const measured = (text: string, { width, height }: { width: number; height: number }) => {
    [widths[text], line] = [width, height];
    const next = untracked(awaited);
    if (next !== undefined && needed(next).every((each) => each in widths)) awaited.set(undefined);
  };
  const rest = (text: string) => {
    cancelAnimationFrame(coming);
    shown = text;
    widths = {};
    awaited.set(undefined);
    resting.set(text);
    turning.set(undefined);
  };
  const follow = (next: string) => {
    clearTimeout(calming);
    calming = setTimeout(() => calm.update((times) => times + 1), FOLLOWS_MS);
    const places = evenly(next, even);
    if (places) {
      cancelAnimationFrame(coming);
      shown = next;
      widths = {};
      awaited.set(undefined);
      turning.set({ places, progress: signal(0) });
    } else rest(next);
    following.set(true);
  };
  const go = (next: string) => {
    const running = turning();
    following.set(false);
    const [old, now] = [numeral(shown)!.value, numeral(next)!.value];
    const places = turnTo(shown, next, widths, passes(), running && { places: running.places, progress: running.progress() });
    if (!places) return rest(next);
    const [progress, began] = [signal(0), performance.now()];
    const duration = props.duration ?? (passes() && old !== undefined && now !== undefined ? countingTime(now - old) : TURN_MS);
    shown = next;
    widths = {};
    turning.set({ places, progress });
    const frame = () => {
      const part = (performance.now() - began) / duration;
      if (part >= 1) return rest(next);
      progress.set(eased(LAND, part));
      coming = requestAnimationFrame(frame);
    };
    cancelAnimationFrame(coming);
    coming = requestAnimationFrame(frame);
  };
  cleanup(() => {
    cancelAnimationFrame(coming);
    clearTimeout(calming);
  });
  effect(() => {
    const [next, seen, live, dragged] = [props.text, props.duration !== undefined || onScreen(), props.live, dragging(), awaited(), calm()];
    untracked(() => {
      const time = performance.now();
      const follows = live ?? (dragged || (next !== asked && changed > letGoAt && time - changed < FOLLOWS_MS));
      if (next !== asked) [asked, changed] = [next, time];
      if (follows) return next === shown ? undefined : follow(next);
      // Once it no longer follows, its digits go from the room they had in common to their own.
      if (next === shown && !(following() && turning())) {
        following.set(false);
        return awaited.set(undefined);
      }
      if (reduceMotion() || !alike(shown, next)) {
        following.set(false);
        return rest(next);
      }
      if (!seen) return;
      if (needed(next).every((text) => text in widths)) go(next);
      else awaited.set(next);
    });
  });
  const side = () => (/\btext-right\b/.test(props.class) ? "justify-end" : /\btext-center\b/.test(props.class) ? "justify-center" : "");
  return (
    <View class={`shrink flex-row items-baseline ${side()}`}>
      <If when={turning()} else={<Text class={`shrink ${props.class}`}>{resting()}</Text>}>
        {(now) => (
          <View accessible accessibilityLabel={props.text} class="flex-row">
            {standing(now()).map((place) => <PlaceReel {...place} class={props.class} height={line} />)}
          </View>
        )}
      </If>
      <If when={props.unit}><Text class={props.unitClass}>{props.unit}</Text></If>
      <If when={awaited()}>{(next) => <Measure class={props.class} texts={needed(next())} onMeasured={measured} />}</If>
      <If when={touching() || props.live !== undefined || following()}>
        <Measure class={props.class} texts={evens(props.text)} onMeasured={(text, { width }) => { even[text] = width; }} />
      </If>
    </View>
  );
}

/** The places of a turn, each told by the progress of that one: the turn that follows it may have more of them, or fewer. */
const standing = ({ places, progress }: { places: Place[]; progress: Signal<number> }) =>
  places.map((place) => ({ ...place, progress, testID: `place-${place.key}` }));

/** One place of a number that turns. An unseen digit holds its line open, also where the place is on its way out. */
function PlaceReel(props: Place & { progress: Signal<number>; height: number; class: string; testID: string }): JSX.Element {
  const still = props.from === props.to && props.glyphs.length === 1;
  // A place that was sent on once its reel had left the window has nothing on it: only its room is left to close.
  const turns = !still && props.glyphs.length > 0;
  // The window is as wide as its widest character, and wider, since a digit set tight reaches out of its own room. It
  // stays on the middle of the place, and each character on that of the window: what is wider than the place comes and
  // goes over both its sides alike, not over what is beside the number.
  const wide = turns ? Math.max(...props.glyphs.map(({ width }) => width)) + 2 * token("space-tight") : 0;
  return (
    <View testID={props.testID} class="shrink-0 items-start" style={{ width: props.room(props.progress()), opacity: along(props.alpha, props.progress()) }}>
      <Text
        class={`shrink-0 whitespace-nowrap ${props.class} ${still ? "" : "opacity-0"}`}
        style={still ? { transform: [{ translateX: inset(props, props.glyphs[0]!.width, props.progress()) }] } : undefined}
      >
        {still ? unbroken(props.glyphs[0]!.text) : "0"}
      </Text>
      <If when={turns}>
        <View class="absolute top-(--space-none) overflow-hidden" style={{ left: inset(props, wide, props.progress()), width: wide, height: props.height, maskImage: REEL_WINDOW }}>
          {props.glyphs.map(({ slot, text, width }) => (
            <View
              class="absolute top-(--space-none)"
              style={{ left: (wide - width) / 2, transform: [{ translateY: (slot - props.from - (props.to - props.from) * props.progress()) * props.height }] }}
            >
              <Text class={props.class}>{text}</Text>
            </View>
          ))}
        </View>
      </If>
    </View>
  );
}

export interface TakuRollingNumberProps {
  /** With what belongs to it: 72, "¥18,000", "23°". */
  value: string | number;
  /**
   * `direct`, for what is counted or paid: only the digits that change turn, straight to what they are now.
   * `continuous`, for what is measured, a temperature, a charge, a share: it goes through the values between.
   */
  mode?: "direct" | "continuous";
  /**
   * The value follows a finger: it is shown as it comes, with the same room for every digit, and the last one is turned to once this is false. While a
   * `TakuSlider` of the card is dragged it is so by itself.
   */
  live?: boolean;
  /** The text's own classes, by default the display face in the size of a tile's number. */
  class?: string;
}

/** A number that turns to its next value. At rest it is plain text. */
export function TakuRollingNumber(props: TakuRollingNumberProps): JSX.Element {
  const { strong } = inks();
  return <Rolling text={wording(props.value)} mode={props.mode} live={props.live} class={props.class ?? `font-display text-3xl tracking-tight ${strong()}`} />;
}

export interface TakuTextRollProps {
  /** A code, a time or a word or two: "C48", "18:40", "Boarding". */
  text: string;
  /** What it was before the card was there: the first time the card is shown, it turns from that. */
  from?: string;
  /** The text's own classes. */
  class?: string;
}

/** A short text whose characters turn, one after the other, to what they are now. The ones that stay stand still. */
export function TakuTextRoll(props: TakuTextRollProps): JSX.Element {
  const { strong } = inks();
  return <CodeReels text={wording(props.text)} from={wording(props.from)} class={props.class ?? `text-base ${strong()}`} />;
}

export type TakuMotionEnter = "fadeIn" | "fadeInUp" | "scaleIn";

export interface TakuMotionProps {
  children?: JSX.Element;
  enter?: TakuMotionEnter;
  /** Milliseconds; 40 more for each next group makes them arrive in order. */
  delay?: number;
  duration?: number;
  class?: string;
}

/** Brings its content in once, when a new card is first seen. For an effect of your own use `createMotion`. */
export function TakuMotion(props: TakuMotionProps): JSX.Element {
  const enters: Record<TakuMotionEnter, NonNullable<MotionOptions["initial"]>> = {
    fadeIn: { opacity: 0 },
    fadeInUp: { opacity: 0, translateY: token("space-small") },
    scaleIn: { opacity: 0, scale: 0.96 },
  };
  const { opacity, translateY = 0, scale = 1 } = enters[props.enter ?? "fadeInUp"];
  const plays = isNew();
  const motion = createMotion({ initial: plays ? { opacity, translateY, scale } : {} });
  if (plays) {
    whenSeen(() => void motion.play(
      { keyframes: { opacity: [0, 1], translateY: [translateY, 0], scale: [scale, 1] }, easing: SETTLE },
      { duration: props.duration ?? 240, delay: props.delay },
    ));
  }
  return <View class={props.class} style={motion.style}>{props.children}</View>;
}

const METRIC_SIZE = { xs: "text-xl", sm: "text-2xl", md: "text-3xl", lg: "text-5xl", xl: "text-6xl" };
const METRIC_INK = { default: "", brand: "text-accents-brand", destructive: "text-labels-destructive" };

export interface TakuMetricProps {
  value: string | number;
  /** Small, on the number's baseline: "%", "/200 GB", and a word a little apart, "km". */
  unit?: string;
  /** What is counted, above the number. Leave it out where the card's title says it. */
  label?: string;
  /** What it means or compares with, below. */
  detail?: string;
  /** By default `lg`. `xl` for a card that is only this; `sm` in a half-width card; `xs` for one of four in a two by two. */
  size?: "xs" | "sm" | "md" | "lg" | "xl";
  /** `center` where several stand in columns. */
  align?: "start" | "center";
  /** Only for a number that is itself the news. */
  tone?: "default" | "brand" | "destructive";
  /** How a new value is reached, see `TakuRollingNumber`: `continuous` for what is measured. */
  mode?: TakuRollingNumberProps["mode"];
  /** The value follows a finger that is not on a `TakuSlider`, see `TakuRollingNumber`. */
  live?: boolean;
}

/** The number a card is about, which turns to its next value. */
export function TakuMetric(props: TakuMetricProps): JSX.Element {
  const { onAccent, strong, quiet } = inks();
  const ink = () => (!onAccent() && METRIC_INK[props.tone ?? "default"]) || strong();
  const size = () => (props.size !== undefined && Object.hasOwn(METRIC_SIZE, props.size) ? props.size : "lg");
  const centered = () => props.align === "center";
  return (
    <View class={centered() ? "items-center" : ""} accessible accessibilityLabel={[given(props.label), [given(props.value), given(props.unit)].filter(Boolean).join(" "), given(props.detail)].filter(Boolean).join(", ")}>
      <If when={props.label}>
        <Text class={`text-sm ${quiet()}`}>{props.label}</Text>
      </If>
      <View class="flex-row">
        <Rolling text={wording(props.value)} mode={props.mode} live={props.live} class={`font-display tracking-tighter ${METRIC_SIZE[size()]} ${ink()}`}
          unit={props.unit} unitClass={`${/^[/%°]/.test(wording(props.unit)) ? "ml-(--space-extra-tight)" : "ml-(--space-compact)"} text-base ${strong()}`} />
      </View>
      <If when={props.detail}>
        <Text class={`${size() === "xs" ? "text-xs" : "text-sm"} tabular-nums ${centered() ? "text-center" : ""} ${quiet()}`}>{props.detail}</Text>
      </If>
    </View>
  );
}

/** One side of a card with two: a small line, the large one, and a smaller line for each of [below]. */
interface Side {
  above?: string;
  value: string;
  /** Keeps the room of [above] while there is none, so that the card stays as high when it comes. */
  roomAbove?: boolean;
  /** What [value] was, where the card says that it changed: it turns from that and is brought out. */
  before?: string;
  below: (string | undefined)[];
}

/** Two sides of equal weight with what lies between them, each centered in a third of the width. */
function Sides(props: { from: Side; to: Side; children: JSX.Element }): JSX.Element {
  return (
    <View class="flex-row">
      <SideColumn {...props.from} />
      <View class="flex-1 items-center justify-between pt-(--space-extra-tight) pb-(--space-tight)">{props.children}</View>
      <SideColumn {...props.to} />
    </View>
  );
}

function SideColumn(props: Side): JSX.Element {
  const { soft, quiet } = inks();
  const emphasis = createMotion();
  let brought = untracked(() => (isNew() ? props.before : props.value));
  effect(() => {
    if (props.before === undefined || props.value === brought || !onScreen()) return;
    const delay = brought === props.before ? 200 + UNVEILED_MS : 200;
    brought = props.value;
    void emphasis.play({ keyframes: { scale: [1, 1.06, 1] }, duration: 320, delay });
  });
  return (
    <View class="flex-1 items-center gap-(--space-tight)">
      <If when={props.above || props.roomAbove}>
        <Text class={`truncate text-base ${quiet()}`}>{props.above ?? " "}</Text>
      </If>
      <View class={`items-center gap-(--space-tight) self-stretch transition-transform duration-[280ms] ease-out motion-reduce:transition-none ${props.roomAbove && !props.above ? "-translate-y-(--space-regular)" : ""}`}>
        <View class="items-center self-stretch" style={{ transform: emphasis.transform }}>
          <CodeReels text={props.value} from={props.before} fit class={`font-display text-4xl ${soft()}`} />
        </View>
        {props.below.filter(Boolean).map((line) => (
          <Text class={`text-center text-xs tabular-nums ${soft()}`}>{line}</Text>
        ))}
      </View>
    </View>
  );
}

export interface TakuRouteStop {
  /** The short name: "PVG", "上海虹桥". Without one the place is the large line. */
  code?: string;
  /** The city or the place in full; `city` and `name` say the same. */
  label?: string;
  city?: string;
  name?: string;
  /** With a time, it is the large line and the code stands above it. Leave it out until it is known. */
  time?: string;
  /** "Nov 2", "11 月 2 日". */
  date?: string;
  /** Terminal, gate, platform. */
  detail?: string;
}

/** A departure to choose from. */
export interface TakuRouteTime {
  from: string;
  to: string;
  /** "上午", "Morning". */
  label?: string;
}

export interface TakuRouteProps {
  /**
   * `card` is the full-width scene card, `tile` a square for half the width, `pill` one line 64 high. Each is a
   * whole card: publish them in the Feed as `media`, half `media` and `control`. Without one it is the two
   * ends and the way between them, for a card of your own.
   */
  variant?: "card" | "tile" | "pill";
  from: TakuRouteStop;
  to: TakuRouteStop;
  /** Who runs it: "Air Canada", "JR 东海". Its `TakuBrandMark` leads the title row; without a carrier, or with one that only says "航班", a plane does. */
  carrier?: string;
  /** The name its mark goes by, where `carrier` says more: "Air Canada" for "加航 · 国航联营". */
  brand?: string;
  /** Its logo instead of the mark: an imported picture, or anything drawn 16 high. */
  logo?: TakuLogo;
  carrierIcon?: TakuLogo;
  /** "EK 801", "のぞみ 23". */
  number?: string;
  /** "3h 7m". */
  duration?: string;
  /** What is settled, at the end of the title row with a check: "Flight booked", "已值机". `true` says "Flight booked". */
  booked?: string | boolean;
  /** What is not as planned: "晚 12 分钟". */
  status?: string;
  /** How much of the way is done, from 0 to 100; leave it out for a trip that is not under way. */
  progress?: number;
  icon?: "plane" | "dot";
  /** What else is worth a few words, on a line of its own where there is room: "Seat 32A · Booking X7K2P". */
  meta?: string;
  /** What leads a `pill`, up to 40 high: a `TakuIcon`, an image. By default a `TakuPlane`. */
  leading?: JSX.Element;
  /** In the footer of a `card`: the price, the gate or the seat, and a few words about it. */
  fact?: { value: string; label?: string };
  /** In the footer of a `card`: one `TakuButton variant="secondary"`. */
  action?: JSX.Element;
  /** In the footer of a `card`: up to four real departures, behind a button. The one that is chosen gives both ends their times. */
  times?: TakuRouteTime[];
  /** Which of `times` it is; without it the card keeps its own. */
  chosen?: number;
  onChoose?: (event: { index: number }) => void;
  scene?: TakuScene;
}

/** Names that say what the card is and not who runs the trip: "航线示意", "Flight details". They have no mark of their own. */
const NO_CARRIER = /^(?:(?:我的)?(?:航班|航线|航程|行程|机票|飞行|航空公司)(?:信息|详情|示意图?|路线|安排|动态|计划|概览)?|(?:my |your )?(?:flights?|airlines?|routes?|trips?)(?: (?:info|information|details?|overview|plan|status|route))?)$/;
const knownStop = (stop: TakuRouteStop, time?: string): TakuRouteStop & { code: string } => {
  const [code, place] = [given(stop.code), given(stop.label) ?? given(stop.city) ?? given(stop.name)];
  return { code: code ?? place ?? "", label: code && place !== code ? place : undefined, time: given(time) ?? given(stop.time), date: given(stop.date), detail: given(stop.detail) };
};
const inChinese = () => locale().startsWith("zh");

/** From one place to another: a flight, a train, a ride. */
export function TakuRoute(props: TakuRouteProps): JSX.Element {
  const own = signal<number | undefined>(undefined);
  const chosen = () => props.chosen ?? own();
  const time = () => props.times?.[chosen() ?? -1];
  const from = () => knownStop(props.from, time()?.from);
  const to = () => knownStop(props.to, time()?.to);
  const [carrier, number, booked, status, meta] = [() => given(props.carrier), () => given(props.number), () => (props.booked === true ? "Flight booked" : given(props.booked)), () => given(props.status), () => given(props.meta)];
  const known = () => ({ ...props, from: from(), to: to(), carrier: carrier(), number: number(), duration: given(props.duration), status: status(), meta: meta() });
  const said = () => [`${stopSaid(from())} → ${stopSaid(to())}`, carrier(), number(), given(props.duration), booked(), status(), meta()].filter(Boolean).join(", ");
  const mark = () => {
    const name = [given(props.brand), carrier()].find((each) => each && !NO_CARRIER.test(plainName(each)));
    return props.logo ?? props.carrierIcon ?? (name ? <TakuBrandMark name={name} /> : <TakuIcon name="plane" />);
  };
  const settled = () => (
    <If when={booked()}>
      <View class="flex-row items-center gap-(--space-tight)">
        <TakuIcon name="check" />
        <Text class="text-sm text-labels-secondary">{booked()}</Text>
      </View>
    </If>
  );
  const fact = () => props.fact ?? (props.times?.length ? timesFact(props.times.length, time()) : undefined);
  const choose = (index: number) => {
    own.set(index);
    props.onChoose?.({ index });
  };
  return (
    <>
      {props.variant === "pill" ? (
        <TakuPill
          leading={props.leading ?? <TakuPlane />}
          title={[from().code, locale().startsWith("en") ? "to" : "→", to().code].join(" ")}
          subtitle={[[from().date ?? from().time, given(props.duration)].filter(Boolean).join(" "), status(), meta()].filter(Boolean).join(", ")}
        />
      ) : props.variant === "tile" ? (
        <TakuSceneCard class="aspect-square" scene={props.scene} title={carrier() ?? number()} icon={mark()} trailing={carrier() ? number() : undefined}>
          <TakuGlassFrame class="flex-1">
            <RouteTimeline {...known()} said={said()} />
          </TakuGlassFrame>
        </TakuSceneCard>
      ) : props.variant === "card" ? (
        <TakuSceneCard scene={props.scene} title={carrier() ?? number()} icon={mark()} trailing={settled()}>
          <TakuGlassFrame footer={fact() || props.action ? <RouteFooter fact={fact()} action={props.action} times={props.times} chosen={chosen()} icon={props.icon} onChoose={choose} /> : undefined}>
            <RouteWay {...known()} number={carrier() ? number() : undefined} said={said()} />
          </TakuGlassFrame>
        </TakuSceneCard>
      ) : (
        <RouteWay {...known()} said={said()} />
      )}
    </>
  );
}

const timesFact = (count: number, chosen?: TakuRouteTime) => {
  const part = given(chosen?.label);
  if (inChinese()) return chosen ? { value: part ? `${part}出发` : chosen.from, label: "已选时刻" } : { value: "时刻待定", label: `${count} 个时刻可选` };
  return chosen ? { value: part ?? chosen.from, label: "Departure chosen" } : { value: "Time open", label: count === 1 ? "1 departure" : `${count} departures` };
};
const stopSaid = (stop: TakuRouteStop) => [stop.code, stop.label, stop.date, stop.time, stop.detail].filter(Boolean).join(" ");
const dayAndPlace = (stop: TakuRouteStop) => [stop.date, stop.label].filter(Boolean).join(" · ");
const side = (stop: TakuRouteStop, roomAbove: boolean): Side => ({
  above: stop.time ? stop.code : undefined,
  roomAbove,
  value: stop.time ?? stop.code ?? "",
  below: [dayAndPlace(stop), stop.detail],
});

/** The way is drawn from the first stop to the last, once, when the card is new. */
const createRouteReveal = () => createEntrance(640, [0.45, 0, 0.2, 1]);

function RouteWay(props: TakuRouteProps & { said: string }): JSX.Element {
  const { strong, soft, quiet, fill } = inks();
  const reveal = createRouteReveal();
  return (
    <View accessible accessibilityLabel={props.said} class="gap-(--space-small)">
      <Sides from={side(props.from, !!props.times?.length)} to={side(props.to, !!props.times?.length)}>
        <TakuTextRoll text={props.number ?? ""} class={`truncate text-sm ${quiet()}`} />
        <Canvas
          class="h-(--space-relaxed) w-full"
          draw={(cx, { width, height }) => {
            cx.beginPath();
            cx.rect(0, 0, reveal.mul(width), height);
            cx.clip();
            drawArc(cx, width, height, props.progress, props.icon ?? "plane", fill("primary"), fill("brand"));
          }}
        />
        <View class="items-center">
          <Text class={`text-center text-xs tabular-nums ${soft()}`}>{props.duration ?? ""}</Text>
          <If when={props.status}>
            <Text class={`text-center text-xs font-medium ${strong()}`}>{props.status}</Text>
          </If>
        </View>
      </Sides>
      <If when={props.meta}>
        <Text class={`text-center text-xs tabular-nums ${soft()}`}>{props.meta}</Text>
      </If>
    </View>
  );
}

/** The two stops one below the other, on a dashed line. */
function RouteTimeline(props: TakuRouteProps & { said: string }): JSX.Element {
  const reveal = createRouteReveal();
  const stop = (at: TakuRouteStop) => (
    <View class="gap-(--space-extra-tight)">
      <Text class="truncate text-base font-medium tabular-nums text-foreground">{[at.time, at.code].filter(Boolean).join(" ")}</Text>
      <Text class="truncate text-xs text-labels-secondary">{dayAndPlace(at) || (at.detail ?? "")}</Text>
    </View>
  );
  return (
    <View accessible accessibilityLabel={props.said} class="flex-1 flex-row gap-(--space-small)">
      <Canvas
        class="h-full w-(--space-relaxed)"
        draw={(cx, { width, height }) => {
          const [halo, dot, inset] = [9, 4, 20];
          cx.beginPath();
          cx.rect(0, 0, width, reveal.mul(height));
          cx.clip();
          cx.fillStyle = cx.strokeStyle = token("labels-placeholder");
          for (const y of [inset, height - inset]) {
            cx.globalAlpha = 0.48;
            cx.beginPath();
            cx.arc(width / 2, y, halo, 0, Math.PI * 2);
            cx.fill();
            cx.globalAlpha = 1;
            cx.beginPath();
            cx.arc(width / 2, y, dot, 0, Math.PI * 2);
            cx.fill();
          }
          cx.setLineDash([2, 2]);
          cx.beginPath();
          cx.moveTo(width / 2, inset + halo);
          cx.lineTo(width / 2, height - inset - halo);
          cx.stroke();
        }}
      />
      <View class="flex-1 justify-between">
        {stop(props.from)}
        <Text class="truncate text-sm tabular-nums text-labels-secondary">{[props.duration, props.status, props.meta].filter(Boolean).join(" · ")}</Text>
        {stop(props.to)}
      </View>
    </View>
  );
}

function RouteFooter(props: Pick<TakuRouteProps, "fact" | "action" | "times" | "chosen" | "icon"> & { onChoose: (index: number) => void }): JSX.Element {
  const open = signal(false);
  const label = () => {
    if (inChinese()) return `${props.chosen === undefined ? "查看" : "更换"}${props.icon === "dot" ? "" : "航班"}时刻`;
    return props.chosen === undefined ? "See times" : "Change time";
  };
  return (
    <View class="flex-1">
      <Layer shown={!open()} away="-translate-y-(--space-tight)" class="justify-between gap-(--space-regular)">
        <View class="shrink">
          <TakuRollingNumber value={props.fact?.value ?? ""} class="font-display text-2xl tracking-tight text-foreground" />
          <If when={props.fact?.label}>
            <Text class="truncate text-sm text-muted-foreground">{props.fact?.label}</Text>
          </If>
        </View>
        <View class="shrink-0 flex-row items-center gap-(--space-tight)">
          {props.action}
          <If when={props.times?.length}><TakuButton variant="secondary" label={label()} onPress={() => open.set(true)} /></If>
        </View>
      </Layer>
      <If when={props.times?.length}>
        <Layer shown={open()} away="translate-y-(--space-tight)" class="absolute inset-(--space-none) gap-(--space-tight)">
          <Each of={props.times ?? []}>
            {(time, index) => (
              <TakuPressable
                class={`h-full flex-1 items-center justify-center rounded-(--radius-medium-elements) ${index() === props.chosen ? "bg-primary" : "bg-secondary"}`}
                selected={index() === props.chosen}
                accessibilityLabel={`${time().from} → ${time().to}`}
                onPress={() => {
                  props.onChoose(index());
                  open.set(false);
                }}
              >
                <Text class={`truncate text-base font-medium tabular-nums ${index() === props.chosen ? "text-primary-foreground" : "text-foreground"}`}>{time().from}</Text>
                <Text class={`truncate text-xs tabular-nums ${index() === props.chosen ? "text-primary-foreground" : "text-muted-foreground"}`}>{inChinese() ? `${time().to} 抵达` : `to ${time().to}`}</Text>
              </TakuPressable>
            )}
          </Each>
          <TakuPressable class="h-full items-center justify-center px-(--space-tight)" accessibilityLabel={inChinese() ? "收起" : "Close"} onPress={() => open.set(false)}>
            <TakuIcon name="close" />
          </TakuPressable>
        </Layer>
      </If>
    </View>
  );
}

/** One of two rows that share a place: it leaves at once and comes when the other is gone. Unseen it takes no presses. */
function Layer(props: { shown: boolean; away: string; class: string; children: JSX.Element }): JSX.Element {
  return (
    <View
      accessibilityElementsHidden={!props.shown}
      importantForAccessibility={props.shown ? "auto" : "no-hide-descendants"}
      class={`flex-row items-center ease-out transition-[opacity,transform] motion-reduce:transition-none ${props.class} ${props.shown ? "duration-[180ms] delay-[110ms]" : `opacity-0 duration-[90ms] ${props.away}`}`}
      style={{ pointerEvents: props.shown ? "auto" : "none" }}
    >
      {props.children}
    </View>
  );
}

/** The way between two stops: a dashed arc that fades toward the end, solid where it is behind the vehicle. */
function drawArc(cx: CanvasRenderingContext2D, width: number, height: number, progress: number | undefined, icon: "plane" | "dot", ink: string, live: string) {
  const stop = token("space-extra-tight");
  const [start, end, base, rise] = [stop, width - stop, height - stop * 1.5, height - stop * 4];
  /** A point of the arc and the way it points there. */
  const at = (share: number) => ({
    x: start + (end - start) * share,
    y: base - 4 * rise * share * (1 - share),
    turn: Math.atan2(-4 * rise * (1 - 2 * share), end - start),
  });
  const leg = (from: number, to: number) => {
    if (to <= from) return;
    cx.beginPath();
    cx.moveTo(at(from).x, at(from).y);
    for (let step = 1; step <= 24; step++) {
      const point = at(from + ((to - from) * step) / 24);
      cx.lineTo(point.x, point.y);
    }
    cx.stroke();
  };
  cx.lineWidth = stop * 0.75;
  cx.lineCap = "round";
  cx.lineJoin = "round";
  const margin = (stop * 2) / (end - start);
  const clear = ((icon === "plane" ? 6 : 4) * stop) / (end - start);
  const vehicle = progress === undefined ? undefined : clear + ((1 - clear * 2) * percent(progress)) / 100;
  if (vehicle !== undefined) {
    cx.strokeStyle = ink;
    leg(margin, vehicle - clear);
  }
  const ahead = cx.createLinearGradient(start, 0, end, 0);
  ahead.addColorStop(0, faded(ink, 0.48));
  ahead.addColorStop(1, faded(ink, 0.24));
  cx.strokeStyle = ahead;
  cx.setLineDash([stop, stop * 1.6]);
  leg(vehicle === undefined ? margin : vehicle + clear, 1 - margin);
  for (const [share, paint] of [[0, ink], [1, faded(ink, 0.36)]] as const) {
    cx.fillStyle = paint;
    cx.beginPath();
    cx.arc(at(share).x, at(share).y, stop, 0, Math.PI * 2);
    cx.fill();
  }
  if (vehicle === undefined) return;
  const here = at(vehicle);
  cx.fillStyle = live;
  cx.translate(here.x, here.y);
  cx.rotate(here.turn);
  if (icon === "plane") return cx.fill(new Path2D(PLANE));
  cx.beginPath();
  cx.arc(0, 0, stop * 2, 0, Math.PI * 2);
  cx.fill();
}

/** An airliner, 40 wide, to lead a `TakuPill` about a flight. */
export function TakuPlane(): JSX.Element {
  return <Image src={plane} fadeDuration={0} class="size-(--size-button-default) object-contain" />;
}

export interface TakuChangeSide {
  /** What it is: "Old gate", "新登机口". */
  label: string;
  /** Short, as it is set large: "C52". */
  value: string;
  detail?: string;
}

export interface TakuChangeProps {
  from: TakuChangeSide;
  to: TakuChangeSide;
  /** Above the arrow: "EK 801". */
  title?: string;
  /** Below the arrow: "9 min walk". */
  note?: string;
}

/** Something that is now something else: a gate, a price, a time. On a `TakuCard tone="accent"` when it cannot wait. */
export function TakuChange(props: TakuChangeProps): JSX.Element {
  const { quiet } = inks();
  const part = (change: TakuChangeSide, before?: string): Side => ({ above: change.label, value: wording(change.value), before, below: [change.detail] });
  const said = (change: TakuChangeSide) => [change.label, change.value, change.detail].filter(Boolean).join(" ");
  return (
    <View accessible accessibilityLabel={[`${said(props.from)} → ${said(props.to)}`, props.title, props.note].filter(Boolean).join(", ")}>
      <Sides from={part(props.from)} to={part(props.to, wording(props.from.value))}>
        <Text class={`truncate text-sm ${quiet()}`}>{props.title ?? ""}</Text>
        <TakuIcon name="arrow-right" />
        <Text class={`truncate text-xs tabular-nums ${quiet()}`}>{props.note ?? ""}</Text>
      </Sides>
    </View>
  );
}

const CELL_CHECKED = { brand: "checked:bg-accent", positive: "checked:bg-status-positive", primary: "checked:bg-primary" };
/** Before it is checked, the one that is now has only the edge of what it will be. */
const CELL_OPEN = { brand: "border-(length:--space-extra-tight) border-accent/60", positive: "", primary: "" };
const CELL_INK = { brand: "accent-foreground", positive: "labels-on-attention", primary: "primary-foreground" } as const;

export interface TakuMatrixCellProps {
  checked: boolean;
  /** Its row and its column: "周一 早起". The state is said for you. */
  accessibilityLabel: string;
  onPress?: () => void;
  /** One or two characters shown in place of the check: a day, a seat. */
  label?: string;
  /** `primary` is what is done; `brand` marks the one that is now: today, your seat. */
  tone?: "brand" | "positive" | "primary";
  disabled?: boolean;
}

/** What lands when something is checked: in a little, out a little further, and still. */
function createTick() {
  const impulse = createMotion();
  return {
    style: { transform: impulse.transform },
    play: () => void impulse.play({ keyframes: { scale: [1, 0.9, 1.1, 1] }, duration: 260, easing: [0.3, 0, 0.2, 1] }),
  };
}

/** One dot of a grid the user fills in: a habit's day, a seat, a slot. Put a row of them in `flex-row justify-between`. */
export function TakuMatrixCell(props: TakuMatrixCellProps): JSX.Element {
  const tone = () => props.tone ?? "primary";
  const tick = createTick();
  return (
    <View style={tick.style}>
      <Checkbox
      checked={props.checked}
      disabled={props.disabled}
      onChange={({ checked }) => {
        if (checked) tick.play();
        props.onPress?.();
      }}
      accessibilityLabel={props.accessibilityLabel}
      hitSlop={(token("size-button-comfortable") - token("size-button-default")) / 2}
      class={`group items-center justify-center rounded-full ${TRANSITION} ${FOCUS_RING}`}
      activeStyle={pressed("control")}
      disabledStyle={{ opacity: token("opacity-disabled") }}
      indicatorClass={`size-(--size-button-default) items-center justify-center rounded-full bg-secondary ${CELL_OPEN[tone()]} ${CELL_CHECKED[tone()]} ${TRANSITION}`}
      indicator={props.label !== undefined ? (
        <Text class="text-sm font-medium tabular-nums" style={{ color: token(props.checked ? CELL_INK[tone()] : tone() === "brand" ? "foreground" : "muted-foreground") }}>{props.label}</Text>
      ) : (
        <Canvas
          class={`size-(--space-standard) scale-50 opacity-0 group-checked:scale-100 group-checked:opacity-100 ${TRANSITION}`}
          draw={(cx, { width, height }) => {
            cx.strokeStyle = token(CELL_INK[tone()]);
            cx.lineWidth = token("space-extra-tight");
            cx.lineCap = "round";
            cx.lineJoin = "round";
            cx.beginPath();
            cx.moveTo(width * 0.16, height * 0.54);
            cx.lineTo(width * 0.4, height * 0.76);
            cx.lineTo(width * 0.84, height * 0.26);
            cx.stroke();
          }}
        />
      )}
    />
    </View>
  );
}

export interface TakuSegment {
  value: number;
  label?: string;
  /** The value as the legend shows it: "¥18,000". */
  detail?: string;
  tone?: TakuTone;
}

export interface TakuSegmentedBarProps {
  segments: TakuSegment[];
  /** What a full bar is; the rest of it is hatched. By default the segments fill it. */
  total?: number;
  /** `bar` is a tray of blocks, `ticks` a scale of fine strokes. */
  variant?: "bar" | "ticks";
  /** Names the segments below the bar. Leave it out where rows below already do. */
  legend?: boolean;
  /** By default 64; 48 in a tile. Below 24 the blocks lose their tray. */
  height?: number;
  accessibilityLabel?: string;
}

/** The brand color for the largest or the most urgent, then grays: color marks one part, not each. */
const SEGMENT_FILLS = ["accents-brand", "storage-backups", "storage-mail", "status-warning", "status-positive"] as const satisfies readonly (keyof Tokens)[];

/** How a whole divides: a budget, storage, a day. */
export function TakuSegmentedBar(props: TakuSegmentedBarProps): JSX.Element {
  const { soft, fill } = inks();
  const color = (index: number) => {
    const tone = props.segments[index]?.tone;
    return tone ? fill(tone) : token(SEGMENT_FILLS[index % SEGMENT_FILLS.length]!);
  };
  /** Where each segment ends, as a share of the bar. */
  const ends = () => {
    let sum = 0;
    const sums = props.segments.map((segment) => (sum += Math.max(0, segment.value)));
    const whole = Math.max(props.total ?? 0, sum) || 1;
    return sums.map((end) => end / whole);
  };
  return (
    <View class="gap-(--space-small)">
      <Canvas
        accessible
        role="image"
        accessibilityLabel={props.accessibilityLabel ?? props.segments.map((segment) => [segment.label, segment.detail ?? segment.value].filter((part) => part !== undefined).join(" ")).join(", ")}
        class="w-full"
        style={{ height: props.height ?? token(props.variant === "ticks" ? "space-section" : "space-screen") }}
        draw={(cx, { width, height }) => {
          if (props.variant === "ticks") drawTicks(cx, width, height, ends(), color, token("secondary"));
          else drawBlocks(cx, width, height, ends(), color);
        }}
      />
      <If when={props.legend}>
        <View class="flex-row flex-wrap gap-x-(--space-standard) gap-y-(--space-tight)">
          {props.segments.map((segment, index) => (
            <View class="flex-row items-center gap-(--space-tight)">
              <View class="size-(--space-small) rounded-full" style={{ backgroundColor: color(index) }} />
              <Text class={`text-sm font-medium tabular-nums ${soft()}`}>{[segment.label, segment.detail].filter(Boolean).join(" ")}</Text>
            </View>
          ))}
        </View>
      </If>
    </View>
  );
}

/** Blocks in a tray, and diagonal hatching for what is left. */
function drawBlocks(cx: CanvasRenderingContext2D, width: number, height: number, ends: number[], color: (index: number) => string) {
  const tray = height >= token("space-section") ? token("space-tight") : 0;
  const gap = tray || token("space-extra-tight");
  const corner = Math.min((height - tray * 2) / 2, token("radius-small-elements"));
  const [inner, top, high] = [width - tray * 2, tray, height - tray * 2];
  if (tray) {
    cx.fillStyle = token("secondary");
    cx.beginPath();
    cx.roundRect(0, 0, width, height, corner + tray);
    cx.fill();
  }
  const block = (from: number, to: number) => {
    const left = tray + from * inner + (from === 0 ? 0 : gap / 2);
    const right = tray + to * inner - (to === 1 ? 0 : gap / 2);
    if (right <= left) return undefined;
    cx.beginPath();
    cx.roundRect(left, top, right - left, high, Math.min(corner, (right - left) / 2));
    return { left, right };
  };
  ends.forEach((end, index) => {
    if (!block(ends[index - 1] ?? 0, end)) return;
    cx.fillStyle = color(index);
    cx.fill();
  });
  const last = ends[ends.length - 1] ?? 0;
  const vacant = last < 1 ? block(last, 1) : undefined;
  if (!vacant) return;
  if (!tray) {
    cx.fillStyle = token("secondary");
    return cx.fill();
  }
  cx.clip();
  cx.strokeStyle = token("storage-vacant");
  cx.lineWidth = 1.5;
  cx.beginPath();
  for (let x = vacant.left - high; x < vacant.right; x += 6) {
    cx.moveTo(x, top + high);
    cx.lineTo(x + high, top);
  }
  cx.stroke();
}

function drawTicks(cx: CanvasRenderingContext2D, width: number, height: number, ends: number[], color: (index: number) => string, empty: string) {
  const stroke = token("space-extra-tight");
  const count = Math.max(2, Math.floor((width + stroke) / (stroke * 3)));
  const step = (width - stroke) / (count - 1);
  for (let tick = 0; tick < count; tick++) {
    const index = ends.findIndex((end) => (tick + 0.5) / count <= end);
    // Every fifth is taller, so the eye can count.
    const tall = tick % 5 === 0 ? height : height * 0.7;
    cx.fillStyle = index < 0 ? empty : color(index);
    cx.beginPath();
    cx.roundRect(tick * step, (height - tall) / 2, stroke, tall, stroke / 2);
    cx.fill();
  }
}

export interface TakuRingGaugeProps {
  /** From 0 to 100. */
  value: number;
  /** `half` is an arch, for a tile that has a button below. */
  variant?: "full" | "half";
  /** Shown in place of the rounded value: "7.2". */
  display?: string;
  unit?: string;
  /** What it measures, under the number. */
  label?: string;
  size?: number;
  strokeWidth?: number;
  /** By default it says how much there is: orange up to 20, yellow up to 50, green above. */
  tone?: TakuTone;
}

const enough = (value: number): TakuTone => (value <= 20 ? "brand" : value <= 50 ? "warning" : "positive");

/** How far a ring has come. It starts at its value and sweeps only to a new one, in the [time] a number takes to count there. */
function createSweep(value: () => number) {
  let from = untracked(value);
  const swept = createAnimatedValue(from);
  const time = signal(countingTime(0));
  effect(() => {
    const to = value();
    if (to === from) return;
    time.set(countingTime(to - from));
    from = to;
    if (reduceMotion()) swept.set(to);
    else void swept.timing(to, { duration: untracked(time), easing: LAND });
  });
  return { swept, time };
}

/** One share of a whole as a ring, with its number inside: a day's goal, a battery. */
export function TakuRingGauge(props: TakuRingGaugeProps): JSX.Element {
  const { strong, soft, fill } = inks();
  const half = () => props.variant === "half";
  const size = () => sized(props.size, token("space-spacious") * 3);
  const roomy = () => size() >= token("space-screen") * 1.5;
  const shown = () => props.display ?? String(Math.round(percent(props.value)));
  const unit = () => props.unit ?? (props.display === undefined ? "%" : undefined);
  const { swept, time } = createSweep(() => percent(props.value));
  return (
    <View
      accessible
      role="progressbar"
      accessibilityLabel={[props.label, `${shown()}${unit() ? ` ${unit()}` : ""}`].filter(Boolean).join(", ")}
      class={`items-center ${half() ? "justify-end" : "justify-center"}`}
      style={{ width: size(), height: half() ? size() * 0.54 : size() }}
    >
      <Canvas
        class="absolute inset-(--space-none)"
        draw={(cx, { width }) => {
          const stroke = props.strokeWidth ?? Math.max(token("space-tight"), size() * 0.07);
          const [first, last] = half() ? [Math.PI, Math.PI * 2] : [-Math.PI / 2, Math.PI * 1.5];
          const ring = (to: Parameters<CanvasRenderingContext2D["arc"]>[4], paint: string) => {
            cx.strokeStyle = paint;
            cx.beginPath();
            cx.arc(width / 2, width / 2, (width - stroke) / 2, first, to);
            cx.stroke();
          };
          cx.lineWidth = stroke;
          cx.lineCap = "round";
          ring(last, token("secondary"));
          // A round cap would show an empty ring as a dot.
          if (percent(props.value) > 0) {
            ring(swept.interpolate({ inputRange: [0, 100], outputRange: [first, last] }), fill(props.tone ?? enough(percent(props.value))));
          }
        }}
      />
      <View class="flex-row">
        <Rolling text={shown()} mode="continuous" duration={time()} class={`text-center font-display tracking-tight ${roomy() ? "text-4xl" : "text-xl"} ${strong()}`}
          unit={unit()} unitClass={`ml-(--space-micro) ${roomy() ? "text-sm" : "text-xs"} ${soft()}`} />
      </View>
      <If when={props.label && roomy()}>
        <Text class={`text-sm ${soft()}`}>{props.label}</Text>
      </If>
    </View>
  );
}

export interface TakuDotGridProps {
  /** How many are done. The last of them is the one that is now, and takes the brand color. */
  value: number;
  total?: number;
  columns?: number;
  accessibilityLabel: string;
}

/** How wide a dot is, as a share of the way from one to the next. */
const DOT_SHARE = 0.44;
/** How far a dot swells on its way in. */
const DOT_SWELL = 1.3;
const DOT_FILL_MS = 180;
const DOT_STEP_MS = 34;
/** From the first dot of a change to the last. */
const DOT_SPREAD_MS = 420;

/**
 * What a drawing in dots shows now and what it showed before, with a clock in milliseconds that runs once from
 * one to the other: when a new card is seen, from [nothing], and at every later change of [value].
 */
function createChange<T>(value: () => T, nothing: T, duration: number): () => { from: T; to: T; clock: AnimatedValue } {
  const plays = isNew();
  const clock = createAnimatedValue(plays ? 0 : duration);
  const first = untracked(value);
  const change = signal({ from: plays ? nothing : first, to: first, clock });
  const run = (delay: number) => {
    clock.set(0);
    void clock.timing(duration, { duration, delay, easing: "linear" });
  };
  if (plays) whenSeen(() => run(UNVEILED_MS));
  effect(() => {
    const to = value();
    untracked(() => {
      if (to === change().to) return;
      const waits = plays && !onScreen();
      change.set({ from: reduceMotion() ? to : waits ? change().from : change().to, to, clock });
      if (!reduceMotion() && !waits) run(0);
    });
  });
  return change;
}

/** Each part of a whole as a dot: the days of a plan, the sessions of a course, 41 of 100. */
export function TakuDotGrid(props: TakuDotGridProps): JSX.Element {
  const { fill } = inks();
  const total = () => Math.max(1, Math.round(props.total ?? 100));
  const columns = () => Math.max(1, Math.round(props.columns ?? 20));
  const rows = () => Math.ceil(total() / columns());
  /** The length of a line of [count] dots from edge to edge, in steps from one dot to the next. The outer ones have room to swell. */
  const steps = (count: number) => count - 1 + DOT_SHARE * DOT_SWELL;
  const goal = () => Math.min(total(), Math.max(0, Math.round(props.value)));
  const change = createChange(goal, 0, DOT_FILL_MS + DOT_SPREAD_MS);
  return (
    <Canvas
      accessible
      role="image"
      accessibilityLabel={props.accessibilityLabel}
      class="w-full"
      style={{ aspectRatio: steps(columns()) / steps(rows()) }}
      draw={(cx, { width, height }) => {
        const dot = Math.min(width / steps(columns()), height / steps(rows())) * DOT_SHARE;
        const edge = (dot * DOT_SWELL) / 2;
        const across = (width - 2 * edge) / Math.max(1, columns() - 1);
        const down = (height - 2 * edge) / Math.max(1, rows() - 1);
        const { from, to, clock } = change();
        const place = (index: number, radius: number | AnimatedNode) => {
          cx.beginPath();
          cx.arc((index % columns()) * across + edge, Math.floor(index / columns()) * down + edge, radius, 0, Math.PI * 2);
          cx.fill();
        };
        // One dot after the other, closer together where there are many of them.
        const step = Math.min(DOT_STEP_MS, DOT_SPREAD_MS / Math.max(1, Math.abs(to - from)));
        for (let index = 0; index < total(); index++) {
          const turn = to > from ? index - from : from - 1 - index;
          const changes = turn >= 0 && turn < Math.abs(to - from);
          if (index >= to || changes) {
            cx.fillStyle = token("secondary");
            place(index, dot / 2);
          }
          if (index >= Math.max(from, to) || (index >= to && !changes)) continue;
          cx.fillStyle = fill(index === to - 1 ? "brand" : "primary");
          const start = turn * step;
          const inputRange = [start, start + DOT_FILL_MS * 0.6, start + DOT_FILL_MS];
          place(index, changes ? clock.interpolate({ inputRange, outputRange: to > from ? [0, edge, dot / 2] : [dot / 2, dot * 0.2, 0] }) : dot / 2);
        }
      }}
    />
  );
}

/** After `quote` come the three charges, then other names for signs before them. */
export type TakuDotGlyphName =
  | "sun" | "partly-cloudy" | "cloud" | "rain" | "snow" | "bolt" | "wind" | "fog" | "moon" | "sunrise"
  | "sunset" | "sleep" | "heart" | "focus" | "humidity" | "leaf" | "flame" | "energy" | "lamp" | "air-conditioner"
  | "ball" | "golf" | "hockey" | "racing" | "trophy" | "run" | "walk" | "plane" | "train" | "car"
  | "pin" | "file" | "lock" | "quote"
  | "power-low" | "power-medium" | "power-high"
  | "clear" | "cloudy" | "storm" | "clear-night" | "activity" | "air-quality" | "heating" | "ball-sport" | "motor-racing" | "flight"
  | "transit" | "place" | "receipt" | "summary";

const GLYPH_STEP_MS = 12;
/** The last dot sets off after the ones before it have left and is there 200 ms later. */
const GLYPH_ENTER_MS = 270;
/** How wide a dot of a glyph is, as a share of the way from one to the next: 3 of 4 at its size of 40. */
const GLYPH_DOT_SHARE = 0.75;

export interface TakuDotGlyphProps {
  /** One of the design's signs. */
  name?: TakuDotGlyphName;
  /**
   * A sign there is no name for, in place of `name`: nine rows of nine characters, for one with a dot or a stroke in
   * the middle, or ten of ten, for one with paired columns or a gap there; "#" is a dot and "." none. One plain
   * silhouette, as the named ones are; a chart is not a sign.
   */
  rows?: string[];
  /** By default 40, to lead a pill; 32 in a row of hours, 64 beside a large number. */
  size?: number;
  /** By default the ink, and a charge's own color. */
  tone?: TakuTone;
  /** From 0 to 100, for an exact charge on a `bolt`: the dots up to it from below are in [tone], the others in faint ink. */
  level?: number;
}

/** A sign made of dots: the weather, health, the home, sports, a trip, a charge. Say in words what it stands for. */
export function TakuDotGlyph(props: TakuDotGlyphProps): JSX.Element {
  const { fill } = inks();
  const size = () => sized(props.size, token("size-button-default"));
  const change = createChange<string | undefined>(() => dotKey(props.name, props.rows), undefined, GLYPH_ENTER_MS + GLYPH_STEP_MS * 18);
  return (
    <Canvas
      // In a line of text it stands in the middle of it.
      style={{ width: size(), height: size(), verticalAlign: "middle" }}
      draw={(cx, { width }) => {
        const { from, to, clock } = change();
        const [before, after] = [dotKeySign(from), dotKeySign(to)];
        const pitch = width / 10;
        const full = (pitch * GLYPH_DOT_SHARE) / 2;
        const place = (sign: DotSign, { x, y, height }: Dot, radius: number | AnimatedNode) => {
          const lit = height <= percent(props.level ?? sign.level);
          cx.fillStyle = fill(lit ? (props.tone ?? sign.tone) : "primary");
          cx.globalAlpha = lit ? 1 : 0.24;
          cx.beginPath();
          cx.arc(x * pitch, y * pitch, radius, 0, Math.PI * 2);
          cx.fill();
        };
        // A dot both signs have stays; the others leave, and new ones follow from the top left.
        before.dots.forEach((dot, key) => {
          if (!after.dots.has(key)) place(before, dot, clock.interpolate({ inputRange: [0, 130], outputRange: [full, 0] }));
        });
        after.dots.forEach((dot, key) => {
          const start = (from === undefined ? 0 : 70) + (dot.x + dot.y) * GLYPH_STEP_MS;
          place(after, dot, before.dots.has(key) ? full : clock.interpolate({ inputRange: [start, start + 140, start + 200], outputRange: [0, full * 1.15, full] }));
        });
      }}
    />
  );
}

export interface TakuPillProps {
  title: string;
  subtitle?: string;
  /** Up to 40 high: a `TakuDotGlyph`, a `TakuPlane`, a ring, an image, a dot. */
  leading?: JSX.Element;
  /** The value, which is set large ("23°", "80%"), or one compact control. */
  trailing?: JSX.Element;
  tone?: "default" | "brand";
  onPress?: () => void;
}

/** One line of state, as wide as what it says: a Feed card published with `layout.surface: "control"`, 64 high; elsewhere a capsule. */
export function TakuPill(props: TakuPillProps): JSX.Element {
  const inside = InsideCard();
  const groundOnAccent = OnAccent();
  const brand = () => props.tone === "brand";
  // The Feed's own control has 4 around it.
  const height = shownIn("feed") ? "min-h-(--size-list-row-min-height)" : "min-h-(--space-screen)";
  const edged = () => !brand() && !inside && !shownIn("feed");
  const ground = () => (brand() ? "bg-accent" : inside ? "bg-secondary" : edged() ? "bg-card" : "");
  const width = shownIn("feed") && !inside ? "max-w-full self-start" : "";
  const look = () => `${height} ${width} flex-row items-center gap-(--space-small) rounded-full ${ground()}`;
  const near = shownIn("feed") ? "space-small" : "space-regular";
  const inset = () => ({
    paddingLeft: token(props.leading ? near : "space-standard"),
    paddingRight: token(props.trailing && typeof props.trailing !== "string" ? near : "space-standard"),
    ...(edged() ? cardEdge() : {}),
  });
  return (
    <OnAccent.Provider value={() => brand() || groundOnAccent()}>
      {props.onPress ? (
        <Button
          onPress={() => props.onPress?.()}
          accessibilityLabel={[props.title, props.subtitle].filter(Boolean).join(", ")}
          class={`${look()} ${TRANSITION} ${FOCUS_RING}`}
          style={inset()}
          activeStyle={pressed("tile")}
        >
          <PillContent title={props.title} subtitle={props.subtitle} leading={props.leading} trailing={props.trailing} />
        </Button>
      ) : (
        <View class={look()} style={inset()}>
          <PillContent title={props.title} subtitle={props.subtitle} leading={props.leading} trailing={props.trailing} />
        </View>
      )}
    </OnAccent.Provider>
  );
}

function PillContent(props: Pick<TakuPillProps, "title" | "subtitle" | "leading" | "trailing">): JSX.Element {
  const { strong, soft, quiet } = inks();
  // A name beside its value is quiet; one with a line below leads.
  const name = () => (typeof props.trailing === "string" && !props.subtitle ? `text-sm ${soft()}` : `text-base font-medium ${strong()}`);
  return (
    <>
      {props.leading}
      <View class="shrink grow">
        <Text class={`truncate tabular-nums ${name()}`}>{props.title}</Text>
        <If when={props.subtitle}>
          <Text class={`truncate text-sm tabular-nums ${quiet()}`}>{props.subtitle}</Text>
        </If>
      </View>
      <If when={typeof props.trailing === "string" ? props.trailing : undefined} else={props.trailing || null}>
        {(value) => <TakuRollingNumber value={value()} class={`text-right font-display text-2xl tracking-tight ${strong()}`} />}
      </If>
    </>
  );
}

export interface TakuStatRowProps {
  label: string;
  value: string | number;
  /** Beside the value, quieter: "36%", "上周 5.2". */
  detail?: string;
  /** From 0 to 100, as a thin line below. */
  progress?: number;
  tone?: TakuTone;
}

/** One line of a list of amounts: names share a left edge and values a right one. */
export function TakuStatRow(props: TakuStatRowProps): JSX.Element {
  const { strong, quiet } = inks();
  return (
    <View class="gap-(--space-compact)">
      <View class="flex-row items-baseline justify-between gap-(--space-standard)">
        <Text class={`shrink text-sm ${strong()}`}>{props.label}</Text>
        <View class="flex-row items-baseline gap-(--space-small)">
          <If when={props.detail}>
            <Text class={`text-xs tabular-nums ${quiet()}`}>{props.detail}</Text>
          </If>
          <TakuRollingNumber value={props.value} class={`text-right text-base font-medium tabular-nums ${strong()}`} />
        </View>
      </View>
      <If when={props.progress !== undefined}>
        <TakuProgress value={props.progress} tone={props.tone} accessibilityLabel={props.label} />
      </If>
    </View>
  );
}

/** What a list of a card's own holds, where it is one. */
const listed = <T extends object>(items: T[] | undefined): T[] => (Array.isArray(items) ? items.filter((item) => typeof item === "object" && item !== null) : []);

/** Between two steps of the space scale: 18, the glyph of a step, the check of a row, the number of a stop. */
const smallMark = () => token("space-standard") + token("space-extra-tight");

export interface TakuAvatar {
  name: string;
  image?: ImageAsset;
}

export interface TakuAvatarsProps {
  /** People, or the services something is from. Without a picture, a known service has its mark and any other name its first letters. */
  items: TakuAvatar[];
  /** By default 40, for people, of whom the last is in front; 16 for the marks of sources, where the first is. */
  size?: number;
  /** `square` is one sender's picture in a message. */
  shape?: "round" | "square";
}

const MOST_AVATARS = 4;

/** Who is in it, or where it is from: one, or up to four that overlap. */
export function TakuAvatars(props: TakuAvatarsProps): JSX.Element {
  const all = () => listed(props.items).filter((one) => one.image || given(one.name));
  const shown = () => (all().length > MOST_AVATARS ? all().slice(0, MOST_AVATARS - 1) : all());
  const size = () => sized(props.size, token("size-button-default"));
  const large = () => size() >= token("space-large");
  const corner = () => (props.shape === "square" ? "rounded-(--radius-small)" : "rounded-full");
  // The edge that tells one from the next, in the color of the page.
  const ring = () => (all().length > 1 ? token(large() ? "space-extra-tight" : "space-micro") : token("space-none"));
  const inner = () => Math.max(1, size() - 2 * ring());
  const cell = (index: number) => ({
    width: size(),
    height: size(),
    marginLeft: index > 0 ? -size() * (large() ? 0.4 : 0.5) : token("space-none"),
    borderWidth: ring(),
    borderColor: token("background"),
    // Half of a small mark is no mark: the first source, which counts most, is whole.
    zIndex: large() ? index : -index,
  });
  return (
    <View class="flex-row" accessible role="image" accessibilityLabel={all().map((one) => given(one.name)).filter(Boolean).join(", ")}>
      <Each of={shown()}>
        {(one, index) => (
          <View class={`items-center justify-center overflow-hidden bg-card ${corner()}`} style={cell(index())}>
            <If when={one().image} else={<Mark name={one().name} size={inner() * (standsFree(one().name) ? 0.75 : 1)} corner={corner()} />}>
              {(image) => <Image src={image()} fadeDuration={0} class="size-full object-cover" />}
            </If>
          </View>
        )}
      </Each>
      <If when={all().length > shown().length}>
        <View class={`items-center justify-center bg-backgrounds-secondary ${corner()}`} style={cell(shown().length)}>
          <Text class="font-medium text-muted-foreground" style={{ fontSize: inner() * 0.36, lineHeight: inner() }}>{`+${all().length - shown().length}`}</Text>
        </View>
      </If>
    </View>
  );
}

export interface TakuListRowProps {
  title: string;
  /** Beside the title, quieter: "10:42". */
  meta?: string;
  /** One line below the title. */
  detail?: string;
  /** Several lines below the title: what a message says. */
  body?: string;
  /** An imported photograph, which makes it a row with a large picture, or a `TakuAvatars`, a `TakuIcon`. */
  leading?: TakuLogo;
  /** A small label above the title: "Day 1". */
  tag?: string;
  /** Why it is shown, on the row's corner with a spark: "Relevant". */
  flag?: string;
  /** On the right edge: a word, or a `TakuAvatars`. */
  trailing?: JSX.Element;
  /** Its place in an order of [steps]: a rail with its number runs before it. */
  step?: number;
  steps?: number;
  onPress?: () => void;
}

/** One of a list that is more than an amount: a message, a meeting, a stop of a trip. What it is given decides its form. */
export function TakuListRow(props: TakuListRowProps): JSX.Element {
  const photo = () => (!given(props.body) && props.leading && isPicture(props.leading) ? props.leading : undefined);
  const look = () => `overflow-hidden bg-muted ${photo() ? "rounded-(--radius-small-elements)" : "rounded-(--radius-medium-elements)"}`;
  const said = () => [props.flag, props.tag, props.title, props.meta, given(props.body) ?? props.detail, props.trailing].map(given).filter(Boolean).join(", ");
  const content = () => (
    <>
      <If when={given(props.flag)}>{(flag) => <Flag label={flag()} />}</If>
      {given(props.body) ? (
        <MessageLines title={props.title} meta={props.meta} body={props.body} leading={props.leading} trailing={props.trailing} />
      ) : photo() ? (
        <PhotoLines photo={photo()!} title={props.title} meta={props.meta} detail={props.detail} tag={props.tag} trailing={props.trailing} />
      ) : (
        <PlainLines title={props.title} meta={props.meta} detail={props.detail} tag={props.tag} leading={props.leading} trailing={props.trailing ?? (handler(props.onPress) ? <OpenSign /> : undefined)} />
      )}
    </>
  );
  const row = () => (handler(props.onPress) ? (
    <TakuPressable size="tile" accessibilityLabel={said()} onPress={() => handler(props.onPress)?.()} class={look()}>{content()}</TakuPressable>
  ) : (
    <View class={look()}>{content()}</View>
  ));
  // One that is not told how many there are is followed by another.
  const last = () => Number(props.step) >= Number(props.steps);
  return (
    <If when={Number(props.step) >= 1} else={row()}>
      <View class="flex-row gap-(--space-small)">
        <StopRail step={Math.round(Number(props.step))} last={last()} />
        <View class={`flex-1 ${last() ? "" : "pb-(--space-small)"}`}>{row()}</View>
      </View>
    </If>
  );
}

/** The number of a stop, level with the middle of its row, on a line from the one before to the next. */
function StopRail(props: { step: number; last: boolean }): JSX.Element {
  const line = (shown: boolean) => `w-(--space-micro) ${shown ? "bg-secondary" : ""}`;
  return (
    <View class="items-center" style={{ width: smallMark() }}>
      <View class={`flex-1 ${line(props.step > 1)}`} />
      <View class="items-center justify-center rounded-full bg-secondary" style={{ width: smallMark(), height: smallMark() }}>
        <Text class="text-xs font-medium text-labels-quaternary">{String(props.step)}</Text>
      </View>
      <View class={`flex-1 ${line(!props.last)}`} />
      <If when={!props.last}><View class={`h-(--space-small) ${line(true)}`} /></If>
    </View>
  );
}

function Flag(props: { label: string }): JSX.Element {
  return (
    <View class="h-(--space-relaxed) max-w-full flex-row items-center gap-(--space-tight) self-start overflow-hidden rounded-br-(--radius-small-elements) px-(--space-compact)">
      <Canvas
        class="absolute inset-(--space-none)"
        draw={(cx, { width, height }) => {
          const glow = cx.createLinearGradient(0, 0, width, 0);
          [token("glow-1"), token("glow-2"), token("glow-3"), token("glow-4")].forEach((color, index) => glow.addColorStop(index / 3, color));
          cx.fillStyle = glow;
          cx.fillRect(0, 0, width, height);
        }}
      />
      <Glyph name="sparkles" size={token("space-small")} ink={token("labels-on-attention")} />
      <Text class="shrink truncate text-xs text-labels-on-attention">{props.label}</Text>
    </View>
  );
}

/** Where a row leads, for one that says nothing else on its right edge. */
function OpenSign(): JSX.Element {
  const size = () => token("space-section") + token("space-tight");
  return (
    <View class="items-center justify-center rounded-full bg-backgrounds-primary" style={{ width: size(), height: size() }}>
      <Glyph name="arrow-up-right" size={token("space-standard")} ink={token("labels-solid")} />
    </View>
  );
}

type RowParts = Pick<TakuListRowProps, "title" | "meta" | "detail" | "body" | "leading" | "tag" | "trailing">;

function RowEnd(props: Pick<TakuListRowProps, "trailing">): JSX.Element {
  const { quiet } = inks();
  return <>{typeof props.trailing === "string" || typeof props.trailing === "number" ? <Text class={`shrink truncate text-sm tabular-nums ${quiet()}`} style={{ maxWidth: "50%" }}>{wording(props.trailing)}</Text> : props.trailing}</>;
}

function RowTag(props: { label: string }): JSX.Element {
  const { quiet } = inks();
  return (
    <View class="shrink self-start rounded-(--radius-minimal) bg-fills-tag-background px-(--space-tight) py-(--space-extra-tight)">
      <Text class={`truncate text-xs ${quiet()}`}>{props.label}</Text>
    </View>
  );
}

/** The title, with [meta] on its baseline. */
function RowTitle(props: Pick<TakuListRowProps, "title" | "meta"> & { class: string }): JSX.Element {
  const { quiet } = inks();
  return (
    <View class="flex-row items-baseline gap-(--space-small)">
      <Text class={`shrink font-medium ${props.class}`}>{wording(props.title)}</Text>
      <If when={given(props.meta)}>{(meta) => <Text class={`truncate text-sm tabular-nums ${quiet()}`} style={{ maxWidth: "60%" }}>{meta()}</Text>}</If>
    </View>
  );
}

function PlainLines(props: RowParts): JSX.Element {
  const { strong, quiet } = inks();
  return (
    <View class="min-h-(--space-screen) flex-row items-center gap-(--space-regular) p-(--space-regular)">
      {props.leading && !isPicture(props.leading) ? props.leading : undefined}
      {/* However long the end of the line is, some of the title is read. */}
      <View class="min-w-(--space-extra-large) flex-1">
        <If when={given(props.tag)}>{(tag) => <View class="pb-(--space-tight)"><RowTag label={tag()} /></View>}</If>
        <RowTitle title={props.title} meta={props.meta} class={`line-clamp-2 text-sm ${strong()}`} />
        <If when={given(props.detail)}>{(detail) => <Text class={`truncate text-sm tabular-nums ${quiet()}`}>{detail()}</Text>}</If>
      </View>
      <RowEnd trailing={props.trailing} />
    </View>
  );
}

function PhotoLines(props: Omit<RowParts, "leading" | "body"> & { photo: ImageAsset }): JSX.Element {
  const { soft, quiet } = inks();
  // As high as the three lines beside it.
  const side = () => token("space-screen") + smallMark();
  return (
    <View class="flex-row gap-(--space-tight) p-(--space-tight)">
      <Image src={props.photo} fadeDuration={0} class="rounded-(--radius-minimal) object-cover" style={{ width: side(), height: side() }} />
      <View class="flex-1 justify-center gap-(--space-small) p-(--space-tight)">
        <If when={given(props.tag) || props.trailing}>
          <View class="flex-row items-center justify-between gap-(--space-small)">
            <If when={given(props.tag)} else={<View />}>{(tag) => <RowTag label={tag()} />}</If>
            <RowEnd trailing={props.trailing} />
          </View>
        </If>
        <View class="gap-(--space-extra-tight)">
          <RowTitle title={props.title} meta={props.meta} class={`truncate text-base ${soft()}`} />
          <If when={given(props.detail)}>{(detail) => <Text class={`truncate text-sm tabular-nums ${quiet()}`}>{detail()}</Text>}</If>
        </View>
      </View>
    </View>
  );
}

function MessageLines(props: Omit<RowParts, "tag" | "detail">): JSX.Element {
  const { strong, soft } = inks();
  return (
    <View class="flex-row gap-(--space-regular) px-(--space-small) py-(--space-regular)">
      {props.leading && isPicture(props.leading) ? <TakuAvatars items={[{ name: props.title, image: props.leading }]} size={token("space-large")} shape="square" /> : props.leading}
      {/* The name's capitals, not its line, are level with the top of the picture. */}
      <View class="flex-1 gap-(--space-extra-tight)" style={{ marginTop: -token("space-tight") }}>
        <View class="flex-row items-baseline gap-(--space-small)">
          <View class="flex-1"><RowTitle title={props.title} meta={props.meta} class={`truncate text-base ${strong()}`} /></View>
          <RowEnd trailing={props.trailing} />
        </View>
        <Text class={`text-sm ${soft()}`}>{wording(props.body)}</Text>
      </View>
    </View>
  );
}

export interface TakuStep {
  label: string;
  icon?: TakuIconName;
}

export interface TakuStepsProps {
  /** Two to five, in order. */
  items: TakuStep[];
  /** Which one is now, counted from 0; `items.length` when all are done. */
  current: number;
}

const STEP_FILL_MS = 280;

/** Where something is on its way through a few stages: an order, an application, a repair. */
export function TakuSteps(props: TakuStepsProps): JSX.Element {
  const { onAccent, strong, quiet } = inks();
  const items = () => listed(props.items);
  const current = () => Math.min(items().length, Math.max(0, Math.round(Number(props.current) || 0)));
  const ground = (index: number) => (index > current() ? "bg-secondary" : onAccent() ? "bg-accent-foreground" : index === current() ? "bg-accent" : "bg-primary");
  const ink = (index: number): string => {
    if (onAccent()) return token(index > current() ? "accent-foreground" : "labels-on-ink");
    return token(index > current() ? "labels-placeholder" : index === current() ? "accent-foreground" : "primary-foreground");
  };
  const said = (index: number) => (index > current() ? quiet() : index === current() && !onAccent() ? "text-accents-brand" : strong());
  const summary = () => {
    const [all, now] = [items().length, current()];
    if (now === all) return inChinese() ? `共 ${all} 步，全部完成` : `All ${all} steps done`;
    const label = wording(items()[now]!.label);
    return inChinese() ? `第 ${now + 1} 步，共 ${all} 步，${label}` : `Step ${now + 1} of ${all}, ${label}`;
  };
  return (
    <If when={items().length > 0}>
      <View accessible role="progressbar" accessibilityLabel={summary()}>
        {/* From the middle of the first to the middle of the last, each piece from the edge of one circle to the next. */}
        <View class="absolute left-(--space-large) right-(--space-large) top-(--space-standard) flex-row">
          <Each of={items().slice(1)}>
            {(_, index) => (
              <View class="flex-1 px-(--space-standard)">
                <View class="h-(--space-micro) bg-secondary">
                  <View
                    testID={`step-line-${index()}`}
                    class={`h-full ${onAccent() ? "bg-accent-foreground" : "bg-labels-solid"}`}
                    style={{
                      clipPath: `inset(0% ${index() < current() ? 0 : 100}% 0% 0%)`,
                      transitionProperty: "clip-path",
                      transitionDuration: reduceMotion() ? 0 : STEP_FILL_MS,
                      transitionTimingFunction: "ease-out",
                    }}
                  />
                </View>
              </View>
            )}
          </Each>
        </View>
        <View class="flex-row justify-between">
          <Each of={items()}>
            {(item, index) => (
              <View class="w-(--space-screen) shrink items-center gap-(--space-tight)">
                <View testID={`step-${index()}`} class={`size-(--space-large) items-center justify-center rounded-full ${ground(index())} ${TRANSITION}`}>
                  <If when={isIcon(item().icon) ? item().icon : index() < current() ? "check" as const : undefined}
                    else={<Text class="text-sm font-medium" style={{ color: ink(index()) }}>{String(index() + 1)}</Text>}>
                    {(name) => <Glyph name={name()} size={smallMark()} ink={ink(index())} />}
                  </If>
                </View>
                <Text class={`line-clamp-2 text-center text-xs ${said(index())}`}>{wording(item().label)}</Text>
              </View>
            )}
          </Each>
        </View>
      </View>
    </If>
  );
}

export interface TakuCheckRowProps {
  label: string;
  checked: boolean;
  onChange?: (event: { checked: boolean }) => void;
  disabled?: boolean;
}

/** One line of a list to tick: what is to do on the left, its box on the right. */
export function TakuCheckRow(props: TakuCheckRowProps): JSX.Element {
  const { onAccent, strong, quiet } = inks();
  const tick = createTick();
  // As far as the next row's: they are 12 apart.
  const reach = () => ({ top: token("space-compact"), bottom: token("space-compact") });
  return (
    <Checkbox
      checked={Boolean(props.checked)}
      disabled={props.disabled}
      onChange={({ checked }) => {
        if (checked) tick.play();
        handler(props.onChange)?.({ checked });
      }}
      accessibilityLabel={wording(props.label)}
      hitSlop={reach()}
      class={`group min-h-(--space-section) flex-row-reverse items-center justify-between gap-(--space-regular) rounded-(--radius-small) ${TRANSITION} ${FOCUS_RING}`}
      activeStyle={pressed("tile")}
      disabledStyle={{ opacity: token("opacity-disabled") }}
      indicatorClass={`size-(--space-section) items-center justify-center rounded-(--radius-small) border-(length:--space-extra-tight) border-labels-quaternary ${onAccent() ? "checked:border-accent-foreground checked:bg-accent-foreground" : "checked:border-primary checked:bg-primary"} ${TRANSITION}`}
      indicatorStyle={tick.style}
      indicator={
        <View class={`scale-50 opacity-0 group-checked:scale-100 group-checked:opacity-100 ${TRANSITION}`}>
          <Glyph name="check" size={smallMark()} ink={token(onAccent() ? "labels-on-ink" : "primary-foreground")} />
        </View>
      }
    >
      <Text class={`shrink text-base ${props.checked ? `line-through ${quiet()}` : strong()}`}>{wording(props.label)}</Text>
    </Checkbox>
  );
}

export interface TakuWeekDay {
  /** "M", "一". */
  label: string;
  date: string | number;
  /** Something is on that day. */
  marked?: boolean;
}

export interface TakuWeekStripProps {
  /** "Nov 2026". */
  title?: string;
  /** Seven, in the order of the user's week. */
  days: TakuWeekDay[];
  /** Which of them is filled, counted from 0: today, or the day the user chose. */
  selected?: number;
  /** Without it the days are not pressable. */
  onChange?: (event: { index: number }) => void;
}

/** One week of a calendar, with what is on in it as dots. */
export function TakuWeekStrip(props: TakuWeekStripProps): JSX.Element {
  const { strong, quiet } = inks();
  const said = (day: TakuWeekDay) => [wording(day.label), wording(day.date), day.marked ? (inChinese() ? "有安排" : "has events") : ""].filter(Boolean).join(" ");
  const column = "flex-1 items-center gap-(--space-tight) rounded-(--radius-small)";
  const lines = (day: () => TakuWeekDay, chosen: () => boolean) => (
    <>
      <Text class={`text-sm ${quiet()}`}>{wording(day().label)}</Text>
      <View class={`size-(--space-section) items-center justify-center rounded-full ${chosen() ? "bg-accent" : ""} ${TRANSITION}`}>
        <Text class={`text-sm font-medium ${chosen() ? "text-accent-foreground" : strong()}`}>{wording(day().date)}</Text>
      </View>
      <View class={`size-(--space-tight) rounded-full ${day().marked ? "bg-accents-brand" : ""}`} />
    </>
  );
  return (
    <View class="gap-(--space-small) rounded-(--radius-medium-elements) bg-muted p-(--space-regular)">
      <If when={given(props.title)}>{(title) => <Text class={`text-center text-base font-medium ${strong()}`}>{title()}</Text>}</If>
      <View class="flex-row gap-(--space-small)">
        <Each of={listed(props.days)}>
          {(day, index) => {
            const chosen = () => index() === props.selected;
            return handler(props.onChange) ? (
              <Button selected={chosen()} accessibilityLabel={said(day())} onPress={() => handler(props.onChange)?.({ index: index() })}
                hitSlop={{ left: token("space-tight"), right: token("space-tight"), top: token("space-tight"), bottom: token("space-tight") }}
                class={`${column} ${TRANSITION} ${FOCUS_RING}`} activeStyle={pressed("control")}>
                {lines(day, chosen)}
              </Button>
            ) : (
              <View class={column} accessible accessibilityLabel={said(day())} accessibilityState={{ selected: chosen() }}>{lines(day, chosen)}</View>
            );
          }}
        </Each>
      </View>
    </View>
  );
}

export interface TakuDotTrendProps {
  /** In order; the last is now, and takes the brand color. The newest are shown: 20 in a half-width card, 45 in a full one. */
  values: number[];
  /** What the bottom and the top row stand for. By default the values' own range with a tenth of it around. */
  min?: number;
  max?: number;
  accessibilityLabel: string;
}

const TREND_ROWS = 11;
/** A value between two rows is shared by the dots of both, but for a dot that has less of it than this. */
const TREND_FAINTEST = 0.3;

interface TrendDot {
  column: number;
  row: number;
  share: number;
  now: boolean;
}

/** The dots of the newest of [places] that fit in [columns], the last of them in the last column. */
function trendDots(places: string, columns: number): Map<string, TrendDot> {
  const newest = places.split(" ").filter(Boolean).map(Number).slice(-columns);
  const dots = newest.flatMap((place, index): TrendDot[] => {
    const column = columns - newest.length + index;
    // What is now is one whole dot.
    if (index === newest.length - 1) return [{ column, row: Math.round(place), share: 1, now: true }];
    const below = Math.floor(place);
    return [{ column, row: below, share: 1 - (place - below), now: false }, { column, row: below + 1, share: place - below, now: false }];
  });
  return new Map(dots.filter(({ share }) => share >= TREND_FAINTEST).map((dot) => [Object.values(dot).join(" "), dot]));
}

/** How one measure went, as a line of dots on a field of faint ones: a heart rate, a price, a temperature. */
export function TakuDotTrend(props: TakuDotTrendProps): JSX.Element {
  const { fill } = inks();
  /** Where each value stands, from 0 in the bottom row up. One text, so that a list with the same values is no change. */
  const places = () => {
    const values = (Array.isArray(props.values) ? props.values : []).map(amount).filter((value) => value !== undefined);
    const [low, high] = [Math.min(...values), Math.max(...values)];
    const [bottom, top] = [amount(props.min) ?? low - (high - low) / 10, amount(props.max) ?? high + (high - low) / 10];
    const share = (value: number) => (top > bottom ? Math.min(1, Math.max(0, (value - bottom) / (top - bottom))) : 0.5);
    return values.map((value) => (share(value) * (TREND_ROWS - 1)).toFixed(2)).join(" ");
  };
  const change = createChange(places, "", DOT_SPREAD_MS);
  return (
    <Canvas
      accessible
      role="image"
      accessibilityLabel={props.accessibilityLabel}
      class="w-full"
      style={{ height: token("space-tight") * (2 * TREND_ROWS - 1) }}
      draw={(cx, { width, height }) => {
        const dot = token("space-tight");
        const columns = Math.max(2, Math.floor((width - dot) / (2 * dot)) + 1);
        const [across, down] = [(width - dot) / (columns - 1), (height - dot) / (TREND_ROWS - 1)];
        const [x, y] = [(column: number) => dot / 2 + column * across, (row: number) => height - dot / 2 - row * down];
        cx.fillStyle = token("secondary");
        cx.beginPath();
        for (let column = 0; column < columns; column++) {
          for (let row = 0; row < TREND_ROWS; row++) {
            cx.moveTo(x(column) + dot / 2, y(row));
            cx.arc(x(column), y(row), dot / 2, 0, Math.PI * 2);
          }
        }
        cx.fill();
        const { from, to, clock } = change();
        const [before, after] = [trendDots(from, columns), trendDots(to, columns)];
        const place = ({ column, row, share, now }: TrendDot, radius: number | AnimatedNode) => {
          cx.fillStyle = fill(now ? "brand" : "primary");
          cx.globalAlpha = share;
          cx.beginPath();
          cx.arc(x(column), y(row), radius, 0, Math.PI * 2);
          cx.fill();
        };
        // From the oldest to now, all of it within the time of one change.
        const turns = ({ column }: TrendDot, outputRange: number[]) => {
          const start = (column / columns) * (DOT_SPREAD_MS - DOT_FILL_MS);
          return clock.interpolate({ inputRange: [start, start + DOT_FILL_MS], outputRange });
        };
        before.forEach((each, key) => {
          if (!after.has(key)) place(each, turns(each, [dot / 2, 0]));
        });
        after.forEach((each, key) => place(each, before.has(key) ? dot / 2 : turns(each, [0, dot / 2])));
      }}
    />
  );
}

export interface TakuRing {
  /** From 0 to 100: how much of its goal. */
  value: number;
  /** What it is a share of, for a screen reader. */
  label: string;
  /** At its start: `flame`, `run`, `stand`. */
  icon?: TakuIconName;
}

export interface TakuRingsProps {
  /** One to three, the most important first: it is the outer one, in the brand color. */
  rings: TakuRing[];
  /** By default 120. */
  size?: number;
}

const MOST_RINGS = 3;
/** The drawing is 120 wide: rings 12 wide, each 15 inside the one before, with a sign of 8 at the start. */
const [RINGS_GRID, RING_STROKE, RING_STEP, RING_SIGN] = [120, 12, 15, 8];
/** Three quarters of a turn is all of a goal. */
const [RING_START, RING_END] = [-Math.PI / 2, Math.PI];

/** Up to three goals of one day, each a ring in the next. Their numbers stand beside them. */
export function TakuRings(props: TakuRingsProps): JSX.Element {
  const { onAccent, fill } = inks();
  const rings = () => listed(props.rings).slice(0, MOST_RINGS);
  const share = (index: number) => percent(rings()[index]?.value);
  const sweeps = Array.from({ length: MOST_RINGS }, (_, index) => createSweep(() => share(index)).swept);
  const size = () => sized(props.size, token("space-extra-large") * 3);
  const paint = (index: number) => (index === 0 ? fill("brand") : index === 1 ? fill("primary") : onAccent() ? faded(fill("primary"), 0.64) : token("muted-foreground"));
  const ink = (index: number): string => token(onAccent() ? "labels-on-ink" : index === 0 ? "accent-foreground" : "primary-foreground");
  return (
    <Canvas
      accessible
      role="image"
      accessibilityLabel={rings().map((ring, index) => `${wording(ring.label)} ${Math.round(share(index))}%`.trim()).join(", ")}
      style={{ width: size(), height: size() }}
      draw={(cx, { width }) => {
        cx.scale(width / RINGS_GRID, width / RINGS_GRID);
        cx.lineWidth = RING_STROKE;
        cx.lineCap = "round";
        const middle = RINGS_GRID / 2;
        rings().forEach((ring, index) => {
          const away = middle - RING_STROKE / 2 - 1 - index * RING_STEP;
          const arc = (to: number | AnimatedNode, color: string) => {
            cx.strokeStyle = color;
            cx.beginPath();
            cx.arc(middle, middle, away, RING_START, to);
            cx.stroke();
          };
          arc(RING_END, token("secondary"));
          // A round cap would show an empty ring as a dot.
          const begun = share(index) > 0;
          if (begun) arc(sweeps[index]!.interpolate({ inputRange: [0, 100], outputRange: [RING_START, RING_END] }), paint(index));
          if (!isIcon(ring.icon)) return;
          cx.save();
          cx.translate(middle - RING_SIGN / 2, middle - away - RING_SIGN / 2);
          drawGlyph(cx, ring.icon, RING_SIGN, begun ? ink(index) : token("muted-foreground"), true);
          cx.restore();
        });
      }}
    />
  );
}

export interface TakuRangeScaleProps {
  value: number;
  /** By default 0 and 100, shown below the ends. */
  min?: number;
  max?: number;
  /** Which end is good. By default `high`; `low` for a noise or a risk; `none` has no colors. */
  good?: "high" | "low" | "none";
  /** In place of the numbers below the ends. */
  labels?: [string, string];
  accessibilityLabel?: string;
}

/** From bad to good, and where on the way each color stands. */
const RANGE = [[0, "range-1"], [0.29, "range-2"], [0.57, "range-3"], [0.77, "range-4"], [1, "range-5"]] as const satisfies readonly (readonly [number, keyof Tokens])[];
/** From one stroke to the next, in widths of a stroke. */
const RANGE_STEP = 2.725;

/** Where a score stands between bad and good: the air, a sleep, a risk. The number itself stands above it. */
export function TakuRangeScale(props: TakuRangeScaleProps): JSX.Element {
  const { onAccent, quiet, fill } = inks();
  const [min, max] = [() => amount(props.min) ?? 0, () => amount(props.max) ?? 100];
  const share = () => {
    const value = amount(props.value);
    return value === undefined || max() <= min() ? undefined : Math.min(1, Math.max(0, (value - min()) / (max() - min())));
  };
  const plain = () => props.good === "none" || onAccent();
  const goodness = (at: number) => (props.good === "low" ? 1 - at : at);
  /** The mark says it in one color, so a bad score has no green one. */
  const mark = (at: number): string => (plain() ? fill("primary") : token(goodness(at) < 0.2 ? "range-1" : goodness(at) < 0.6 ? "range-2" : "range-marker"));
  const ends = () => (Array.isArray(props.labels) ? props.labels : [min(), max()]).map(wording);
  return (
    <View class="gap-(--space-tight)" accessible role="image" accessibilityLabel={props.accessibilityLabel ?? `${wording(props.value)}, ${ends().join(" – ")}`}>
      <Canvas
        class="w-full"
        style={{ height: token("space-large") + token("space-extra-tight") }}
        draw={(cx, { width, height }) => {
          const stroke = token("space-extra-tight");
          const marked = stroke + token("space-micro");
          const count = Math.max(2, Math.round((width - marked) / (stroke * RANGE_STEP)) + 1);
          const step = (width - marked) / (count - 1);
          const at = share();
          const chosen = at === undefined ? undefined : Math.round(at * (count - 1));
          const colors = cx.createLinearGradient(marked / 2, 0, width - marked / 2, 0);
          for (const [place, name] of RANGE) colors.addColorStop(goodness(place), token(name));
          for (let index = 0; index < count; index++) {
            const [wide, high] = index === chosen ? [marked, height] : [stroke, token("space-section")];
            cx.fillStyle = index === chosen ? mark(at!) : plain() ? token("secondary") : colors;
            cx.beginPath();
            cx.roundRect(marked / 2 + index * step - wide / 2, (height - high) / 2, wide, high, wide / 2);
            cx.fill();
          }
        }}
      />
      <View class="flex-row justify-between gap-(--space-small)">
        {ends().map((end) => <Text class={`shrink truncate text-sm ${quiet()}`} style={{ maxWidth: "50%" }}>{end}</Text>)}
      </View>
    </View>
  );
}

export interface TakuPhoto {
  /** Imported ("./assets/beach.jpg"). */
  image: ImageAsset;
  /** Who it is from. */
  name?: string;
  avatar?: ImageAsset;
  /** Below the picture, in one row: how many like it. */
  footer?: JSX.Element;
}

export interface TakuPhotoStackProps {
  /** Two or three. The first is in front, the next behind it on the right. */
  items: TakuPhoto[];
  /** Which one is in front, counted from 0; without it the stack keeps its own. */
  index?: number;
  onChange?: (event: { index: number }) => void;
}

const MOST_PHOTOS = 3;
/** In front, behind on the right, behind on the left. */
const PHOTO_PLACES = [
  { translate: "0% 0%", rotate: "0deg", scale: 1 },
  { translate: "30% 0%", rotate: "8deg", scale: 0.9 },
  { translate: "-30% 0%", rotate: "-8deg", scale: 0.9 },
];

/** Two or three posts or pictures as prints on a pile. One that is pressed comes to the front. */
export function TakuPhotoStack(props: TakuPhotoStackProps): JSX.Element {
  const own = signal(0);
  const items = () => listed(props.items).slice(0, MOST_PHOTOS);
  const front = () => Math.min(Math.max(0, items().length - 1), Math.max(0, Math.round(amount(props.index) ?? own())));
  const place = (index: number) => (index - front() + items().length) % items().length;
  const bring = (index: number) => {
    own.set(index);
    handler(props.onChange)?.({ index });
  };
  return (
    <View class="grid items-center justify-items-center">
      <Each of={items()}>
        {(photo, index) => {
          const behind = () => place(index()) > 0;
          return (
            <View
              testID={`photo-${index()}`}
              class={`rounded-(--radius-medium-elements) ${behind() ? "bg-background" : "bg-card"}`}
              style={{
                ...PHOTO_PLACES[place(index())],
                ...cardEdge(),
                gridColumn: 1,
                gridRow: 1,
                zIndex: -place(index()),
                width: "56.2%",
                padding: token("space-tight") + token("space-micro"),
                paddingBottom: token("space-regular"),
                gap: token("space-small"),
                boxShadow: behind() || colorScheme() === "dark" ? "none" : [{ x: 0, y: token("space-tight"), blur: token("space-regular"), color: token("fills-control-background") }],
                transitionProperty: "translate, rotate, scale, background-color",
                transitionDuration: reduceMotion() ? 0 : 280,
                transitionTimingFunction: `cubic-bezier(${(SETTLE as number[]).join(", ")})`,
              }}
            >
              <If when={given(photo().name)}>
                {(name) => (
                  <View class="flex-row items-center gap-(--space-tight)">
                    <TakuAvatars size={token("space-section")} items={[{ name: name(), image: photo().avatar }]} />
                    <Text class="shrink truncate text-sm text-foreground">{name()}</Text>
                  </View>
                )}
              </If>
              <View class="aspect-square overflow-hidden rounded-(--radius-minimal) bg-muted">
                <If when={photo().image}>{(image) => <Image src={image()} fadeDuration={0} class="size-full object-cover" />}</If>
              </View>
              {photo().footer}
              {/* What is behind is only to be brought forward: nothing on it is pressed. */}
              <If when={behind()}>
                <Button class={`absolute inset-(--space-none) rounded-(--radius-medium-elements) ${FOCUS_RING}`} accessibilityLabel={given(photo().name) ?? `${index() + 1} / ${items().length}`} onPress={() => bring(index())} />
              </If>
            </View>
          );
        }}
      </Each>
    </View>
  );
}

export interface TakuCoverProps {
  /** What it is, for a screen reader, and its first letters where there is no picture. */
  name: string;
  image?: ImageAsset;
  /** A record with the picture as its label, in place of the sleeve. */
  record?: boolean;
  /** The record turns while this is true. */
  playing?: boolean;
  /** By default 64. */
  size?: number;
}

/** What music comes in: a sleeve with its record half out, or the record itself. */
export function TakuCover(props: TakuCoverProps): JSX.Element {
  const size = () => sized(props.size, token("space-screen"));
  const picture = (side: () => number) => (
    <If when={props.image} else={<Letters name={props.name} size={side()} />}>
      {(image) => <Image src={image()} fadeDuration={0} class="size-full object-cover" />}
    </If>
  );
  const ground = () => (props.image ? undefined : groundOf(props.name));
  return (
    <View accessible role="image" accessibilityLabel={wording(props.name)}>
      <If when={props.record} else={(
        // Three quarters as large, the record is seen by three sixteenths beyond the sleeve. On a dark card its grooves tell it.
        <View style={{ width: size() * 1.1875, height: size() }}>
          <View class="absolute" style={{ left: size() * 0.4375, top: size() * 0.125 }}><Disc size={size() * 0.75} grooves={colorScheme() === "dark"} /></View>
          <View class="items-center justify-center overflow-hidden rounded-(--radius-medium-elements)" style={{ width: size(), height: size(), backgroundColor: ground() }}>
            {picture(size)}
            <View class="absolute inset-(--space-none) rounded-(--radius-medium-elements) border border-fills-control-background" />
          </View>
        </View>
      )}>
        <Record size={size()} ground={ground()} playing={Boolean(props.playing)}>{picture(() => size() * RECORD_LABEL)}</Record>
      </If>
    </View>
  );
}

export interface TakuCoverTextProps {
  /** The photograph, imported. */
  image: ImageAsset;
  /** What the picture shows, for a screen reader. */
  accessibilityLabel?: string;
  /** Optional six-digit tint override. By default the device samples the bottom of the original photo. */
  shade?: string;
  /** A small line above the title: where it is from, when. */
  meta?: string;
  title: string;
  /** What follows the title, in up to two lines. */
  detail?: string;
  /** Its shape. By default four to three; `class="aspect-square"` for half the width. */
  class?: string;
  onPress?: () => void;
}

/** The copy of a cover takes this share of it until it is measured. */
const COVER_COPY = 0.4;

/**
 * Words on a photograph: a headline, a place, a story. The picture is sharp above; toward the text it goes out of
 * focus and takes a wash of its own hue. Only very bright photos receive any extra dimming.
 */
export function TakuCoverText(props: TakuCoverTextProps): JSX.Element {
  const inside = InsideCard();
  const height = signal(0);
  const copy = signal(0);
  const adaptive = shadersAvailable();
  const wash = () => coverWash(props.shade, (coverColors as Record<string, string>)[props.image?.url]);
  // Leave the color gradient anchored to the caption box. Blur only the last
  // half of its approach, ending at the first line inside the top padding.
  const stops = () => {
    const measured = height() > 0 && copy() > 0;
    const text = measured ? Math.min(1, copy() / height()) : COVER_COPY;
    const ramp = Math.min(text, (1 - text) / 2);
    const padding = measured ? Math.min(text, token("space-standard") / height()) : 0;
    const caption = 1 - text;
    const blurEnd = caption + padding;
    const at = (share: number) => Math.round(share * 1000) / 10;
    return {
      from: at(caption - ramp),
      text: at(caption),
      blurStart: at(blurEnd - ramp / 2),
      blurMiddle: at(blurEnd - ramp / 4),
      blurEnd: at(blurEnd),
    };
  };
  const layer = "absolute inset-(--space-none) size-full object-cover";
  const cover = (
    <View
      class={`overflow-hidden ${inside ? "rounded-(--radius-medium-elements)" : "rounded-(--radius-cards-and-menus)"} bg-muted ${props.class ?? "aspect-4/3"}`}
      onLayout={({ bounds }) => height.set(bounds.size.height)}
    >
      <ShaderEffect
        class="absolute inset-(--space-none) size-full"
        source={adaptive ? COVER_EFFECT : undefined}
        uniforms={{ start: stops().from / 100, caption: stops().text / 100, dim: brightCoverDim(wash()) }}
      >
        <Image src={props.image} fadeDuration={0} class={layer} accessible role="image" accessibilityLabel={given(props.accessibilityLabel)} />
        {/* The picture again, out of focus by 4 and then by 12, each let in by a mask: the text stands on the last. */}
        <Image src={props.image} fadeDuration={0} blurRadius={token("blur-sm")} class={layer} style={{ maskImage: `linear-gradient(transparent ${stops().blurStart}%, black ${stops().blurMiddle}%)` }} />
        <Image src={props.image} fadeDuration={0} blurRadius={token("blur-md")} class={layer} style={{ maskImage: `linear-gradient(transparent ${stops().blurMiddle}%, black ${stops().blurEnd}%)` }} />
      </ShaderEffect>
      {/* Once, over all of it: a wash on each blurred picture would show where they meet. */}
      <View
        testID="cover-wash"
        class="absolute inset-(--space-none)"
        style={{ backgroundImage: `linear-gradient(${faded(wash().color, 0)} ${stops().from}%, ${faded(wash().color, wash().text)} ${stops().text}%, ${faded(wash().color, wash().end)} 100%)` }}
      />
      <View class="absolute inset-x-(--space-none) bottom-(--space-none) gap-(--space-tight) p-(--space-standard)" onLayout={({ bounds }) => copy.set(bounds.size.height)}>
        <If when={given(props.meta)}>{(meta) => <Text class="truncate text-sm font-medium text-labels-on-ink">{meta()}</Text>}</If>
        <Text role="header" class="line-clamp-2 text-2xl font-medium text-labels-on-ink">{wording(props.title)}</Text>
        <If when={given(props.detail)}>{(detail) => <Text class="line-clamp-2 text-sm text-labels-on-ink">{detail()}</Text>}</If>
      </View>
    </View>
  );
  // Only what can be called is pressed: a card may hand over anything.
  return handler(props.onPress) ? <TakuPressable size="card" onPress={() => handler(props.onPress)?.()}>{cover}</TakuPressable> : cover;
}

/** How wide the label of a record is, as a share of it. */
const RECORD_LABEL = 0.43;
const RECORD_TURN_MS = 8000;

/** The light on a record stays where it is; only its label is seen to turn. */
function Record(props: { size: number; ground?: string; playing: boolean; children: JSX.Element }): JSX.Element {
  const turn = createSpin(() => props.playing);
  const label = () => props.size * RECORD_LABEL;
  return (
    <View class="items-center justify-center" style={{ width: props.size, height: props.size }}>
      <View class="absolute inset-(--space-none)"><Disc size={props.size} grooves /></View>
      <View
        testID="record-label"
        class="items-center justify-center overflow-hidden rounded-full"
        style={{ width: label(), height: label(), backgroundColor: props.ground, transform: [{ rotate: turn.interpolate({ inputRange: [0, 1], outputRange: ["0deg", "360deg"] }) }] }}
      >
        {props.children}
      </View>
      <View class="absolute size-(--space-extra-tight) rounded-full bg-labels-on-attention" />
    </View>
  );
}

/** From 0 to 1 with each turn, evenly, while [turns]. It stops where it is and goes on from there. */
function createSpin(turns: () => boolean): AnimatedValue {
  const turn = createAnimatedValue(0);
  let latest = 0;
  const spin = (mine: number, from: number) => void turn.timing(1, { duration: (1 - from) * RECORD_TURN_MS, easing: "linear" }).then(({ finished }) => {
    if (!finished || mine !== latest) return;
    turn.set(0);
    spin(mine, 0);
  });
  effect(() => {
    const goes = turns() && onScreen() && !reduceMotion();
    const mine = ++latest;
    void turn.stop().then(({ value }) => {
      if (goes && mine === latest) spin(mine, value);
    });
  });
  cleanup(() => {
    latest++;
    void turn.stop();
  });
  return turn;
}

/** A record is black by day and by night; the hairline around it tells it from a dark card. */
function Disc(props: { size: number; grooves?: boolean }): JSX.Element {
  return (
    <Canvas
      style={{ width: props.size, height: props.size }}
      draw={(cx, { width }) => {
        const middle = width / 2;
        const ring = (radius: number) => {
          cx.beginPath();
          cx.arc(middle, middle, radius, 0, Math.PI * 2);
        };
        ring(middle);
        cx.fillStyle = token("labels-on-attention");
        cx.fill();
        if (props.grooves) {
          // Two sheens across from each other, as a lamp makes them.
          const sheen = cx.createConicGradient(0, middle, middle);
          const [light, none] = [faded(token("labels-on-ink"), 0.16), faded(token("labels-on-ink"), 0)];
          for (const [at, paint] of [[0, none], [0.14, none], [0.21, light], [0.28, none], [0.64, none], [0.71, light], [0.78, none], [1, none]] as const) sheen.addColorStop(at, paint);
          cx.fillStyle = sheen;
          cx.fill();
          // Finer or fainter lines than these make patterns of their own on a screen.
          cx.strokeStyle = faded(token("labels-on-ink"), 0.08);
          cx.lineWidth = Math.max(0.7, width * 0.011);
          for (let groove = 0; groove < 9; groove++) {
            ring(width * (0.24 + groove * 0.022));
            cx.stroke();
          }
        }
        cx.strokeStyle = token("border");
        cx.lineWidth = token("space-micro");
        ring(middle - cx.lineWidth / 2);
        cx.stroke();
      }}
    />
  );
}
