# Chat, Tasks and Settings components: implementation spec

Source: Figma file `QTAdyYw1weemFA7poVerNY` (Taku Mobile Design System 2026).
Extracted 2026-12-16 with read-only inspection (design context, variable definitions, and Plugin API reads of
bound variables, styles and effects on the main components).

| Frame | Node | Notes |
|---|---|---|
| Settings & Lists | `4127:461` | Light specimens `4127:465`, Dark specimens `4127:662` |
| Chat & Tasks | `4126:690` | Light specimens `4126:694`, Dark specimens `4126:816` |
| Multiline Composer Light / Dark | `4143:303` / `4143:341` | |
| Task and chat patterns Light / Dark | `4149:372` / `4149:412` | |

Main component nodes (use these for any future re-check):

| Component | Main node |
|---|---|
| Mobile / Divider | `4127:15` (set), variant `4127:16` |
| Mobile / Status | `4127:17` (set) |
| Mobile / Settings Row | `4127:27` (set) |
| Mobile / Toggle | `4126:86` (set) |
| Settings Group | `4246:738` |
| Mobile / Account | `4127:411` (set) |
| Mobile / Composer | `4126:540` (set) |
| Mobile Icon Button | `4090:219` (set) |
| Voice Waveform | `4248:773` |
| Mobile / Chat Message | `4126:598` (set) |
| Chat / Message Row | `4270:1518` (set) |
| Chat / User Message with Agent Reaction | `4268:1509` |
| Chat / Emoji Reaction | `4268:1507` |
| Mobile / Task Card | `4126:611` (set) |
| Mobile / Suggestion | `4149:335` |
| Mobile / Task quotation | `4149:337` |
| Mobile / Task progress | `4149:342` |
| Mobile / Chat list row | `4149:365` |

## Conventions in this document

- Colors are given as `Variable name` (Light value / Dark value). All color variables come from the
  local `Color` collection (modes `Light Mode`, `Dark Mode`) unless marked `Icon Context/…` (local
  collection `Icon Context`, modes `Default`, `Primary Action`, `Attention Action`).
- Spacing, radius and font-size values are named by their `Dimensions` variable, for example
  `Spacing/12 Regular` = 12.
- **RAW** marks a value that is not bound to a variable or style in Figma. Every RAW value is listed
  again in the "Unbound values" section at the end.
- Padding is written as top / right / bottom / left.
- `HUG` = size to content, `FILL` = stretch to the parent, `FIXED` = fixed size.
- Letter spacing `-1%` means -1% of the font size (for example -0.16px at 16px, -0.12px at 12px).
- Figma effect radii are Figma values. The generated CSS from Figma turns `BACKGROUND_BLUR r32` into
  `backdrop-filter: blur(16px)` (CSS blur = radius / 2). Choose one conversion for React Native and
  Android and use it everywhere (see Notes).

## Light and dark: summary

Each Light and Dark frame pair was compared node by node (structure, size, text style, effect style,
bound variable name and component variant):

| Pair | Nodes compared | Result |
|---|---|---|
| Settings & Lists, Light vs Dark specimens | 145 | Identical. Dark sets `Color` mode = `Dark Mode` on the specimen frame. Only variable values change. |
| Chat & Tasks, Light vs Dark specimens | 256 | Same structure. 4 differences, all in icon glyph variants inside two composer buttons (see Composer, "Dark differences"). The rendered colors are the same as a pure swap. |
| Multiline Composer, Light vs Dark | 40 | Identical apart from the mode. |
| Task and chat patterns, Light vs Dark | 56 | Identical apart from the mode. |

So the dark theme is a variable-mode swap. No component changes structure, geometry, text style or effect in dark.

---

## Tokens used by these components

### Color variables (Light / Dark)

| Variable | Light | Dark | Notes |
|---|---|---|---|
| Backgrounds/Canvas | `#E3E3E3` | `#121212` | |
| Backgrounds/Primary | `#FFFFFF` | `#1B1B1B` | Toggle Off thumb |
| Labels/Solid | `#1B1B1B` | `#E3E3E3` | |
| Labels/Primary | `#000000EB` | `#FFFFFFEB` | |
| Labels/Secondary | `#000000CC` | `#FFFFFFCC` | Also the **user bubble fill** |
| Labels/Tertiary | `#000000A3` | `#FFFFFFA3` | |
| Labels/Quaternary | `#0000007A` | `#FFFFFF7A` | |
| Labels/Placeholder | `#0000005C` | `#FFFFFF5C` | |
| Labels/Inverse/Secondary | `#FFFFFFCC` | `#000000CC` | Web code syntax `var(--message-user-text)`; user bubble text |
| Labels/Destructive | → Accents/Red `#F14E42` | `#F14E42` | Web code syntax `var(--labels-destructive)` |
| Separators/Default | `#00000014` | `#FFFFFF14` | |
| Fills/Control Background | `#00000014` | `#FFFFFF14` | |
| Fills/Inset Content Background | `#0000000F` | `#FFFFFF0F` | |
| Fills/Tag Background | `#0000000A` | `#FFFFFF0A` | |
| Accents/Brand | `#FF5A1F` | `#FF5A1F` | |
| Accents/Green | `#64CE74` | `#64CE74` | |
| Accents/Red | `#F14E42` | `#F14E42` | |
| Icons/Primary | → Labels/Primary | → Labels/Primary | Web `var(--icons-primary)` |
| Icons/Secondary | → Labels/Secondary | → Labels/Secondary | Web `var(--icons-secondary)` |
| Icons/Tertiary | → Labels/Tertiary | → Labels/Tertiary | Web `var(--icons-tertiary)` |
| Icons/Destructive | → Labels/Destructive `#F14E42` | `#F14E42` | Web `var(--icons-destructive)` |
| Actions/Attention/Background | → Accents/Brand `#FF5A1F` | `#FF5A1F` | |
| Actions/Attention/Foreground | `#1B1B1B` | `#1B1B1B` | Fixed dark in both themes |
| Actions/Primary/Background | → Labels/Solid `#1B1B1B` | `#E3E3E3` | |
| Actions/Primary/Foreground | `#FFFFFF` | `#1B1B1B` | |
| Inputs/Composer Background | `#FFFFFFEB` | `#202020A3` | |
| Overlays/Popup Surface | `#FFFFFFA3` | `#202020A3` | Web `var(--popup-surface)` |
| Backgrounds/Task Progress Inset | → Fills/Control Background `#00000014` | → Reference/Surface/Opacity 48 `#0000007A` | Dark aliases a **different** token than light |
| Dot Matrix/Trend/Opacity 24 | `#0000003D` | `#FFFFFF3D` | Only used for the spinner track (see Notes) |
| Icon Context/Foreground | Default: → Icons/Primary; Primary Action: → Icons/On Primary (`#FFFFFF` / `#1B1B1B`); Attention Action: → Icons/On Attention (`#1B1B1B` both) | | Mode set on the button container |
| Icon Context/Inverse | Default: → Backgrounds/Primary; Primary Action: → Actions/Primary/Foreground; Attention Action: → Actions/Attention/Foreground | | |

