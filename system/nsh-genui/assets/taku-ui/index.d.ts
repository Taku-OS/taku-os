// Generated from index.tsx by system/nsh-genui/tests/check-tsx.py --write. Do not edit.
import type { ImageAsset, JSX } from "nsh";
import type { ProgressProps, SliderProps, SwitchProps } from "nsh/base";
export declare const TAKU_UI_VERSION: string;
/** Token values for a `style`, a Canvas or a chart. Read them where they are used: they follow light and dark. */
export declare const TakuTokens: {
    colors: {
        readonly canvas: string;
        readonly surfaceDefault: string;
        readonly surfaceSecondary: string;
        readonly foreground: string;
        readonly textPrimary: string;
        readonly textSecondary: string;
        readonly textTertiary: string;
        readonly brand: string;
        readonly positive: string;
        readonly destructive: string;
        readonly strokeHairline: string;
        readonly onInverse: string;
    };
    radius: {
        readonly sm: number;
        readonly md: number;
        readonly lg: number;
        readonly xl: number;
        readonly pill: number;
    };
    /** Text without a family has `body`. As classes: `font-sans`, `font-display`, `font-mono`. */
    fonts: {
        /** Space Grotesk, for the number or code a card is about. It has one weight, and its tabular 1 has a foot: size it, no bold and no `tabular-nums`. */
        readonly display: string;
        /** Hanken Grotesk, with the phone's own Noto Sans for Chinese. */
        readonly body: string;
        /** JetBrains Mono, for identifiers and code. */
        readonly mono: string;
    };
    spacing: {
        readonly xs: number;
        readonly sm: number;
        readonly md: number;
        readonly lg: number;
        readonly xl: number;
        readonly xxl: number;
    };
};
/** What gives under the finger, by how much of the card it is: the smaller, the further, for the eye to see it. */
export type TakuPressSize = "card" | "tile" | "control";
/** What a fill says. `primary` says nothing: it is the ink. */
export type TakuTone = "primary" | "brand" | "positive" | "warning" | "destructive";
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
export declare function TakuSurface(props: TakuSurfaceProps): JSX.Element;
export type TakuIconName = "plane" | "train" | "car" | "map" | "locate" | "home" | "bed" | "utensils" | "coffee" | "bag" | "chef-hat" | "package" | "truck" | "wallet" | "coins" | "budget" | "tag" | "check" | "checklist" | "calendar" | "clock" | "hourglass" | "bell" | "dumbbell" | "run" | "stand" | "heart" | "droplet" | "flame" | "leaf" | "moon" | "sun" | "cloud" | "bolt" | "play" | "pause" | "skip-back" | "skip-forward" | "waveform" | "earbuds" | "comment" | "send" | "book" | "music" | "photos" | "sliders" | "sparkles" | "file-attachment" | "lock" | "wifi" | "arrow-right" | "arrow-up-right" | "close";
export interface TakuIconProps {
    name: TakuIconName;
    /** By default 16, as beside a card's title. */
    size?: number;
}
/** A small glyph in the ink of the text beside it. */
export declare function TakuIcon(props: TakuIconProps): JSX.Element;
export interface TakuBrandMarkProps {
    /** As people say it: "Air Canada", "国泰航空", "Starbucks". A name that is not known gets its first letters. */
    name: string;
    /** By default 16, as beside a card's title. */
    size?: number;
}
/** The mark of an airline, a shop or a service, for a title row. The name stands beside it in words. */
export declare function TakuBrandMark(props: TakuBrandMarkProps): JSX.Element;
/** A picture of the project's own, imported ("./assets/logo.png"), or anything drawn. */
export type TakuLogo = ImageAsset | JSX.Element;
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
/** One card. In the Feed, in Chat and inside another card, one without a tone keeps its content and draws no second frame. */
export declare function TakuCard(props: TakuCardProps): JSX.Element;
/** The sky is a photograph by day and by night; the others are light alone. All of them follow the appearance. */
export type TakuScene = "sky" | "sunset" | "emerald" | "aurora";
export interface TakuSceneCardProps extends Pick<TakuCardProps, "children" | "title" | "icon" | "trailing" | "class"> {
    scene?: TakuScene;
}
/**
 * A card that shows a place: a scene to its edge, its title on the scene, and a `TakuGlassFrame` below for
 * the facts. In the Feed publish it with `layout.surface: "media"`. One on a page, never one in another card.
 */
