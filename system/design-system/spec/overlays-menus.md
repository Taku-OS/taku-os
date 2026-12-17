# Overlays, menus, Dynamic Island and voice actions: implementation spec

Source: Figma "Taku Mobile Design System 2026", file `QTAdyYw1weemFA7poVerNY`.

| Frame | Node | Theme on frame |
|---|---|---|
| Dynamic Island | `54696:6026` | none on frame; every island variant forces `Color = Dark Mode` |
| Overlays and Feedback | `4127:1018` | "Light specimens" `4127:1022` = Light Mode, "Dark specimens" `4127:1157` = Dark Mode |
| Popup Menu Light / Dark | `4144:413` / `4144:434` | Light Mode / Dark Mode |
| Menu Divider Rules Light / Dark | `4144:540` / `4144:563` | Light Mode / Dark Mode |
| Plugin Picker Light / Dark | `4144:683` / `4144:740` | Light Mode / Dark Mode |
| Voice curved actions Light / Dark | `4137:1510` / `4262:1646` | Light uses `Theme=Light` variants; Dark frame = Dark Mode plus `Theme=Dark` variants |

How values are written in this document:

- Colors are written as `Variable/Name` plus the raw value, as `Light / Dark`. "RAW" marks a value that is **not bound to a variable**.
- Text styles use their Figma style names. Letter spacing in Figma styles is a **percent** value: `-1` means -1 % of the font size (-0.18 px at 18 px, -0.16 px at 16 px). Line height values such as `1.55` are multipliers. `24` is in px.
- Blur radii are Figma radii. CSS `backdrop-filter: blur()` needs about half that value; Figma's MCP export writes `Backdrop Blur/base` (16) as `blur(8px)`.
- No component on these frames has a stroke or border. Where a light edge shows on a glass surface, it comes from the GLASS effect's light and refraction, not from a stroke.
- No component on these frames has a drop shadow, except the voice glass (`Voice/Source Glass Refraction`) and the touch hint (`Voice/Hint Highlight`).
- No node on these 10 frames has prototype reactions or keyframe motion. All motion notes in this document come from text written on the frames.

## 0. Shared tokens referenced below

### Color variables (collection `Color`, modes Light Mode / Dark Mode)