### Dimension variables used

| Group | Values used |
|---|---|
| Spacing | `00 None`=0, `02 Extra Tight`=2, `04 Tight`=4, `08 Small`=8, `10 Intermediate`=10, `12 Regular`=12, `16 Standard`=16, `24 Section`=24, `48 Spacious`=48 |
| Corner Radius | `00 Square`=0, `04 Minimal`=4, `08 Small Elements`=8, `16 Compact Cards`=16, `24 Cards and Menus`=24, `32 Multiline Composer`=32, `Full Buttons and Pills`=9999 |
| Font Size | `12 Caption`=12, `14 Label`=14, `16 Body`=16, `24 Title`=24 |

### Text styles used

| Style | Family / weight | Size | Line height | Letter spacing |
|---|---|---|---|---|
| Body/16 Regular 24 | Hanken Grotesk Regular 400 | 16 (`Font Size/16 Body`) | 24px | -1% |
| Hanken Grotesk/Body/16 | Hanken Grotesk Regular 400 | 16 | 140% (22.4px) | 0 |
| Hanken Grotesk/Chat/16 | Hanken Grotesk Regular 400 | 16 | 24px | 0 |
| Chat/Reaction Emoji 16 | Hanken Grotesk Regular 400 | 16 | 24px | 0 |
| Hanken Grotesk/Label/16 | Hanken Grotesk Medium 500 | 16 | 140% | 0 |
| Hanken Grotesk/Label/16 Tall | Hanken Grotesk Medium 500 | 16 | 150% (24px) | -1% |
| Hanken Grotesk/Body/14 | Hanken Grotesk Regular 400 | 14 (`Font Size/14 Label`) | 140% (19.6px) | 0 |
| Hanken Grotesk/Caption/12 Compact | Hanken Grotesk Regular 400 | 12 (`Font Size/12 Caption`) | 130% (15.6px) | -1% |
| Hanken Grotesk/Body/12 | Hanken Grotesk Regular 400 | 12 | 140% | 0 |
| Space Grotesk/Title/24 Compact | Space Grotesk Regular 400 | 24 (`Font Size/24 Title`) | 105% | -1% |
| Hanken Grotesk/Title/24 | Hanken Grotesk SemiBold 600 | 24 | 120% | 0 |

`Hanken Grotesk/Body/12` and `Hanken Grotesk/Title/24` are only used by specimen captions and headings on the
frames. No component uses them.

### Effect styles used

| Style | Definition | Used by |
|---|---|---|
| Backdrop Blur/lg | `BACKGROUND_BLUR` radius 32 | Settings Group, Account, Chat Message (both roles), Task quotation |
| Backdrop Blur/Task Content | `BACKGROUND_BLUR` radius 32 | Emoji Reaction, Task progress steps inset |
| Backdrop Blur/Transcript Reveal | `BACKGROUND_BLUR` radius 0 | Composer "Progressive Text Reveal" overlay |
| Glass/Compact Surfaces | `GLASS` frost 8, refraction 0.96, depth 32, dispersion 0.55, light 0.80 at -45°. Description: "Task cards, composer and plugin picker. Frost 8px. Refraction 96%. Depth 32. Light 80%. Angle -45 degrees. Dispersion 55%." | Composer (all states), Task Card, Task progress |

None of these components uses a `Shadow/*` style.

---

# Part 1: Settings & Lists (base list library)

Frame header text: **"SETTINGS & LISTS"**, "Rows and groups for preferences and connected services."

What this frame does **not** contain (searched every node in both specimen columns):

- no **leading icon** slot or variant on any row;
- no **subtitle under the title** except the hidden optional `Note` (see Settings Row);
- no **section footer** text;
- no **pressed / highlighted** row state (only `Default` and `Disabled`);
- no **checkmark-off** state image (Select with `Selected=false` just hides the check);
- no **leading separator inset** (dividers run the full content width; there is nothing to inset past);
- no plain grouped list without a title.

Treat these as gaps in the source, not as permission to invent values. They are repeated in Notes.

## 1.1 Mobile / Divider

Purpose (component description): "Settings separator. Width stretches with its parent."

| Property | Value |
|---|---|
| Variants | `Style=Default` only |
| Height | 1px (FIXED, **RAW**) |
| Width | FILL parent (component default 356, RAW) |
| Fill | `Separators/Default` (`#00000014` / `#FFFFFF14`) |
| Radius | none |
| Inset | none inside the component. Inside a Settings Group the Rows container has 12px horizontal padding, so the divider starts 12px from the card's left edge and ends 12px from its right edge (same as the row text). |
| Placement | Only **between** rows. No divider above the first or below the last row. |

## 1.2 Mobile / Status

Purpose: "Connection status used by account and plugin rows."

| Property | Value |
|---|---|
| Variants | `Tone` = `Active` \| `Idle` \| `Error`; text property `Label` (default "Connected") |
| Layout | Horizontal, gap `Spacing/08 Small` (8), padding `Spacing/00 None`, items centered vertically |
| Size | width 140 FIXED (**RAW**), height HUG = 16 |
| Indicator | Ellipse 6×6 (**RAW**) |
| Label text | `Hanken Grotesk/Caption/12 Compact`, color `Labels/Tertiary` for all tones |