export declare function TakuSceneCard(props: TakuSceneCardProps): JSX.Element;
export interface TakuGlassFrameProps {
    children?: JSX.Element;
    /** The brighter band along the bottom, in one row: the price or the gate on the left, one button on the right. */
    footer?: JSX.Element;
    class?: string;
}
/** Frosted glass over a scene, with a lit rim. Only in a `TakuSceneCard`: on a plain card there is nothing to frost. */
export declare function TakuGlassFrame(props: TakuGlassFrameProps): JSX.Element;
/** `primary` is the one action a card is for; the others stay quiet. `brand` is only for what cannot wait. */
export type TakuButtonVariant = "primary" | "brand" | "secondary" | "ghost" | "destructive";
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
export declare function TakuButton(props: TakuButtonProps): JSX.Element;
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
export declare function TakuPressable(props: TakuPressableProps): JSX.Element;
export interface TakuChipProps {
    label: string;
    selected?: boolean;
    disabled?: boolean;
    onPress?: () => void;
    accessibilityLabel?: string;
}
/** One choice of a few, or a filter. Not a label: a chip answers a press. */
export declare function TakuChip(props: TakuChipProps): JSX.Element;
export type TakuBadgeTone = "neutral" | "brand" | "positive" | "warning" | "destructive";
export interface TakuBadgeProps {
    label: string;
    tone?: TakuBadgeTone;
}
/** A state worth noticing: late, failed, low. The words say it; the dot's color only repeats it. */
export declare function TakuBadge(props: TakuBadgeProps): JSX.Element;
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
export declare function TakuInput(props: TakuInputProps): JSX.Element;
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
export declare function TakuTabs(props: TakuTabsProps): JSX.Element;
export interface TakuSegmentedProps {
    items: TakuTabItem[];
    value: string;
    onChange: (id: string) => void;
    /** What is chosen: "Size". */
    accessibilityLabel?: string;
}
/** One of two to five short options, each as wide as its word: a size, a unit, a range. */
export declare function TakuSegmented(props: TakuSegmentedProps): JSX.Element;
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
export declare function TakuDialog(props: TakuDialogProps): JSX.Element;
export interface TakuSectionHeaderProps {
    title: string;
    detail?: string;
}
export declare function TakuSectionHeader(props: TakuSectionHeaderProps): JSX.Element;
export interface TakuKeyValueProps {
    label: string;
    value: string;
    /** The one row the reader came for: a heavier value, not a colored one. */
    accent?: boolean;
}
export declare function TakuKeyValue(props: TakuKeyValueProps): JSX.Element;
/** Between groups that space alone does not separate. */
export declare function TakuDivider(): JSX.Element;
export interface TakuEmptyStateProps {
    title: string;
    message?: string;
}
export declare function TakuEmptyState(props: TakuEmptyStateProps): JSX.Element;
export interface TakuSwitchProps extends Pick<SwitchProps, "checked" | "disabled" | "onChange" | "accessibilityLabel"> {
    /** Before the switch, on one row that answers a press anywhere. Without it, give `accessibilityLabel`. */
    label?: string;
}
/** A setting that takes effect at once: `checked`, and `onChange={({ checked }) => ...}`. */
export declare function TakuSwitch(props: TakuSwitchProps): JSX.Element;
export interface TakuSliderProps extends Pick<SliderProps, "min" | "max" | "disabled" | "accessibilityLabel"> {
    value: number;
    /** What the value is a whole number of once the finger is up, counted from `min`; 1 by default, and 0 for any value. The thumb never moves in steps. */
    step?: number;
    /** Many times during a drag, with round numbers between the steps too: show them as they are. At the end once more, with the step it comes to rest on. */
    onChange?: (event: {
        value: number;
    }) => void;
    /** Once, on a step, where the user let go: save here. */
    onChangeEnd?: (event: {
        value: number;
    }) => void;
}
/**
 * A value picked along a track. The thumb is where the finger is at every pixel, whatever the step, and slides to the
 * nearest one when it is let go; the numbers of the card say each value on the way and turn to the last.
 */