| Variable | Light | Dark | Notes |
|---|---|---|---|
| Overlays/Popup Surface (`--popup-surface`) | `#FFFFFFA3` | `#202020A3` | Surface of every overlay on these frames. **This variable was not in the brief's list.** It is not Backgrounds/Translucent/* |
| Overlays/Scrim | `#0000007A` | `#0000007A` | |
| Overlays/Scrim Subtle | `#0000003D` | `#0000003D` | Defined but not used on these frames |
| Backgrounds/Translucent/Primary | `#FFFFFFEB` | `#1B1B1BA3` | Dynamic Island fill (always Dark) |
| Backgrounds/Translucent/Secondary | `#FFFFFFCC` | `#1B1B1B7A` | Not used here |
| Backgrounds/Translucent/Tertiary | `#FFFFFFA3` | `#1B1B1B52` | Not used here |
| Backgrounds/Canvas | `#E3E3E3` | `#121212` | Frame background only |
| Backgrounds/Primary | `#FFFFFF` | `#1B1B1B` | Selected voice arc label |
| Labels/Solid | `#1B1B1B` | `#E3E3E3` | |
| Labels/Primary | `#000000EB` | `#FFFFFFEB` | |
| Labels/Secondary | `#000000CC` | `#FFFFFFCC` | |
| Labels/Tertiary | `#000000A3` | `#FFFFFFA3` | |
| Labels/Quaternary | `#0000007A` | `#FFFFFF7A` | |
| Labels/Placeholder | `#0000005C` | `#FFFFFF5C` | |
| Labels/Destructive (`--labels-destructive`) | → Accents/Red `#F14E42` | `#F14E42` | |
| Labels/On Primary (`--labels-on-primary`) | → Actions/Primary/Foreground `#FFFFFF` | `#1B1B1B` | |
| Labels/On Destructive (`--labels-on-destructive`) | → Actions/Destructive/Foreground `#FFFFFF` | **`#1B1B1B`** | Dark text on red in dark mode |
| Labels/On Attention (`--labels-on-attention`) | → Actions/Attention/Foreground `#1B1B1B` | `#1B1B1B` | |
| Icons/Primary (`--icons-primary`) | → Labels/Primary | → Labels/Primary | |
| Icons/Destructive (`--icons-destructive`) | → Labels/Destructive | → Labels/Destructive | |
| Separators/Default | `#00000014` | `#FFFFFF14` | |
| Fills/Control Background | `#00000014` | `#FFFFFF14` | |
| Fills/Tag Background | `#0000000A` | `#FFFFFF0A` | |
| Actions/Primary/Background | → Labels/Solid `#1B1B1B` | `#E3E3E3` | |
| Actions/Primary/Foreground | `#FFFFFF` | `#1B1B1B` | |
| Actions/Destructive/Background | → Accents/Red `#F14E42` | `#F14E42` | |
| Actions/Destructive/Foreground | `#FFFFFF` | `#1B1B1B` | |
| Actions/Attention/Background | → Accents/Brand `#FF5A1F` | `#FF5A1F` | |
| Actions/Attention/Foreground | `#1B1B1B` | `#1B1B1B` | |
| Accents/Green / Red / Brand | `#64CE74` / `#F14E42` / `#FF5A1F` | same | |
| Status/Positive / Critical / Low / Warning | → Accents/Green / Red / Brand / Yellow | same | Not bound directly on these frames; toasts bind Accents/* |

Collection `Icon Context` (modes Default / Primary Action / Attention Action): `Foreground` → Icons/Primary / Icons/On Primary / Icons/On Attention. Monochrome icons bind this variable. Every Popup Menu Item and Mobile Button sets `Icon Context = Default`.

Collection `Dynamic Island` (single mode): `Surface #000000`, `Foreground #FFFFFF`, `Camera #121212`, `Surface subtle` (`--island-surface-subtle`) `#0000000A`, `Foreground muted` (`--island-foreground-muted`) `#FFFFFF3D`, `Compact Height 32`, `Expanded Width 396`.

### Dimension variables

| Variable | Value |
|---|---|
| Corner Radius/Full Buttons and Pills | 9999 |
| Corner Radius/40 Sheets (`--radius-sheet`, aliases Spacing/40 Extra Large) | 40 |
| Corner Radius/48 Phone Frame | 48 |
| Corner Radius/24 Cards and Menus | 24 |
| Corner Radius/16 Compact Cards | 16 |
| Corner Radius/08 Small Elements | 8 |
| Spacing/00 None, 02 Extra Tight, 04 Tight, 06 Compact, 08 Small, 12 Regular, 16 Standard, 20 Relaxed, 24 Section, 48 Spacious | 0, 2, 4, 6, 8, 12, 16, 20, 24, 48 |
| Button Height/40 Default | 40 |
| Font Size/12 Caption, 14 Label, 16 Body, 18 Lead, 20 Heading | 12, 14, 16, 18, 20 |

### Text styles used

| Style | Family / weight | Size | Line height | Letter spacing |
|---|---|---|---|---|
| Hanken Grotesk/Body/18 Tall | Hanken Grotesk Regular 400 | 18 | 1.55 (27.9 px) | -1 % |
| Hanken Grotesk/Body/18 | Regular 400 | 18 | 1.4 | 0 |
| Hanken Grotesk/Body/16 | Regular 400 | 16 | 1.4 | 0 |
| Body/16 Regular 24 (no "Hanken Grotesk/" prefix in its name) | Regular 400 | 16 | 24 px | -1 % |
| Hanken Grotesk/Label/16 Tall | Medium 500 | 16 | 1.5 (24 px) | -1 % |
| Hanken Grotesk/Label/16 | Medium 500 | 16 | 1.4 | 0 |
| Hanken Grotesk/Body/14 | Regular 400 | 14 | 1.4 | 0 |
| Hanken Grotesk/Body/14 Compact | Regular 400 | 14 | 1.42 | -1 % |
| Hanken Grotesk/Body/12 | Regular 400 | 12 | 1.4 | 0 |
| Hanken Grotesk/Caption/12 Compact | Regular 400 | 12 | 1.3 | -1 % |
| Space Grotesk/Title/20 Compact | Space Grotesk Regular 400 | 20 | 1.05 | -1 % |

### Effect styles used

| Style | Definition | Figma description |
|---|---|---|
| Glass/Popup Menu | GLASS frost 24, refraction 0.96, depth 32, light 0.8 at -45°, dispersion 0.55, splay 0 | "Attachment popup menu. Frost 24px. Refraction 96%. Depth 32. Light 80%. Angle -45 degrees. Dispersion 55%. Source 1725:2101. Closest existing preset for strongly refractive frosted cards." |
| Glass/Compact Surfaces | GLASS frost 8, refraction 0.96, depth 32, light 0.8 at -45°, dispersion 0.55 | "Task cards, composer and plugin picker. Frost 8px. …" |
| Glass/Light | GLASS frost 8, refraction 0.8, depth 24, light 0.8 at -45°, dispersion 0.2 | "Compact controls over simple backgrounds." |
| Glass/Soft | GLASS frost 24, refraction 0.4, depth 24, light 0.8 at -45°, dispersion 0.2 | "Content cards over detailed backgrounds." |
| Glass/Clear | GLASS frost 0, refraction 1.0, depth 24, light 0.8 at -45°, dispersion 0.2 | "Floating controls with pronounced refraction." |
| Glass/Dynamic Island (remote library style) | GLASS frost 24, refraction 1.0, depth 100, light 0.8 at -45°, dispersion 0.55, splay 0 | not available locally |
| Dynamic Island/Pill Edge Refraction (remote) | BACKGROUND_BLUR 0.01 + custom SHADER "Taku · Edge Refraction" (dispersion 0.4, flare 0.25) | |
| Backdrop Blur/sm / base / lg | BACKGROUND_BLUR 8 / 16 / 32 | |
| Voice/Progressive Backdrop, Voice/Source Progressive Backdrop | progressive BACKGROUND_BLUR 0 → 24, top (0.5, 0) to bottom (0.5, 1) | |
| Voice/Source Glass Refraction | GLASS frost 0, refraction 1, depth 24, light 1.0 at 0°, dispersion 1 + DROP_SHADOW `#00000014` 0/0 blur 32 spread 0 | |
| Voice/Glow Blur | LAYER_BLUR 58 | |
| Voice/Hint Highlight | DROP_SHADOW `#FFFFFF3D` x0 y2 blur 4 spread 0 | |

---

## 1. Popup Menu

Component `Popup Menu` (`4254:924`). The item is the component set `Popup Menu Item` (`4254:915`).

Frame description (Popup Menu frames): "Add remove or reorder rows in the Items slot. The menu grows with its content."

Component description: "Add remove or reorder menu items in the Items slot. Two items do not use a divider. With more than two items place one divider before the destructive action group. Ordinary items do not need dividers."

Specimens: "Flexible items" (Camera, Photos, Files, Plugins; 4 items, no divider) and "Two items without divider" (Rename, Delete).

### Container

| Property | Value |
|---|---|
| Width | 182 (fixed on every instance; RAW, no variable) |
| Height | hugs content (4 items = 204, 2 items = 108, 3 items + divider = 161) |
| Padding | 8 on all sides (Spacing/08 Small) |
| Layout | vertical; `Items` slot gap 4 (Spacing/04 Tight) |
| Radius | 24 (Corner Radius/24 Cards and Menus), clips content |
| Fill | Overlays/Popup Surface `#FFFFFFA3` / `#202020A3` |
| Effect | Glass/Popup Menu |
| Border / shadow | none |
| Scrim | none shown |

### Popup Menu Item

Variants: `Tone = Default | Destructive`. No pressed, disabled, selected or "without icon" variant exists.

| Property | Value |
|---|---|
| Width | fills the Items slot (166 inside the 182 menu) |
| Height | min 40 (RAW); actual 44 = 8 + 27.9 (line) + 8 |
| Padding | 8 on all sides (Spacing/08 Small) |
| Gap icon → label | 8 (Spacing/08 Small) |
| Icon | 18 × 18, left, vertically centered; icon components are drawn at 24 px and scaled into an 18 px slot |
| Label | Hanken Grotesk/Body/18 Tall; fills the remaining width; wraps (no truncation set) |
| Hit target | whole row: 166 × 44 |

| Element | Tone=Default | Tone=Destructive |
|---|---|---|
| Label | Labels/Primary `#000000EB` / `#FFFFFFEB` | Labels/Destructive `#F14E42` / `#F14E42` |
| Icon glyph | Icons/Primary (= Labels/Primary) | Icons/Destructive (= `#F14E42`) |
| Row background | none | none |

Icons used: Camera, Photos, File attachment, Plugins, Edit, AI (sparkle), Manage (hexagon), Trash.

### Light vs Dark

Same structure. Dark only switches variable modes: surface `#202020A3`, labels `#FFFFFFEB`, the destructive red stays the same.

---

## 2. Menu divider (Destructive group divider) and its rules

Frames: "Menu Divider Rules" Light `4144:540` and Dark `4144:563`.

Text on the frame, quoted exactly:

- Title: "MENU DIVIDER RULES"
- Description: **"Two items use no divider. With more than two items insert one divider before Delete or other destructive actions."**
- Specimen captions: "Three items with Delete" (Rename, Edit with Taku, ─, Delete) and "Three items with Uninstall" (Chat with Taku, Manage, ─, Uninstall).

The Popup Menu component description repeats the rule: "Two items do not use a divider. With more than two items place one divider before the destructive action group. Ordinary items do not need dividers."

How to implement the rule:

1. Menu with 2 items: no divider, even when one item is destructive.
2. Menu with more than 2 items and a destructive group: exactly one divider, placed directly before the first destructive item. The destructive group sits at the end of the menu in every specimen.
3. Menu with more than 2 items and no destructive item: no divider ("Flexible items" specimen).
4. Never place dividers between ordinary items.

| Property | Value |
|---|---|
| Node | rectangle "Destructive group divider", a direct child of the Items slot |
| Thickness | 1 |
| Width | full width of the Items slot (166). Inset 0 from the item edges, which places it 8 from the menu edge (the menu padding) |
| Vertical spacing | the slot gap: 4 above and 4 below. No extra margin |
| Color | Separators/Default `#00000014` / `#FFFFFF14` |
| Radius | 0 |
| Resulting height | 3 items + divider = 8 + 44 + 4 + 44 + 4 + 1 + 4 + 44 + 8 = **161** |

Light vs Dark: identical structure; only the variables swap.

---

## 3. Plugin Picker

Component set `Mobile / Plugin Picker` (`4144:628`), with a single variant `Type=Plugins and files` (`4144:629`). The item component is `Plugin Picker Item` (`4265:923`).

Frame description: "Find plugins and files to use in a conversation." Specimen caption: "Plugins and files".

Component description, quoted: "Items slot accepts any number of Plugin Picker Item instances. Hug content up to 240px. The list scrolls vertically beyond the maximum. Hint and type use Body 14 / Tertiary. Names use Body 16 / Primary. Icons 18px."

Brand logo guidance, quoted: "Brand artwork: Preserve the original multicolor logo. Do not recolor it with generic monochrome Icon Context tokens." (Figma, Gmail, Google Calendar.) For Notion: "Preserve the supplied logo and its theme treatment. Do not apply generic action-icon recoloring."

### Container

| Property | Value |
|---|---|
| Width | 380 (RAW) |
| Height | hugs content, **max 240** (RAW) |
| Padding | top 8, left 8, right 8 (Spacing/08 Small), **bottom 0** (Spacing/00 None) |
| Gap (hint row → list) | 4 (Spacing/04 Tight) |
| Radius | 24 (Corner Radius/24 Cards and Menus), clips content |
| Fill | Overlays/Popup Surface `#FFFFFFA3` / `#202020A3` |
| Effect | Glass/Compact Surfaces. This is a different glass from the Popup Menu |
| Border / shadow | none |

### Search hint row ("Frame 297")

| Property | Value |
|---|---|
| Size | full width (364) × 36 (RAW) |
| Padding | 8 on all sides; radius 9999 (Corner Radius/Full Buttons and Pills) |
| Fill | none |
| Text | "Type to search plugins and files", Hanken Grotesk/Body/14, Labels/Tertiary `#000000A3` / `#FFFFFFA3`, width 348 |

### Items list (slot)

| Property | Value |
|---|---|
| Max height | 192 (RAW); scrolls vertically (`overflow-y: auto`), clips horizontally |
| Gap | 4 (Spacing/04 Tight) |
| Content | Plugin Picker Item instances (5 in Light, 6 in Dark). The last item is cut off at the container's bottom edge, because bottom padding is 0 |

### Plugin Picker Item (single variant, no states)

| Property | Value |
|---|---|
| Size | full width (364) × **40 fixed** (RAW) |
| Padding | left/right 8, top/bottom 0 (vertically centered) |
| Gap | 8 (Spacing/08 Small) |
| Icon | 18 × 18 at (8, 11). Monochrome icons bind Icons/Primary; brand logos keep their own colors |
| Label (name) | Body/16 Regular 24, Labels/Primary; fills the remaining width; single line, truncated with an ellipsis |
| Type (right) | e.g. "Plugin"; Hanken Grotesk/Body/14, Labels/Tertiary; hugs its text, no wrap |
| Row background | none (no hover, pressed or selected state is defined) |

### Light vs Dark

Variables swap only. Content differs: the Dark specimen has 6 items (Search, Figma, Notion, Gmail, Gmail, Google Calendar); Light has 5 (Search, Figma, Notion, Gmail, Google Calendar). The extra Gmail row in Dark looks like an authoring artifact. The Internet glyph is the monochrome icon and recolors through Icons/Primary; the brand logos use the same artwork in both themes.

---

## 4. Toast

Component set `Mobile / Toast` (`4127:859`). Variants: `Tone = Success | Error | Info`.

Description, quoted: "Surface matched to system translucent background and control fill. No added elevation shadow."

| Property | Value |
|---|---|
| Width | hugs content (Success 199, Error 245, Info 227 for the sample strings) |
| Height | min 48 (RAW); single line gives 48 |
| Padding | left/right 16 (Spacing/16 Standard), top/bottom 12 (Spacing/12 Regular) |
| Gap | 8 (Spacing/08 Small) |
| Radius | 9999 (Corner Radius/Full Buttons and Pills) |
| Fill (two layers, bottom to top) | Fills/Control Background `#00000014` / `#FFFFFF14`, then Overlays/Popup Surface `#FFFFFFA3` / `#202020A3` |
| Effect | Backdrop Blur/base (16) |
| Shadow / border | none |
| Indicator | 6 × 6 ellipse (RAW size), vertically centered, left |
| Message | Body/16 Regular 24, Labels/Primary, single line (`white-space: nowrap`) |

| Tone | Indicator fill | Sample message |
|---|---|---|
| Success | Accents/Green `#64CE74` | "Connection refreshed" |
| Error | Accents/Red `#F14E42` | "Connection failed. Try again." |
| Info | Accents/Brand `#FF5A1F` | "Your changes are syncing." |

No action button, close button, icon variant, duration or position is specified. Dark swaps only the surface, fill and label variables; the indicator colors are the same in both modes.

---

## 5. Bottom Sheet (also covers action sheets)

Component set `Mobile / Bottom Sheet` (`4127:869`). Variants: `Type = Selection | Actions`.

Description, quoted: "Selection: Settings/Sheet 1615:2133, Backdrop Blur/lg. Actions: chat attachment menu 1725:2101, Glass/04 Soft. Uses system translucent surface variables no added shadows."

### Shared container

| Property | Value |
|---|---|
| Width | 380 (RAW) |
| Height | hugs content (Selection 355, Actions 280) |
| Padding | 16 on all sides (Spacing/16 Standard) |
| Gap | 16 (Spacing/16 Standard) |
| Radius | 40 on **all four corners** (Corner Radius/40 Sheets). The sheet is drawn as a floating card, not attached to the screen edge |
| Fill (bottom to top) | Fills/Control Background, then Overlays/Popup Surface |
| Effect | Selection: Backdrop Blur/lg (32). Actions: Glass/Soft |
| Title | Hanken Grotesk/Label/16 Tall, Labels/Primary, centered, full width. Selection: "Main assistant"; Actions: "Add to your message" |
| Grabber / handle | none |
| Cancel button | full width × 40 (Button Height/40 Default), padding left/right 12, radius 9999, Fills/Control Background; label "Cancel", Hanken Grotesk/Label/16 Tall, Labels/Primary |
| Shadow / border | none |

### Type=Selection: Settings Group (`4246:738`) with Settings Rows

Settings Group description, quoted: "Add remove or reorder Settings Row components inside the Rows slot. The group grows with its content. Use Divider components between rows."

| Element | Value |
|---|---|
| Settings Group | full width (348), padding 0, effect Backdrop Blur/lg |
| Rows slot | fill Fills/Tag Background `#0000000A` / `#FFFFFF0A`, radius 24 (Corner Radius/24 Cards and Menus), padding left/right 12, top/bottom 0, gap 0 |
| Settings Row | width 324, min height 56 (RAW), padding top/bottom 16, left/right 0, gap 12 |
| Row label | Body/16 Regular 24, Labels/Primary ("GPT-6.1 Terra", "GPT-6.1 Sol", "GPT-6 Luna", "Follow system") |
| Trailing | min height 24, gap 4. The selected row shows a 24 × 24 Check icon (Icons/Primary); unselected rows have an empty 24 × 24 trailing box |
| Divider (`Mobile / Divider`) | 1 px, Separators/Default, width 324, which is the row width. It sits inside the 12 px horizontal padding, so it is inset 12 from the group edge. Placed between rows only |

Settings Row description, quoted: "16px text / 24px line height; vertical padding 16; row gap 12; value-to-icon gap 4. Navigation and external icons 18px; select and secret icons 24px. Optional note wraps and grows the row. Default and Disabled states retained."

### Type=Actions (action sheet)

| Element | Value |
|---|---|
| Content | vertical, gap 4, padding 0 |
| Menu Item (`4126:323`) | full width, min height 48 (RAW), padding left/right 8, top/bottom 12, gap 8, radius 16 (Corner Radius/16 Compact Cards), no fill in Default |
| Icon | 18 × 18 (fixed min/max 18). Glyph fill is Icon Context `Foreground` (Default mode → Icons/Primary) |
| Label | Body/16 Regular 24, Labels/Primary ("Take a photo", "Choose photos", "Attach a file") |

Menu Item description, quoted: "Drawer navigation item with Default, Selected, Pressed and Disabled states. Use Popup Menu Item for destructive contextual actions. Icon slot: 18px." Only Default is shown on this frame.

Light vs Dark: variables swap only.

---

## 6. Dialog (also covers alerts)

Component set `Mobile / Dialog` (`4127:943`). Properties: `Type = Confirm | Input | Destructive`, `State = Default | Busy`, `Surface = Flat | Glass`. The set has 12 variants; the frame shows Confirm and Input with Surface=Flat, and Destructive with Surface=Glass.

Description, quoted: "Flat: Settings/Dialog 1615:2099. Glass: chat delete dialog 1725:4184 mapped to Glass/02 Light. Both use system translucent layers with no elevation shadow."

### Container

| Property | Value |
|---|---|
| Width | 332 (RAW) |
| Height | hugs content (Confirm and Destructive 152, Input 184) |
| Padding | 16 on all sides; gap 16 |
| Radius | 40 (Corner Radius/40 Sheets) |
| Fill (bottom to top) | Fills/Control Background, then Overlays/Popup Surface |
| Effect | Surface=Flat: none. Surface=Glass: Glass/Light |
| Shadow / border | none |
| Title | Hanken Grotesk/Label/16 Tall, Labels/Primary, centered |
| Message | Body/16 Regular 24, Labels/Secondary, left-aligned. Hidden in Type=Input |
| Button row | horizontal, gap 8, padding 0. Two buttons share the width equally (`flex: 1`), each 40 high (Button Height/40 Default), padding left/right 12, gap 4, radius 9999; label Hanken Grotesk/Label/16 Tall |

### Buttons per variant

| Variant | Left (Cancel) | Right |
|---|---|---|
| Confirm / Default | fill Fills/Control Background, label Labels/Primary | "Confirm": fill Actions/Primary/Background `#1B1B1B` / `#E3E3E3`, label Labels/On Primary `#FFFFFF` / `#1B1B1B` |
| Confirm / Busy | same | "Saving...", disabled button: fill Fills/Tag Background `#0000000A` / `#FFFFFF0A`, label Labels/Placeholder `#0000005C` / `#FFFFFF5C` |
| Input / Default | same | "Confirm", same as Confirm / Default |
| Input / Busy | same | "Saving...", disabled, same as Confirm / Busy |
| Destructive / Default | same | "Delete": fill Actions/Destructive/Background `#F14E42`, label Labels/On Destructive `#FFFFFF` / **`#1B1B1B`** |
| Destructive / Busy | same | "Saving...": the same destructive button at **layer opacity 0.40** (RAW) |

In Busy, the Cancel button stays enabled. There is no spinner or progress indicator; the busy state is shown only by the label text and the disabled styling.

### Type=Input body ("Dialog Body")

| Element | Value |
|---|---|
| Dialog Body | vertical, gap 24 (Spacing/24 Section) between the text field and the button row |
| Text field (`Mobile / Text Field`, borderless) | full width × 48, padding left/right 16, top/bottom 12, gap 8, radius 9999, fill Fills/Control Background; value "Alex" in Body/16 Regular 24, Labels/Primary |

Text Field description, quoted: "Borderless fields. … Error uses helper text rather than an added outline."

### Scrim behind dialogs and sheets

The frames never show a dialog or sheet composed over a scrim. Use `Mobile / Scrim` (section 7) behind both. This pairing is inferred; the file does not state it.

Light vs Dark: variables swap only. In Dark, the Confirm button turns light (`#E3E3E3`) with dark text, and the Delete label turns dark (`#1B1B1B`) on red.

---

## 7. Scrim

Component set `Mobile / Scrim` (`4127:1007`). Single variant: `Style=Default`.

Description, quoted: "Overlay scrim. Stretch to cover the viewport uses Overlays/Scrim variable."

| Property | Value |
|---|---|
| Size | stretches to cover the viewport (specimen 380 × 160) |
| Fill | Overlays/Scrim `#0000007A` in both modes |
| Effect | Backdrop Blur/sm (8) |
| Radius | 0 |

Overlays/Scrim Subtle (`#0000003D`) exists, but no variant uses it.

---

## 8. Voice Curved Actions

Component set `Mobile / Voice Curved Actions` (`4138:694`). Properties: `State = Default | Touch | Long press`, `Selection = None | Cancel | Keep talking` (Cancel and Keep talking exist only with Long press), `Theme = Light | Dark`. Theme is a variant property, not a variable mode: Dark variants are separate components that also set `Color = Dark Mode`.

Text on the frame and components, quoted:

- Frame description: "Default, touch and long press. Cancel and Keep talking are selections within the long press state."
- Default and Touch variants: "Voice interaction phase based on source design. Default precedes touch. Long press reveals curved actions."
- Long press variants: "Curved voice follow-up actions source geometry and editable text paths."
- Set description: "Usage — Glow and masks: Preserve source artwork rather than replacing it with generic surface colors. Light and Dark share the same glass arc geometry and glow shape/size; only the theme glow palette changes."

Every instance is 412 wide, sits at the bottom edge of the screen, and clips to radius 48 (Corner Radius/48 Phone Frame), which matches the device corners.

### State=Default (412 × 118)

| Element | Value |
|---|---|
| Progressive backdrop | frame 412 × 158 at (0, 0), taller than the clip. Fill is a RAW linear gradient: Light `#E3E3E3` at alpha 0 → `#E3E3E3` at 1.0, Dark `#1B1B1B` at 0 → `#1B1B1B`; paint opacity 0.9; runs top to bottom. Effect Voice/Progressive Backdrop |
| Refractive surface | ellipse 480 × 157 at (-34, 48). Fill is a RAW linear gradient (`#E3E3E3A3` → `#FFFFFFCC` → `#FFFFFF`) at paint opacity 0.04. Effect Voice/Source Glass Refraction (glass plus a 32 px shadow `#00000014`). Its top edge draws the thin bright arc |

### State=Touch (412 × 158)

| Element | Value |
|---|---|
| Container fill/effect | same RAW bottom-fade gradient (opacity 0.9) plus Voice/Source Progressive Backdrop |
| Masked voice glow | 412 × 158 frame. "Glow mask" ellipse 480 × 157 at (-31, 48) masks four glow vectors, each with Voice/Glow Blur (layer blur 58) |
| Glow vectors (Light) | Vector 4 `#FBFF00` (plus-lighter), Vector 5 `#FF0000` (plus-lighter), Vector 3 `#5ED100` (normal blend), Vector 2 `#002FFF` (plus-lighter). Bound to hidden `.Voice/Glow Vector *` variables, which are not published |
| Glow vectors (Dark) | RAW gradients: Vector 4 `#FBFF2A` → `#A8FF61`; Vector 5 `#E94E17` → `#FF6163`; Vector 3 `#A8FF61` → `#61C8FF`; Vector 2 `#619DFF` → `#3300FF` → `#FF6163`. Same blend modes |
| Glow geometry | Vector 4 130.8 × 188.4 at (146.8, 87); Vector 5 400.2 × 74.8 (flipped) at (6, 160.4); Vector 3 201 × 97 at (127.2, 139.9); Vector 2 326.9 × 154.8 (flipped) at (41.4, 92.1) |
| Refractive surface | ellipse 412 × 157 at (0, 48), Voice/Source Glass Refraction |
| Touch hint | "Double tap to type or hold to talk", Hanken Grotesk/Body/14 Compact, centered, width 348, top 80. Labels/Quaternary `#0000007A` / `#FFFFFF7A`; effect Voice/Hint Highlight |

### State=Long press (412 × 269), Selection = None | Cancel | Keep talking

| Element | Value |
|---|---|
| Glow group "Frame 3" | 482 × 320 at (-35, 57), clips content. Same four glow vectors (layer blur 58, same palettes as Touch, no mask) plus the "Live refractive glass" ellipse 538 × 259 at (-28, 51) inside the group: RAW gradient at opacity 0.04, effect Glass/Clear |
| Left arc "Left arc 64px / gap 16px" | vector path 232.7 × 82.6 at (-66.7, 61.3); stroke 64, centered. Round-ended curved band; effect Backdrop Blur/lg |
| Right arc | 232.7 × 82.6 at (246, 61.3). Same stroke, effect and blur. The arcs are mirror images with a 16 px gap between them at the center (per the layer name) |
| Arc labels | text-on-path "Cancel" (left) and "Keep talking" (right). **Hanken Grotesk Medium 18, letter spacing 0, no text style (RAW).** Path box offset 6 px below the arc box (y 67.3) |

| Element | Unselected (both themes) | Selected, Light | Selected, Dark |
|---|---|---|---|
| Arc stroke | `#FFFFFF7A` (RAW, same in Dark) | Labels/Solid `#1B1B1B` | Labels/Solid `#E3E3E3` |
| Arc label | `#000000A3` (RAW, same in Dark) | Backgrounds/Primary `#FFFFFF` | Backgrounds/Primary `#1B1B1B` |

`Selection=Cancel` selects the left arc; `Selection=Keep talking` selects the right arc. The other arc stays unselected.

Long press has no bottom-fade gradient and no touch hint.

### Light vs Dark

The Dark variants are separate components with the same geometry and effects. These values change:

- the backdrop gradient color (`#E3E3E3` → `#1B1B1B`);
- the glow palette (solid colors → gradients, listed above);
- the selected arc and label variables (above);
- the Touch hint mode value.

The unselected arcs and labels use the same RAW values in both themes.

### Motion and interaction (from text only)

The phases run Default → Touch (finger down) → Long press, which reveals the two curved actions. While long-pressing, the user selects one of the two arcs (Cancel or Keep talking). The touch hint describes the gestures: double tap to type, hold to talk. No durations, easing or transitions are defined.

---

## 9. Dynamic Island

Component set `Mobile / Dynamic Island` (`54696:5579`).

Frame description, quoted: "Live activity states with editable Body, Actions, Input and Content slots."

Set description, quoted: "Compact and expanded Dynamic Island presentations with editable slots. Each source-backed state has a direct UI link in its description; extra compact/default states are library extensions. Recommendation image restoration remains blocked by empty asset download responses."

Properties:

- `State` = Scanning, Compact, Listening, Daily briefing, Assistant ready, Saved confirmation, Scan results, Order count, Onboarding, Welcome, Name input, Recommendations, Name filled
- slots: `Body`, `Actions`, `Input`, `Content`
- text properties: "Scanning menu...", "My order: 1", "Little Fern", "$42/person", the description text

**Theme:** every variant forces `Color = Dark Mode`, so the island renders dark in both system themes. No light variant or light frame exists.

### Shared pieces

| Piece | Value |
|---|---|
| Eyes | two 6 × 12 pills, gap 4, radius 9999, fill Dynamic Island/Foreground `#FFFFFF`; group 16 × 12 |
| Camera Cutout | 24 × 24 vector, fill Fills/Control Background (Dark `#FFFFFF14`) |
| Metaball shapes | "MetaballShape1" 16.07 × 21.33 vectors, fill Dynamic Island/Surface `#000000`. The second one is mirrored. They bridge the black pills to the camera cutout so the parts read as one liquid shape |
| Expand and Collapse icon | 20 × 20 inside a 32 × 32 box (padding 8 or 6). Glyph fill bound to a variable named `Foreground`, which resolves to `#E3E3E3` here. Component description: "Mobile corner icon. Type=Collapse or Expand 24×24, 2px stroke. Dark, Light and Brand colors." |
| Action chip (Mobile Button) | height 40 (Button Height/40 Default), padding left/right 12, gap 4, radius 9999, width hugs the label, fill Fills/Control Background `#FFFFFF14`; label Hanken Grotesk/Label/16 Tall, Labels/Primary `#FFFFFFEB` |

### Compact presentations (height 32 = `Compact Height`; no glass effect)

| State | Size | Layout | Contents |
|---|---|---|---|
| Compact | 120 × 32 | horizontal; padding left 12 (Spacing/12 Regular), right 48 (Spacing/48 Spacious), top/bottom 0; gap 20 (Spacing/20 Relaxed); radius 9999; clips | fill Backgrounds/Translucent/Primary `#1B1B1BA3`; Eyes, then Camera Cutout |
| Scanning | 176 × 32 (hugs) | horizontal; padding 0; gap 8; radius 9999 | same fill. Left: a 32 × 32 black circle (Surface) holding the **Loading** indicator. Then Camera Cutout 24. Right: a black pill, height 32, padding left/right 8, top/bottom 6, text "Scanning menu..." in Hanken Grotesk/Caption/12 Compact, Labels/Primary. Metaballs at x 28 and x 60 (y 5.5) |
| Order count | 149 × 32 | as Scanning | Left: a 32 × 32 black circle with Eyes scaled to 12.8 × 9.6 (pills 4.8 × 9.6). Camera Cutout. Right pill "My order: 1". Metaballs at x 27 and x 59 |

The **Loading indicator** (the only progress or loading indicator on these frames) is a 16 × 16 box with fill Dynamic Island/Surface subtle `#0000000A`. It holds a 3 × 3 grid of 4 × 4 round dots on a 6 px pitch:

| | column 1 (x 0) | column 2 (x 6) | column 3 (x 12) |
|---|---|---|---|
| row 1 (y 0) | Labels/Primary | Labels/Quaternary | Foreground muted `#FFFFFF3D` |
| row 2 (y 6) | Labels/Primary | Labels/Secondary | Labels/Tertiary |
| row 3 (y 12) | Labels/Primary | Labels/Quaternary | Foreground muted |

No animation is defined; the opacity gradient across the grid suggests a sweeping animation.

### Expanded presentations

Shared container, all expanded states:

| Property | Value |
|---|---|
| Width | 396 (Dynamic Island/Expanded Width) |
| Height | hugs content |
| Padding | 16 on all sides; gap 16 |
| Radius | 40 (Corner Radius/40 Sheets); clips content |
| Layout | vertical |
| Fill | component: Backgrounds/Translucent/Primary `#1B1B1BA3`. **Every instance on the frame overrides this to Dynamic Island/Surface `#000000`** (opaque) |
| Effect | Glass/Dynamic Island |
| Header block | vertical, gap 4 |
| Header row | height 32; space-between. Eyes box 32 × 32 on the left (padding 8, gap 8; padding 0 in Listening). Optional Expand and Collapse box 32 × 32 on the right |
| Body slot | Hanken Grotesk/Body/18 Tall, Labels/Secondary `#FFFFFFCC`, full width 364, wraps |

**Actions slot, scrolling form** (Listening, Assistant ready, Daily briefing, Scan results, Saved confirmation):

- The row is 380 wide, wider than the 364 content area, so the chips run past the right padding to the island edge and get clipped there.
- Chips hug their labels, gap 8.
- A "Live edge refraction" element (16 × 50, at the right edge, centered vertically, 5 px overflow above and below) uses Dynamic Island/Pill Edge Refraction. Its shader is "Taku · Edge Refraction", which stretches the image vertically and separates RGB toward the right edge.
- Read this as a horizontally scrolling chip row with a refractive fade at the right edge.

**Actions slot, two-button form** (Onboarding, Name input, Name filled): the row is 364 wide, holding two 178-wide buttons with gap 8. The edge refraction element is hidden.

| State | Size | Header extras | Body | Input / Content | Actions |
|---|---|---|---|---|---|
| Listening | 396 × 152 | Expand icon | "Taku is listening, how can I help you?" | — | chips: "Create a fitness plan" (169), "Draw a painting" (134), "Make a study" (119); scrolling + edge refraction |
| Assistant ready | 396 × 152 | Expand icon | "Taku is here, how can I help you?" | — | same chips |
| Daily briefing | 396 × 180 | — | "Morning, Dekid. Your day is ready. Here’s what needs your attention." (2 lines) | — | "Catch me up" (114), "Prep my meeting" (142), "Plan my commute" (150) |
| Scan results | 396 × 152 | — | "I’ve highlighted 3 dishes to explore." | — | "Compare picks" (131), "Lighter options" (129), "Set preferences" (136) |
| Saved confirmation | 396 × 152 | — | "Saved to your Inspiration panel" | — | "Go to panel" (107), "Add a note" (101), "Remix" (67) |
| Welcome | 396 × 180 | — | "Hi, I’m Taku, your AI agent. I can answer questions, help you plan, and get things done." | — | one full-width (364) button "Set up Taku": fill Actions/Attention/Background `#FF5A1F`, label Labels/On Attention `#1B1B1B`, Hanken Grotesk/Label/16 Tall |
| Onboarding | 396 × 208 | — | "You’re all set, Dekidiscool." + line break + "Touch and hold any card to pin it, remove it, or ask Taku." | — | two 178 × 40 frames with padding top/bottom 8, left/right 12. These are raw frames, not Mobile Button instances. Label style Hanken Grotesk/Label/16 (line height 1.4). "I’ll explore": Fills/Control Background, Labels/Primary. "Let’s do something": fill Dynamic Island/Foreground `#FFFFFF`, label Labels/On Primary `#1B1B1B` |
| Name input | 396 × 216 | — | "What should I call you?". **Uses Hanken Grotesk/Body/18 (line height 1.4)**, not Body/18 Tall | Input slot: text field 364 × 48, padding left/right 16, top/bottom 12, radius 9999, fill Fills/Control Background; placeholder "Your name..." in Body/16 Regular 24, Labels/Placeholder `#FFFFFF5C` | "Skip for now" (Control Background); "Continue" disabled: Fills/Tag Background `#FFFFFF0A`, label Labels/Placeholder |
| Name filled | 396 × 216 | — | "What should I call you?" (Body/18 Tall) | same field; value "Dekidiscool" in Labels/Primary | "Skip for now"; "Continue" enabled: Actions/Primary/Background `#E3E3E3`, label Labels/On Primary `#1B1B1B` |
| Recommendations | 396 × 399 | Expand icon | "3 places for your group". **Labels/Primary**, not Secondary | Content slot (below) | inside the content; then page dots |

Recommendations state description, quoted: "Incomplete: five source image fills could not be transferred because the asset download returned empty data. **Do not treat this variant as visually approved.**"

Recommendations content slot:

| Element | Value |
|---|---|
| Content slot | full width (364), fill Fills/Control Background `#FFFFFF14`, radius 16 (Corner Radius/16 Compact Cards), padding 8, gap 12, vertical |
| Tag row ("wrap") | space-between. Tags have gap 4. Each Tag: padding left/right 4, top/bottom 2 (Spacing/02 Extra Tight), gap 4, radius 9999, fill Fills/Control Background, text Hanken Grotesk/Caption/12 Compact in Labels/Primary. The first tag has a 12 × 12 filled star icon ("4.9"); then "Vegetarian", "Seats 4". At the right: an empty 16 × 16 round frame, whose purpose is unknown |
| Text block | padding 4, gap 8. Title row (340 wide, space-between): "Little Fern" in Space Grotesk/Title/20 Compact, Labels/Primary; "$42/person" in the same style, Labels/Tertiary. Description: Hanken Grotesk/Caption/12 Compact, Labels/Secondary |
| Image row | four 84 × 84 tiles, gap 4, radius 8 (Corner Radius/08 Small Elements). Images are missing (empty) |
| Button row | gap 8. "Dismiss" 170 × 40 (Control Background); "Insert into chat" 170 × 40 (Actions/Primary/Background `#E3E3E3` + Labels/On Primary) |
| Page dots | row 34 × 6, gap 8, centered below the content. Dots 6 × 6, radius 9999. Active: Dynamic Island/Foreground `#FFFFFF`; inactive: Fills/Control Background |

### Motion hints

None are defined. These cues are visible on the frame:

- the metaball connectors (the compact island morphs like liquid between the pill, the camera and the label);
- the Expand and Collapse icon (expanded ↔ compact);
- the horizontally clipped chip row with edge refraction (horizontal scroll);
- the page dots (Recommendations pages horizontally);
- the dot-grid Loading indicator.

---

## Components not present on these frames

- Banners
- Snackbars with actions
- Determinate progress bars
- Spinners
- A separate action-sheet component (the Bottom Sheet `Type=Actions` covers it)
- An alert distinct from `Mobile / Dialog`
- Pressed, hover, focused or disabled states for Popup Menu Item, Plugin Picker Item and the island chips

## Notes (ambiguities and flags)

1. **Popup surface variable.** The surface of every overlay (popup, picker, toast, sheet, dialog) binds `Overlays/Popup Surface` (`--popup-surface`, Light `#FFFFFFA3`, Dark `#202020A3`). This variable is not in the brief's list. The toast, sheet and dialog descriptions say "system translucent background", but the bound variable is Overlays/Popup Surface, not Backgrounds/Translucent/*. Toast, sheet and dialog stack Fills/Control Background under it; the popup and picker do not.
2. **Variables reported by code syntax.** Figma's MCP reports some variables by their code syntax. They map as follows: `--labels-destructive` = Labels/Destructive; `--icons-primary` = Icons/Primary; `--icons-destructive` = Icons/Destructive; `--labels-on-primary` = Labels/On Primary; `--labels-on-destructive` = Labels/On Destructive; `--labels-on-attention` = Labels/On Attention; `--radius-sheet` = Corner Radius/40 Sheets; `--island-surface-subtle` = Dynamic Island/Surface subtle; `--island-foreground-muted` = Dynamic Island/Foreground muted. Buttons bind `Labels/On *`, which alias `Actions/*/Foreground`, not the `Actions/*/Foreground` variables directly.
3. **Dark destructive label.** In Dark, Labels/On Destructive is `#1B1B1B` (dark text on the red button). This was verified in the rendered output. It differs from Light (`#FFFFFF`).
4. **Wrong dialog text in the Destructive specimens.** The Destructive specimens show "Confirm changes" / "Review your changes before continuing.", although the instances carry "Delete this panel?" / "This panel will be removed from your workspace." The text overrides do not reach the Destructive variants. Treat the title and message as content, not fixed copy.
5. **Busy states are inconsistent.** Confirm/Input Busy swap to a disabled button (Fills/Tag Background + Labels/Placeholder). Destructive Busy keeps the red button at 40 % layer opacity (RAW). Neither shows a spinner, and no busy timing is given.
6. **Dialog variants not shown on the frame.** The Dialog set also contains Confirm/Input with Surface=Glass and Destructive with Surface=Flat. They have the same structure; only the Glass/Light effect differs.
7. **Glass.** Popup Menu, Picker, Sheet (Actions), Dialog (Glass) and the expanded island use GLASS effects (frost, refraction, dispersion, light angle). React Native and Android have no direct equivalent. The visible light edge on these surfaces comes from the glass effect, not a stroke. The shared liquid glass renderer reproduces the effect (README, "Liquid glass"). Its edge light and rim follow the GLASS light; their widths were matched by eye. These surfaces sit in their own window (dialog, sheet, popup), so their frost comes from the window.
8. **Remote styles.** `Glass/Dynamic Island` and `Dynamic Island/Pill Edge Refraction` are remote library styles. Their values were read from the nodes. The edge refraction uses a custom WebGPU shader ("Taku · Edge Refraction", dispersion 0.4, flare 0.25), which needs a native reimplementation or a fallback such as a fade.
9. **Island surface override.** The expanded island components are filled with Backgrounds/Translucent/Primary `#1B1B1BA3`, but every instance on the frame overrides the fill to opaque Dynamic Island/Surface `#000000`. The compact instances keep the translucent fill. The file does not say which fill is intended; the frame shows black.
10. **Island text style inconsistencies.** Name input uses Hanken Grotesk/Body/18 (line height 1.4), while Name filled uses Body/18 Tall for the same string. Onboarding buttons use Hanken Grotesk/Label/16 and raw frames, not Mobile Button with Label/16 Tall. The Recommendations body uses Labels/Primary; all other bodies use Labels/Secondary. The eyes box has padding 0 in Listening and padding 8 elsewhere (same 32 × 32 box).
11. **Expand and Collapse glyph color.** The glyph binds a variable named `Foreground` that resolves to `#E3E3E3`. Three `Foreground` variables exist: Icon Context/Foreground, Dynamic Island/Foreground `#FFFFFF`, and the icon's own. The binding probably targets the icon's internal Dark color set, but this could not be confirmed.
12. **Unbound (RAW) values.** These need tokens or must be hard-coded:
    - popup width 182, item min height 40, icon size 18;
    - picker width 380, max height 240, list max height 192, hint row height 36, item height 40; the picker item label's font size is bound only through the style;
    - toast min height 48, indicator 6;
    - sheet width 380; settings row min height 56; menu item min height 48;
    - dialog width 332; destructive busy opacity 0.40;
    - all voice glow colors, gradients and blend modes; unselected arc `#FFFFFF7A`; unselected arc label `#000000A3` (the same in Dark); arc label font Hanken Grotesk Medium 18 with no text style; arc geometry; the 0.9 and 0.04 gradient opacities;
    - island eye sizes, metaball sizes, chip widths, the live edge refraction size (16 × 50) and its transparent fill `#FFFFFF00`.
13. **Hidden `.Voice/*` variables.** The light glow colors bind hidden variables (`.Voice/Glow Vector 2/3/4/5`, `.Voice/Bottom Fade`, `.Voice/Bottom Fade Dark`, `.Voice/Dark Spectrum/*`, `.Voice/Source Refractive Glass`). Most report empty values because they are gradient or hidden variables. The dark glows are raw gradients.
14. **Hit targets.** Popup items are 44 high, picker items 40, island chips and dialog/sheet buttons 40, text fields 48. The design states no minimum hit target. Android's 48 dp guideline would need extra touch padding without changing the visuals.
15. **Bottom sheet shape.** All four corners have radius 40, and the specimen floats as a card without a grabber. The frame does not show docking to the bottom edge, safe-area insets, or drag-to-dismiss.
16. **Scrim pairing.** Scrim usage with dialogs and sheets is not shown. Overlays/Scrim (+ Backdrop Blur/sm) is the only scrim component; Overlays/Scrim Subtle is unused.
17. **Toast details missing.** No placement, auto-dismiss duration, stacking or action is specified.
18. **Plugin picker gaps.** It is unclear whether the search hint row is an editable input (no field styling: no fill, no cursor) or a static hint above the list. The Dark specimen's duplicated Gmail row looks like an authoring artifact.
19. **Icon sizes.** Popup and picker icons are 24 px components rendered in 18 px slots. The Check icon in the selection sheet is 24 px.
20. **Missing images.** The Recommendations images are missing and that state is marked as not visually approved.
21. **No motion data.** No prototype reactions or keyframe animations exist on any of the 10 frames. The only motion guidance is the voice phase text in section 8.
22. **Header letter spacing.** The documentation-header style Space Grotesk/Emphasis/48 reports letter spacing -2 on most frames but 0 on the Dynamic Island frame. This affects frame chrome only, not components.