| Tone | Indicator fill | Example label on the frame |
|---|---|---|
| Active | `Accents/Green` `#64CE74` | "Connected" |
| Idle | `Labels/Tertiary` (`#000000A3` / `#FFFFFFA3`) | "Not connected" |
| Error | `Accents/Red` `#F14E42` | "Connection failed" |

Light vs dark: Idle dot and label swap with `Labels/Tertiary`. Green and red are the same in both themes.

## 1.3 Mobile / Settings Row

Component description (verbatim): "16px text / 24px line height; vertical padding 16; row gap 12;
value-to-icon gap 4. Navigation and external icons 18px; select and secret icons 24px. Optional note wraps
and grows the row. Default and Disabled states retained."

### Properties

| Property | Type | Default |
|---|---|---|
| Type | variant: `Nav` \| `Info` \| `Toggle` \| `Select` \| `Secret` \| `Action` \| `Destructive` \| `External` | `Nav` |
| State | variant: `Default` \| `Disabled` (all 8 types have both) | `Default` |
| Label | text | "Label" |
| Note | text | "Supporting information" |
| Show note | boolean | false |
| Value | text | "Value" |
| Show value | boolean | true |
| Selected | boolean (Select type) | true |
| Trailing icon | instance swap | Chevron, Right |
| Selection icon | instance swap | Check |
| Reveal icon | instance swap | Eye, Type=Off |
| External icon | instance swap | Arrow, Top Right |

### Row container (all types)

| Property | Value |
|---|---|
| Layout | Horizontal, items centered vertically |
| Gap (content to trailing) | `Spacing/12 Regular` = 12 |
| Padding | `Spacing/16 Standard` 16 / `Spacing/00 None` 0 / 16 / 0 |
| Min height | 56 (**RAW**). Height HUG: grows when the label wraps or the note shows. |
| Width | FILL (component default 356; 368 inside a 392-wide group) |
| Background | none (transparent). The card fill comes from Settings Group. |
| Radius | `Corner Radius/00 Square` = 0 |
| Border / effects | none |
| Hit target | The whole row (≥ 56 high, full width). The trailing icons have no separate hit area in the design. |

### Content column (left)

| Element | Value |
|---|---|
| Container | Vertical, gap `Spacing/04 Tight` = 4, padding 0, width FILL, content centered vertically, clips content |
| Label | `Body/16 Regular 24` (Hanken Grotesk Regular 16 / 24px / -1%), width FILL, wraps (auto height). Color `Labels/Primary`; `Labels/Destructive` for Destructive. |
| Note (hidden unless `Show note`) | `Hanken Grotesk/Caption/12 Compact` (12 / 130% / -1%), color `Labels/Secondary` |

### Trailing group (right)

| Property | Value |
|---|---|
| Layout | Horizontal, gap `Spacing/04 Tight` = 4 (value to icon), padding 0, items centered |
| Size | HUG; min height 24 (**RAW**) |
| Value text | `Body/16 Regular 24`, no wrapping |

### Per-type trailing content and colors

| Type | Label color | Trailing content (left to right) | Trailing sizes and colors |
|---|---|---|---|
| Nav | `Labels/Primary` | Value (if `Show value`) + Chevron right | Value `Labels/Secondary`; Chevron 18×18, glyph `Icons/Secondary` |
| Info | `Labels/Primary` | Value | Value `Labels/Secondary`; no icon |
| Toggle | `Labels/Primary` | Mobile / Toggle, `Size=Medium` | 40×24 (see 1.4) |
| Select | `Labels/Primary` | Check (only when `Selected=true`) | 24×24, glyph `Icons/Primary` |
| Secret | `Labels/Primary` | Value (masked text, if `Show value`) + Eye (Type=Off) "Reveal icon" | Value `Labels/Tertiary`; Eye 24×24, glyph `Icons/Tertiary` |
| Action | `Labels/Primary` | none | Label spans the full width |
| Destructive | `Labels/Destructive` (`#F14E42` both themes) | none | |
| External | `Labels/Primary` | Arrow, Direction=Top Right | 18×18, glyph `Icons/Primary` |

Glyph sizes inside the icon frames (vector bounds, for reference): Chevron 5.8×9 in 18; Check 18×16 in 24;
Eye 22×20 in 24; Arrow top-right 13.5×10.1 in 18.

### States

| State | Change |
|---|---|
| Default | as above |
| Disabled | Whole row opacity 0.40 (**RAW**). No color or layout changes. |

Specimen examples on the frame (labels as captioned): "Type=Nav, State=Default", "Type=Secret, State=Default",
"Type=External, State=Disabled", "Info Default", "Toggle Default", "Select Default", "Action Default",
"Destructive Default".

Light vs dark: pure variable swap. Destructive red does not change.

## 1.4 Mobile / Toggle (switch)

Purpose: "Settings switch. Reuses the existing Switcher artwork. Value and State are independent."

| Property | Value |
|---|---|
| Variants | `Value` = `Off` \| `On`; `State` = `Default` \| `Disabled`; `Size` = `Small` \| `Medium` \| `Large` (component default `Large`, settings rows use `Medium`) |
| Layout | Horizontal, padding `Spacing/04 Tight` 4 on all sides, items centered. Thumb at start when Off, at end when On. |
| Radius | `Corner Radius/Full Buttons and Pills` (track and circular thumb) |

| Size | Track (W×H, RAW) | Thumb (RAW) |
|---|---|---|
| Small | 32×20 | 12 |
| Medium | 40×24 | 16 |
| Large | 48×28 | 20 |

| Value | Track fill | Thumb fill |
|---|---|---|
| Off | `Separators/Default` (`#00000014` / `#FFFFFF14`) | `Backgrounds/Primary` (`#FFFFFF` / `#1B1B1B`) |
| On | `Accents/Brand` `#FF5A1F` | `Labels/Solid` (`#1B1B1B` / `#E3E3E3`) |

| State | Change |
|---|---|
| Disabled | Opacity 0.36 (**RAW**). Note: a disabled Toggle *row* uses opacity 0.40 on the row, and the toggle inside stays `State=Default`. |