export declare function TakuSlider(props: TakuSliderProps): JSX.Element;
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
export declare function TakuProgress(props: TakuProgressProps): JSX.Element;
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
export declare function TakuRollingNumber(props: TakuRollingNumberProps): JSX.Element;
export interface TakuTextRollProps {
    /** A code, a time or a word or two: "C48", "18:40", "Boarding". */
    text: string;
    /** What it was before the card was there: the first time the card is shown, it turns from that. */
    from?: string;
    /** The text's own classes. */
    class?: string;
}
/** A short text whose characters turn, one after the other, to what they are now. The ones that stay stand still. */
export declare function TakuTextRoll(props: TakuTextRollProps): JSX.Element;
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
export declare function TakuMotion(props: TakuMotionProps): JSX.Element;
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
export declare function TakuMetric(props: TakuMetricProps): JSX.Element;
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
    fact?: {
        value: string;
        label?: string;
    };
    /** In the footer of a `card`: one `TakuButton variant="secondary"`. */
    action?: JSX.Element;
    /** In the footer of a `card`: up to four real departures, behind a button. The one that is chosen gives both ends their times. */
    times?: TakuRouteTime[];
    /** Which of `times` it is; without it the card keeps its own. */
    chosen?: number;
    onChoose?: (event: {
        index: number;
    }) => void;
    scene?: TakuScene;
}
/** From one place to another: a flight, a train, a ride. */
export declare function TakuRoute(props: TakuRouteProps): JSX.Element;
/** An airliner, 40 wide, to lead a `TakuPill` about a flight. */
export declare function TakuPlane(): JSX.Element;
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
export declare function TakuChange(props: TakuChangeProps): JSX.Element;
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
/** One dot of a grid the user fills in: a habit's day, a seat, a slot. Put a row of them in `flex-row justify-between`. */
export declare function TakuMatrixCell(props: TakuMatrixCellProps): JSX.Element;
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
/** How a whole divides: a budget, storage, a day. */
export declare function TakuSegmentedBar(props: TakuSegmentedBarProps): JSX.Element;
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
/** One share of a whole as a ring, with its number inside: a day's goal, a battery. */
export declare function TakuRingGauge(props: TakuRingGaugeProps): JSX.Element;
export interface TakuDotGridProps {
    /** How many are done. The last of them is the one that is now, and takes the brand color. */
    value: number;
    total?: number;
    columns?: number;
    accessibilityLabel: string;
}
/** Each part of a whole as a dot: the days of a plan, the sessions of a course, 41 of 100. */
export declare function TakuDotGrid(props: TakuDotGridProps): JSX.Element;
/** After `quote` come the three charges, then other names for signs before them. */
export type TakuDotGlyphName = "sun" | "partly-cloudy" | "cloud" | "rain" | "snow" | "bolt" | "wind" | "fog" | "moon" | "sunrise" | "sunset" | "sleep" | "heart" | "focus" | "humidity" | "leaf" | "flame" | "energy" | "lamp" | "air-conditioner" | "ball" | "golf" | "hockey" | "racing" | "trophy" | "run" | "walk" | "plane" | "train" | "car" | "pin" | "file" | "lock" | "quote" | "power-low" | "power-medium" | "power-high" | "clear" | "cloudy" | "storm" | "clear-night" | "activity" | "air-quality" | "heating" | "ball-sport" | "motor-racing" | "flight" | "transit" | "place" | "receipt" | "summary";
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
export declare function TakuDotGlyph(props: TakuDotGlyphProps): JSX.Element;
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
export declare function TakuPill(props: TakuPillProps): JSX.Element;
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
export declare function TakuStatRow(props: TakuStatRowProps): JSX.Element;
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
/** Who is in it, or where it is from: one, or up to four that overlap. */
export declare function TakuAvatars(props: TakuAvatarsProps): JSX.Element;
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
export declare function TakuListRow(props: TakuListRowProps): JSX.Element;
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
/** Where something is on its way through a few stages: an order, an application, a repair. */
export declare function TakuSteps(props: TakuStepsProps): JSX.Element;
export interface TakuCheckRowProps {
    label: string;
    checked: boolean;
    onChange?: (event: {
        checked: boolean;
    }) => void;
    disabled?: boolean;
}
/** One line of a list to tick: what is to do on the left, its box on the right. */
export declare function TakuCheckRow(props: TakuCheckRowProps): JSX.Element;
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
    onChange?: (event: {
        index: number;
    }) => void;
}
/** One week of a calendar, with what is on in it as dots. */
export declare function TakuWeekStrip(props: TakuWeekStripProps): JSX.Element;
export interface TakuDotTrendProps {
    /** In order; the last is now, and takes the brand color. The newest are shown: 20 in a half-width card, 45 in a full one. */
    values: number[];
    /** What the bottom and the top row stand for. By default the values' own range with a tenth of it around. */
    min?: number;
    max?: number;
    accessibilityLabel: string;
}
/** How one measure went, as a line of dots on a field of faint ones: a heart rate, a price, a temperature. */
export declare function TakuDotTrend(props: TakuDotTrendProps): JSX.Element;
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
/** Up to three goals of one day, each a ring in the next. Their numbers stand beside them. */
export declare function TakuRings(props: TakuRingsProps): JSX.Element;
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
/** Where a score stands between bad and good: the air, a sleep, a risk. The number itself stands above it. */
export declare function TakuRangeScale(props: TakuRangeScaleProps): JSX.Element;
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
    onChange?: (event: {
        index: number;
    }) => void;
}
/** Two or three posts or pictures as prints on a pile. One that is pressed comes to the front. */
export declare function TakuPhotoStack(props: TakuPhotoStackProps): JSX.Element;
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
export declare function TakuCover(props: TakuCoverProps): JSX.Element;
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
/**
 * Words on a photograph: a headline, a place, a story. The picture is sharp above; toward the text it goes out of
 * focus and takes a wash of its own hue. Only very bright photos receive any extra dimming.
 */
export declare function TakuCoverText(props: TakuCoverTextProps): JSX.Element;