No border, shadow or blur. No hit-target padding is defined. Medium is 40×24, smaller than the 48dp Android minimum, so the row must take the tap (see Notes).

## 1.5 Settings Group (grouped, inset section)

Component description: "Add remove or reorder Settings Row components inside the Rows slot. The group grows
with its content. Use Divider components between rows." Frame caption: "Rows slot  Add remove or reorder settings".

### Properties

| Property | Type | Default |
|---|---|---|
| Title | text | "Settings" |
| Rows | slot | 5 × Nav rows with 4 dividers between them ("Main assistant", "Voice", "Language", "Notifications", "Privacy", all with `Show value=false`) |

### Structure and geometry

| Element | Value |
|---|---|
| Group container | Vertical, gap `Spacing/16 Standard` = 16 (section header to card), padding `Spacing/00 None`, clips content. Width FIXED 380 on the component, FILL when placed. Height HUG. Effect: `Backdrop Blur/lg` (radius 32) on this outer frame, which has no fill. |
| Section header ("Group Title") | `Hanken Grotesk/Label/16` (Medium 16 / 140% / 0), color `Labels/Primary`, HUG, no padding (aligned with the card's outer edge, not with the row text). |
| Card ("Rows" slot) | Vertical, gap `Spacing/00 None` 0, padding 0 / `Spacing/12 Regular` 12 / 0 / 12, radius `Corner Radius/24 Cards and Menus` = 24, fill `Fills/Tag Background` (`#0000000A` / `#FFFFFF0A`), clips content, width FILL, height HUG. No border, no shadow. |
| Rows | `Mobile / Settings Row`, width FILL (card width − 24) |
| Separators | `Mobile / Divider` between rows, width FILL, 1px, `Separators/Default`. Inset 12px from both card edges (from the card padding). No extra leading inset. |
| First and last row | No special top or bottom padding. The 16px row padding gives the space to the card's rounded edge. |

Example height: 5 rows × 56 + 4 dividers × 1 = 284 (card); + 22 (title) + 16 (gap) = 322.

Section footer: **not present** in the design.

Light vs dark: pure variable swap (card fill `#0000000A` → `#FFFFFF0A`, separators `#00000014` → `#FFFFFF14`, text and icons swap).

## 1.6 Mobile / Account

Purpose: "Settings account summary with editable initial and name and nested connection status."

| Property | Value |
|---|---|
| Variants / props | `State=Default` only; text `Initial` ("A"), text `Name` ("Alex") |
| Container | Horizontal, gap `Spacing/16 Standard` 16, padding `Spacing/12 Regular` 12 on all sides, items centered. Width 380 FIXED (**RAW**), height HUG (80). |
| Radius | `Corner Radius/24 Cards and Menus` 24 |
| Fill | `Fills/Tag Background` |
| Effect | `Backdrop Blur/lg` (32) |
| Avatar | 56×56 (**RAW**), circle (`Corner Radius/Full Buttons and Pills`), fill `Fills/Tag Background`, clips. Initial centered: `Space Grotesk/Title/24 Compact`, `Labels/Primary`. |
| Content column | Vertical, gap `Spacing/04 Tight` 4, width FILL. Name: `Space Grotesk/Title/24 Compact`, `Labels/Primary`. Below it, a nested `Mobile / Status` (Tone=Active, "Connected"). |
| Chevron | Chevron right, 18×18; glyph fill `Icon Context/Foreground` (Default mode → `Icons/Primary`). |
| Hit target | Whole card |

Light vs dark: pure variable swap.

---

# Part 2: Chat & Tasks

Frame header text: **"CHAT & TASKS"**, "Messages and controls for conversations and tasks."

## 2.1 Mobile Icon Button (used inside the composer)

Description: "Icon colors: Set Icon Context on the button container. Default follows semantic label color;
Primary Action follows the primary foreground; Attention Action uses a dark foreground in both themes. Swapped
monochrome icons inherit this mode. Do not override glyph fills in individual instances."

| Property | Value |
|---|---|
| Variants | `Size` 32 \| 40 \| 48; `Hierarchy` Attention \| Primary \| Secondary \| Tertiary; `State` Default \| Pressed \| Disabled; `Icon` instance swap |
| Shape | Square size × size, radius `Corner Radius/Full Buttons and Pills`, padding 0, icon centered |
| Icon size | 16 (size 32), 18 (size 40), 20 (size 48). All **RAW**. |
| Hit target | Equal to the button size (the composer uses 40) |

| Hierarchy | Icon Context mode | Fill | Glyph |
|---|---|---|---|
| Attention | Attention Action | `Actions/Attention/Background` `#FF5A1F` | `Actions/Attention/Foreground` `#1B1B1B` (both themes) |
| Primary | Primary Action | `Actions/Primary/Background` (`#1B1B1B` / `#E3E3E3`) | `Actions/Primary/Foreground` (`#FFFFFF` / `#1B1B1B`) |
| Secondary | Default | `Fills/Control Background` | `Labels/Solid` |
| Tertiary | Default | none (transparent) | `Labels/Solid` |

| State | Change |
|---|---|
| Pressed | opacity 0.80 (**RAW**) |
| Disabled | fill `Fills/Tag Background` (Tertiary keeps no fill), glyph `Labels/Placeholder`, opacity 1 |

## 2.2 Mobile / Composer (single line and multiline)

Component description: "Glass 8px mapped to Glass/02 Light translucent surface mapped to system 64% background.
Usage — Send action: The orange send button uses Attention Action Icon Context, keeping its arrow dark in both
Light and Dark themes. Preserve the nested button color binding when swapping its icon."
Description on the Listening and Transcribing variants: "Listening shows the waveform. Transcribing replaces
speech with editable text while retaining the active waveform. Finish transitions to Typing."

### Properties

| Property | Values |
|---|---|
| State | `Empty` \| `Typing` \| `Plugin` \| `Working` \| `Disabled` \| `Multiline` \| `Listening` \| `Transcribing` |
| Lines | `1` \| `2` \| `3` (`2` and `3` exist only for `State=Multiline`) |
| Prompt | text, default "Ask Taku to do anything..." |
| Transcript | text, default "Can you check the fli" |

The Chat & Tasks frame shows Empty, Typing, Plugin, Working, Listening and Transcribing. Multiline (Lines 2 and 3)
is on the Multiline Composer frames. `Disabled` exists in the component set but no frame shows it.

### Shell, all single-line states

| Property | Value |
|---|---|
| Size | width 380 FIXED (**RAW**), **height 64 FIXED (RAW)** |
| Layout | Horizontal, padding `Spacing/12 Regular` 12 on all sides, items centered |
| Gap | `Spacing/04 Tight` 4 (Empty, Typing, Working, Disabled); `Spacing/00 None` 0 (Plugin); `Spacing/08 Small` 8 (Listening, Transcribing) |
| Radius | `Corner Radius/Full Buttons and Pills` (pill) |
| Fill | `Inputs/Composer Background` (`#FFFFFFEB` / `#202020A3`) |
| Effect | `Glass/Compact Surfaces` |
| Border | none |

### Shell, multiline (`State=Multiline`)

| Property | Value |
|---|---|
| Size | width 380 FIXED, height HUG. Lines=2 → 120; Lines=3 → 142. No max height and no scroll behavior is defined (see Notes). |
| Layout | Vertical, gap `Spacing/12 Regular` 12, padding `Spacing/12 Regular` 12 on all sides, clips content |
| Radius | `Corner Radius/32 Multiline Composer` = 32 |
| Fill / effect | same as single line (`Inputs/Composer Background`, `Glass/Compact Surfaces`) |
| Text row | Horizontal, gap `Spacing/08 Small` 8, padding 0 / `Spacing/08 Small` 8 / 0 / 8, width FILL. Text `Hanken Grotesk/Body/16`, `Labels/Primary`, FILL, wraps. The text starts 20px from the shell edge (12 + 8). |
| Actions row | Height 40 FIXED, width FILL, gap 0. Leading actions (FILL, gap 0): Plus button. Trailing actions (HUG, aligned end, gap 0): Mic button, Voice button. All are 40px Tertiary icon buttons. |

Example texts: Lines=2 "Plan a trip to Tokyo next week and find a hotel near the station."; Lines=3 "This is a long chat that
has to be broken into two lines. It's really long and even being broken into three lines."

### Slot contents per state (left to right)

| State | Contents | Text |
|---|---|---|
| Empty | Plus (40, Tertiary) · Content (FILL) · Mic (40, Tertiary) · Voice (40, Tertiary) | Prompt, `Hanken Grotesk/Body/16`, `Labels/Placeholder` |
| Typing | Plus (Tertiary) · Content · Mic (Tertiary) · **Send** (40, **Attention**, Arrow Up icon) | Typed text, `Hanken Grotesk/Body/16`, `Labels/Primary` |
| Plugin | Leading content (FILL, h40, gap 0): Plus (Tertiary) + plugin chip · Trailing actions (HUG, h40, gap 0): Mic, Voice | Chip: horizontal, gap `Spacing/04 Tight` 4, h24, padding 0, pill radius, **no fill**. Plugin logo 16×16 (multicolor brand art, must not be recolored) + name "Figma" in `Hanken Grotesk/Body/16`, `Labels/Primary`. |
| Working | Plus (Tertiary) · Content · **Stop** (40, **Primary**, Pause icon) | Status text, for example "Checking flights to Tokyo...", `Hanken Grotesk/Body/16`, `Labels/Primary` |
| Disabled | Same as Working, but the last button is **Attention, State=Disabled** (Arrow Up). Whole shell opacity 0.40 (**RAW**). | `Labels/Primary` |
| Listening (recording) | Speech content (FILL, h32, gap 4, clips): Voice Waveform (FILL) · Stop (40, Primary) | none |
| Transcribing | Speech content (FILL, h32, gap 0, clips): Transcript reveal (FILL) + Voice Waveform (173 FIXED, **RAW**) · Stop (40, Primary) | Transcript `Hanken Grotesk/Body/16`, `Labels/Primary`, one line, HUG |

Content column (Empty, Typing, Working, Disabled): vertical, gap 4, padding 0, width FILL, clips; text width FILL.

Icons: all glyphs 18×18 in 40px buttons. Plus and Mic glyphs are bound to `Labels/Solid`. Voice glyph is bound
to `Icon Context/Foreground` (Default → `Icons/Primary`). Send arrow: `Icon Context/Foreground` in Attention
Action mode = `#1B1B1B`. Stop glyph: a 12×12 rounded square (radius `Corner Radius/04 Minimal`, rendered 3.6 after
scaling) in `Actions/Primary/Foreground`.

### Voice Waveform

| Property | Value |
|---|---|
| Container | Horizontal, gap `Spacing/02 Extra Tight` 2, h32 FIXED, items aligned to the **end** (right), clips. Width 308 on the component, FILL in Listening, 173 in Transcribing. |
| Bars | 62 children, each 3px wide (RAW), radius `Corner Radius/Full Buttons and Pills`, fill `Labels/Solid` |
| Idle dots | first 56 bars: 3×3 at opacity 0.20 (RAW) |
| Live bars | last 6 bars: heights 8, 13, 6, 8, 11, 4 (RAW), opacity 0.55, 0.55, 0.55, 0.55, 0.55, 0.38 (RAW) |

The heights are a static sample. The animation is not specified (see Notes).

### Transcript reveal (Transcribing)

| Element | Value |
|---|---|
| Transcript Reveal frame | Horizontal, FILL, h32, clips |
| "Progressive Text Reveal" overlay | Absolute, pinned to the right edge of the reveal frame, 90 (RAW) × 32. Linear gradient (direction reversed horizontally) whose **two stops are both bound to `Inputs/Composer Background`**, so the overlay is a flat veil at the composer color. Effect `Backdrop Blur/Transcript Reveal` (radius 0). Visually it fades the newest characters. |

### Dark differences (Chat & Tasks specimens)

| Location | Light | Dark | Rendered result |
|---|---|---|---|
| Typing → Send arrow | `Arrow Color=Dark, Up`, glyph `Icon Context/Foreground` | `Arrow Color=Light, Up`, glyph `Icon Context/Inverse` | Both `#1B1B1B` in Attention Action mode, so there is no visible difference |
| Working → Stop glyph | `Pause Color=Light`, glyph `Actions/Primary/Foreground` (`#FFFFFF`) | `Pause Color=Dark`, glyph bound to **remote library variable `Main/Foreground`** (renders `#1B1B1B`) | Same as `Actions/Primary/Foreground` in dark (`#1B1B1B`) |

Implement with the light bindings in both themes: `Icon Context/Foreground` for the send arrow and
`Actions/Primary/Foreground` for the stop glyph. They give the dark result automatically.

Other dark values: shell `#202020A3`; Primary stop button `#E3E3E3` fill with `#1B1B1B` glyph; send button stays
orange with a dark arrow; Plus, Mic and waveform use `Labels/Solid` = `#E3E3E3`.

## 2.3 Mobile / Chat Message (bubble)

Description: "User and Agent chat bubbles. Short text hugs content; default bubble cap 332px with 316px text cap.
Use Chat / Message Row for role alignment. No retry/error variant is provided."

| Property | Agent | User |
|---|---|---|
| Variant | `Role=Agent` | `Role=User` |
| Text property | `Message` | `Message` |
| Layout | Vertical, gap 0, padding `Spacing/08 Small` 8 on all sides | same |
| Size | HUG width and height; max width 332 (**RAW**) | same |
| Radius (TL / TR / BR / BL) | 16 / 16 / 16 / **4** (`Corner Radius/16 Compact Cards`, BL `Corner Radius/04 Minimal`) | 16 / 16 / **4** / 16 (BR `Corner Radius/04 Minimal`) |
| Fill | `Fills/Inset Content Background` (`#0000000F` / `#FFFFFF0F`) | `Labels/Secondary` (`#000000CC` / `#FFFFFFCC`) |
| Effect | `Backdrop Blur/lg` (32) | `Backdrop Blur/lg` (32) |
| Text style | `Hanken Grotesk/Chat/16` (Regular 16 / 24px / 0) | same |
| Text color | `Labels/Secondary` | `Labels/Inverse/Secondary` (`#FFFFFFCC` / `#000000CC`) |
| Text max width | 316 (**RAW**), wraps | same |
| Border | none | none |

Single-line bubble height = 40 (24 + 8 + 8); two lines = 64.

In dark mode the user bubble becomes a light bubble (`#FFFFFFCC`) with dark text (`#000000CC`). This comes from the variable swap.

## 2.4 Chat / Message Row (role alignment)

Description: "Role-aligned message rows: Agent reserves 48px on the right; User reserves 48px on the left.
Verified at 380px row width. Known audit issue: narrower rows do not automatically reduce the nested 332px
bubble / 316px text caps. Do not treat arbitrary-width resizing as verified."

| Role | Layout | Padding (T/R/B/L) | Alignment |
|---|---|---|---|
| Agent | Vertical, gap 0, width 380 FIXED (RAW), height HUG | 0 / `Spacing/48 Spacious` 48 / 0 / `Spacing/00 None` | bubble at start (left) |
| User | Vertical, gap 0, width 380 FIXED, height HUG | 0 / 0 / 0 / `Spacing/48 Spacious` 48 | bubble at end (right) |

Specimen texts: Agent "Taku is here, how can I help you?"; User "Can you check the flight ticket to Tokyo on November 2?".

## 2.5 Chat / User Message with Agent Reaction and Chat / Emoji Reaction

Description: "Agent emoji reaction to a user message. Uses existing Message component. Reaction overlaps bottom by
8px and sits 8px from right edge. Change Emoji on nested Reaction. Message and container hug text height."

| Element | Value |
|---|---|
| Container | Vertical, **gap −8** (RAW, makes the overlap), padding left `Spacing/48 Spacious` 48, children aligned to the end (right). Width 380 FIXED, height HUG (80 for a 2-line message). |
| Message | `Mobile / Chat Message`, Role=User (spec 2.3) |
| Reaction alignment | Horizontal, width FILL, padding right `Spacing/08 Small` 8, content aligned to the end |
| Emoji Reaction pill | Horizontal, padding 0 / `Spacing/08 Small` 8 / 0 / 8, HUG (32×24 with one emoji), radius `Corner Radius/Full Buttons and Pills` |
| Reaction fill | `Fills/Tag Background` |
| Reaction border | **2px (RAW), outside**, `Backgrounds/Canvas` (`#E3E3E3` / `#121212`). It reads as a cut-out ring against the page. |
| Reaction effect | `Backdrop Blur/Task Content` (32) |
| Emoji text | `Chat/Reaction Emoji 16` (16 / 24px). Fill **RAW `#000000`** (unbound; does not matter for color emoji glyphs). Property `Emoji` (default 👍). |

## 2.6 Mobile / Task Card

Description: "Glass 8px mapped to Glass/02 Light translucent surface mapped to system 64% background."

| Property | Value |
|---|---|
| Variants | `State` = `Running` \| `Completed` \| `Error` \| `Queued` (the frame shows Running and Completed); text `Title` |
| Size | 142 × 60, both FIXED (**RAW**) |
| Layout | Vertical, gap `Spacing/04 Tight` 4, padding `Spacing/08 Small` 8 / `Spacing/12 Regular` 12 / 8 / 12, start aligned |
| Radius | `Corner Radius/16 Compact Cards` 16 |
| Fill | `Inputs/Composer Background` (`#FFFFFFEB` / `#202020A3`) |
| Effect | `Glass/Compact Surfaces` |
| Title | `Hanken Grotesk/Label/16 Tall` (Medium 16 / 150% / -1%), `Labels/Primary`, one line, HUG |
| Status row | Horizontal, gap `Spacing/04 Tight` 4, items centered, HUG, clips |
| Status icon | 14×14 (RAW) |
| Status text | `Hanken Grotesk/Caption/12 Compact` |

| State | Icon | Icon color | Status text (example) | Text color |
|---|---|---|---|---|
| Running | Edit (pencil) | `Icons/Tertiary` | "Polishing layout" | `Labels/Tertiary` |
| Completed | Check | `Icons/Tertiary` | "Ready to review" | `Labels/Tertiary` |
| Error | Close (×) | `Icons/Destructive` `#F14E42` | "Action needed" | `Labels/Destructive` `#F14E42` |
| Queued | Clock | `Icons/Tertiary` | "Queued" | `Labels/Tertiary` |

---

# Part 3: Task and chat patterns

Frame header text: **"TASK AND CHAT PATTERNS"**, "Suggestions and task context for conversations."
Light and Dark frames are identical apart from the color mode.

## 3.1 Mobile / Suggestion (chip)

| Property | Value |
|---|---|
| Size | 169 × 40, both FIXED (**RAW**; the width fits "Create a fitness plan", so build it as hug width with height 40) |
| Layout | Horizontal, gap `Spacing/08 Small` 8, padding 8 / `Spacing/12 Regular` 12 / 8 / 12, content centered, clips |
| Radius | `Corner Radius/Full Buttons and Pills` |
| Fill | `Fills/Control Background` (`#00000014` / `#FFFFFF14`) |
| Text | `Hanken Grotesk/Label/16 Tall`, `Labels/Primary` |
| Border / effects | none |
| States | Default only (no pressed or selected state is drawn) |

## 3.2 Mobile / Task quotation

| Property | Value |
|---|---|
| Size | 332 × 72 FIXED (**RAW**) |
| Layout | Vertical, gap `Spacing/12 Regular` 12, padding 12 on all sides, clips |
| Radius | `Corner Radius/24 Cards and Menus` 24 |
| Fill | `Fills/Inset Content Background` |
| Effect | `Backdrop Blur/lg` (32) |
| Text column | Vertical, gap `Spacing/04 Tight` 4 (308 × 48 FIXED, RAW) |
| Title | `Hanken Grotesk/Label/16 Tall`, `Labels/Primary` ("Design a website") |
| Body | `Hanken Grotesk/Body/14`, `Labels/Secondary`, width FILL, wraps ("The overall layout is ready for review") |

## 3.3 Mobile / Task progress

| Property | Value |
|---|---|
| Size | 380 × 210 FIXED (**RAW**; the content is 8 + 48 + 12 + 134 + 8 = 210) |
| Layout | Vertical, gap `Spacing/12 Regular` 12, padding `Spacing/08 Small` 8 / `Spacing/12 Regular` 12 / 8 / 12, clips |
| Radius | `Corner Radius/24 Cards and Menus` 24 |
| Fill | `Overlays/Popup Surface` (`#FFFFFFA3` / `#202020A3`) |
| Effect | `Glass/Compact Surfaces` |
| Header | Vertical, gap 4. Title `Hanken Grotesk/Label/16` (Medium 16 / 140%), `Labels/Primary` ("Kyoto travel plan"). Description `Hanken Grotesk/Body/14`, `Labels/Secondary`, wraps ("Fitting the stops into three days with a break for lunch.") |
| Steps inset | Vertical, gap `Spacing/10 Intermediate` 10, padding `Spacing/12 Regular` 12, radius `Corner Radius/16 Compact Cards` 16, fill `Backgrounds/Task Progress Inset` (`#00000014` / `#0000007A`), effect `Backdrop Blur/Task Content` (32), width FILL (356), height HUG, clips |
| Step row | Horizontal, gap `Spacing/08 Small` 8, height 20, items centered |

| Step state | Icon (16×16) | Text style and color |
|---|---|---|
| Done | Check, glyph `Icons/Tertiary` | `Hanken Grotesk/Body/14`, `Labels/Tertiary` ("Grouping stops", "Checking routes", "Searching restaurant") |
| In progress | Spinner: 16px frame with a 14px ellipse **track**, stroke 2 (RAW) `Dot Matrix/Trend/Opacity 24` (`#0000003D` / `#FFFFFF3D`), and a 7×7 **arc**, stroke 2 `Labels/Solid` | `Hanken Grotesk/Body/14`, `Labels/Primary` ("Planning each day") |
| Pending | not drawn | (see Notes) |

## 3.4 Mobile / Chat list row

| Property | Value |
|---|---|
| Size | 380 × 72 FIXED (**RAW**) |
| Layout | Vertical, gap `Spacing/04 Tight` 4, padding `Spacing/12 Regular` 12 / `Spacing/08 Small` 8 / 12 / 8, content centered vertically, clips |
| Radius | `Corner Radius/08 Small Elements` 8 |
| Fill | none (transparent). No pressed or selected state is drawn. |
| Line 1 | Horizontal, space-between, gap 4, h24. Title `Body/16 Regular 24`, `Labels/Primary` ("Kyoto travel plan"). Timestamp `Hanken Grotesk/Caption/12 Compact`, `Labels/Quaternary` ("12:56 PM"). |
| Line 2 | Horizontal, gap `Spacing/16 Standard` 16, h20, items centered. Preview `Hanken Grotesk/Body/14`, `Labels/Tertiary`, 340 FIXED (RAW), single line, **truncated with an ellipsis at the end**. Unread dot 8×8 (RAW) `Accents/Brand`. |
| Separators | none in the component |

---

## Components asked for but not present in these frames

| Requested | Finding |
|---|---|
| List row with leading icon | Not present. No leading slot on `Mobile / Settings Row`. |
| Section footer | Not present. |
| Row pressed / highlighted state | Not present (rows have only Default and Disabled). |
| Attachments (file or image chips in chat or composer) | Not present. The composer Plus button is the only attachment entry point. |
| Generic tag / badge component | Not present. The nearest are Suggestion (3.1), the composer plugin chip (2.2) and Emoji Reaction (2.5). |
| Composer "sending" state | Not present. Typing (send enabled) is followed by Working (stop button). Disabled shows a disabled send. |
| Message error / retry state | Not present. The component description says so explicitly. |

## Unbound values (RAW)

Geometry:

- Settings Row min height 56; Trailing min height 24; Note layer 124×16 FIXED.
- Divider height 1.
- Status width 140; indicator 6×6.
- Toggle track 32×20 / 40×24 / 48×28; thumbs 12 / 16 / 20.
- Account width 380; avatar 56.
- Settings Group width 380.
- Icon sizes 14, 16, 18, 20, 24 everywhere.
- Icon button sizes 32 / 40 / 48. `Button Height/*` variables exist but are not bound.
- Composer width 380, single-line height 64, Plugin chip 63×24, plugin logo 16, transcript overlay width 90, Transcribing waveform width 173, speech content height 32.
- Waveform bar width 3, heights 3 / 8 / 13 / 6 / 8 / 11 / 4.
- Message bubble max width 332; text max width 316; Message Row width 380.
- Reaction container gap −8; reaction stroke weight 2.
- Task Card 142×60.
- Suggestion 169×40.
- Task quotation 332×72 and inner 308×48.
- Task progress 380×210, header 356×48, step row height 20, spinner stroke 2.
- Chat list row 380×72, line heights 24 / 20, preview width 340, unread dot 8.

Opacity:

- Disabled row 0.40; disabled composer 0.40; disabled toggle 0.36.
- Pressed icon button 0.80.
- Waveform bars 0.20 / 0.55 / 0.38.

Color:

- Emoji text fill `#000000`.
- Component-set canvas backgrounds `#FFFFFF` (documentation only, not part of any component).

Specimen layout (documentation scaffolding only): column gaps 40 / 16 / 24 / 8 and frame radius 40.

## Notes (ambiguities and decisions needed)

1. **Blur conversion.** Figma `BACKGROUND_BLUR` radius 32 was emitted as CSS `blur(16px)` by Figma's code
   generator. Decide whether RN and Android use the Figma radius (32) or the halved value (16 sigma) and apply it
   everywhere (the design system uses the halved value as σ). `GLASS` effects (refraction, depth, dispersion,
   light) have no native equivalent; the shared liquid glass renderer reproduces them with a shader (README,
   "Liquid glass").
2. **Settings Group blur placement.** `Backdrop Blur/lg` sits on the outer group frame, which has no fill. The
   filled card ("Rows" slot) has no blur. The intent is probably a blur behind the card only.
3. **Note wrapping.** The row description says "Optional note wraps and grows the row", but the Note layer is
   FIXED 124×16 in every variant. Implement the description (FILL width, wraps, row grows).
4. **Chevron color mismatch.** The Settings Row chevron uses `Icons/Secondary`. The Account chevron uses
   `Icon Context/Foreground` (= `Icons/Primary`). Confirm which one is intended for nav affordances.
5. **Composer icon bindings are mixed.** Plus and Mic glyphs bind `Labels/Solid` (`#1B1B1B`). The Voice glyph
   binds `Icon Context/Foreground` (`#000000EB`). The difference is small but real.
6. **Disabled composer send glyph.** In the `Mobile Icon Button` set, Disabled glyphs use `Labels/Placeholder`.
   Inside `Composer State=Disabled` the arrow glyph stays `Icon Context/Foreground` (`#1B1B1B`) on a
   `Fills/Tag Background` disc, under the shell's 0.40 opacity.
7. **Dark Working stop glyph** is bound to a remote library variable `Main/Foreground` (an old name; locally
   `Labels/Solid` notes "原名称：Main/Foreground"). Use `Actions/Primary/Foreground` in both themes. The result
   is the same.
8. **Multiline max height** is not defined. Variants stop at 3 lines (142). There is no `maxHeight` and no scroll
   indicator. Decide a cap (for example 3 lines, then scroll inside the text area) with design.
9. **Multiline with text has no send button.** Both multiline variants show Plus / Mic / Voice even with typed
   text. The single-line Typing state replaces Voice with Send. The multiline actions row probably should too.
10. **Single-line height is FIXED 64** while its text is auto-height and the content clips. Long text must switch
    to the Multiline variant, and the transition rule is not drawn.
11. **Transcript reveal gradient.** Both gradient stops are bound to the same variable
    (`Inputs/Composer Background`), so the 90px overlay is a flat 92%-opaque veil, not a fade. A real fade
    (transparent → composer background) is probably intended.
12. **Waveform animation** (bar heights over time, dot-to-bar transition) is not specified. Only one static frame
    exists.
13. **Message width caps.** 332 and 316 are fixed caps verified only at 380px row width (as the component
    description states). On other screen widths, derive cap = row width − 48 (and text = cap − 16), or confirm.
14. **Task Card fixed 142×60.** Titles longer than about 118px will overflow. No truncation is set. Decide on
    ellipsis or hug width.
15. **Task progress** is FIXED 210 high for 4 steps. With more or fewer steps it should hug. There is no "pending"
    (not yet started) step style.
16. **Spinner track** uses `Dot Matrix/Trend/Opacity 24` (a chart token). A semantic token such as
    `Separators/Default` or `Labels/Quaternary` may be intended.
17. **Backgrounds/Task Progress Inset** aliases `Fills/Control Background` (8%) in light but
    `Reference/Surface/Opacity 48` (`#0000007A`, a black 48% veil) in dark. This is intentional in the token, but it
    is not a symmetric swap.
18. **Accents/Red description mismatch.** The variable description says "Light #D83A42, Dark #FF6B70", but both
    modes are `#F14E42`. Labels/Destructive, Icons/Destructive and Actions/Destructive/Background inherit `#F14E42`.
19. **Disabled opacity differs**: rows and composer 0.40, toggle 0.36.
20. **Toggle default size** in the component set is `Large`, but settings rows use `Medium` (40×24). Rows should
    use Medium. Medium is below the 48dp Android touch minimum, so make the whole row the hit target.
21. **Status tokens.** `Status/Positive` and `Status/Critical` exist (aliases of Green and Red). The Status
    component binds `Accents/Green` and `Accents/Red` directly instead.
22. **Text-alignment noise.** Some hug-width text layers in Task quotation and Task progress have
    `textAlign = RIGHT`. Because they hug their content, this has no visible effect. Render them left-aligned.
23. **Chat list row preview** looked like raw 14px in Figma's generated code. The Plugin API shows it is bound to
    `Font Size/14 Label` with style `Hanken Grotesk/Body/14`. The node read is authoritative.
24. Web `codeSyntax` names on some variables differ from their Figma names (`Labels/Inverse/Secondary` →
    `--message-user-text`, `Overlays/Popup Surface` → `--popup-surface`). Map tokens by Figma name, not by the
    CSS variable name.
