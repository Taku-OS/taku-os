# Controls & Navigation — component spec

Source: Figma "Taku Mobile Design System 2026", file `QTAdyYw1weemFA7poVerNY`.
Frames: Buttons Light `4090:239`, Buttons Dark `4090:291`, Floating Controls Light `4137:855`,
Floating Controls Dark `4137:864`, Inputs & Controls `4126:110` (Light + Dark specimens side by side),
Navigation `4126:374` (Light + Dark specimens side by side).

Extracted with the Figma MCP tools (`get_metadata`, `get_design_context`, `get_variable_defs`).
Values are in dp/px (1:1). Colors are written as `Variable/Name` followed by the resolved
value, as `light / dark`. Alpha hex is `#RRGGBBAA`.

Conventions used in this document:

- **(raw)** marks a value that is NOT bound to a variable in Figma (hard-coded on the layer).
- `icons/*` and `labels/destructive` and `popup-surface` are reported by Figma only through
  their code-syntax name (`var(--icons-primary)` etc.), not their collection path. They are
  written here as `--icons-primary` etc. See Notes.
- Letter spacing in text styles is stored in **percent** (`-1` = -1 % of font size), as proven by
  the generated values (-1 % × 16 = -0.16 px). See Notes for the one exception.

---

## 0. Shared tokens referenced by these components

### Color variables (resolved light / dark)

| Variable | Light | Dark |
|---|---|---|
| Labels/Solid | `#1B1B1B` | `#E3E3E3` |
| Labels/Primary | `#000000EB` | `#FFFFFFEB` |
| Labels/Secondary | `#000000CC` | `#FFFFFFCC` |
| Labels/Placeholder | `#0000005C` | `#FFFFFF5C` |
| `--labels-destructive` (code syntax only) | `#F14E42` | `#F14E42` |
| `--icons-primary` | `#000000EB` | `#FFFFFFEB` |
| `--icons-placeholder` | `#0000005C` | `#FFFFFF5C` |
| `--icons-on-primary` | `#FFFFFF` | `#1B1B1B` |
| `--icons-on-attention` | `#1B1B1B` | `#1B1B1B` |
| Foreground (icon-context variable, see Notes) | `#000000EB` | `#FFFFFFEB` |
| Backgrounds/Canvas | `#E3E3E3` | `#121212` |
| Backgrounds/Primary | `#FFFFFF` | `#1B1B1B` |
| Backgrounds/Translucent/Primary | `#FFFFFFEB` | (never resolved in dark on these frames, see Floating Control) |
| `--popup-surface` (code syntax only) | `#FFFFFFA3` | `#202020A3` |
| Separators/Default | `#00000014` | `#FFFFFF14` |
| Fills/Control Background | `#00000014` | `#FFFFFF14` |
| Fills/Tag Background | `#0000000A` | `#FFFFFF0A` |
| Accents/Brand | `#FF5A1F` | `#FF5A1F` |
| Actions/Primary/Background | `#1B1B1B` | `#E3E3E3` |
| Actions/Primary/Foreground | `#FFFFFF` | `#1B1B1B` |
| Actions/Attention/Background | `#FF5A1F` | `#FF5A1F` |
| Actions/Attention/Foreground | `#1B1B1B` | `#1B1B1B` |

### Dimension variables

| Variable | Value |
|---|---|
| Spacing/04 Tight | 4 |
| Spacing/08 Small | 8 |
| Spacing/10 Intermediate | 10 |
| Spacing/12 Regular | 12 |
| Spacing/16 Standard | 16 |
| Spacing/24 Section | 24 (doc frames only) |
| Button Height/32 Compact | 32 |
| Button Height/40 Default | 40 |
| Button Height/48 Comfortable | 48 |
| Corner Radius/Full Buttons and Pills | 9999 (fully rounded) |
| Corner Radius/16 Compact Cards | 16 |

### Text styles used by components

| Style | Family / weight | Size var | Line height | Letter spacing |
|---|---|---|---|---|
| Hanken Grotesk/Label/14 | Hanken Grotesk Medium 500 | Font Size/14 Label = 14 | 1.4 (19.6) | 0 |
| Hanken Grotesk/Label/16 Tall | Hanken Grotesk Medium 500 | Font Size/16 Body = 16 | 1.5 (24) | -1 % (-0.16) |
| Hanken Grotesk/Label/18 Tall | Hanken Grotesk Medium 500 | Font Size/18 Lead = 18 | 1.55 (27.9) | -1 % (-0.18) |
| Body/16 Regular 24 | Hanken Grotesk Regular 400 | Font Size/16 Body = 16 | 24 px (absolute) | -1 % (-0.16) |
| Hanken Grotesk/Caption/12 Compact | Hanken Grotesk Regular 400 | Font Size/12 Caption = 12 | 1.3 (15.6) | -1 % (-0.12) |

### Effects used by components

| Effect style | Type | Radius | Used by |
|---|---|---|---|
| Glass/Soft | GLASS | 24 | Floating Control (Glass); Header side controls |
| Glass/Compact Surfaces | GLASS | 8 | Search (Floating Input) |
| Backdrop Blur/lg | BACKGROUND_BLUR | 32 (CSS `backdrop-filter: blur(16px)`) | Floating Control (Solid) |
| Navigation/Top backdrop fade | BACKGROUND_BLUR | 0 | Header container |

No drop shadows (`Shadow/*`) are applied to any component on these frames.

---

## 1. Mobile Button (text button)

Component set `Mobile Button` (`4090:143`). Frame heading "BUTTONS — Actions with consistent
sizes and states."

Purpose: primary text actions. Properties: `hierarchy` = Attention | Primary | Secondary |
Tertiary; `size` = 32 | 40 | 48; `state` = Default | Pressed | Disabled; `icons` = off | on;
`iconPosition` = Left | Right; `label` (text); `icon` (instance swap, default glyph `Arrow`).

### Usage guidance (component description)

> Icon colors: Set Icon Context on the button container. Default follows semantic label color;
> Primary Action follows the primary foreground; Attention Action uses a dark foreground in both
> themes. Swapped monochrome icons inherit this mode. Do not override glyph fills in individual
> instances.

Frame captions per size: "Icon 14px Text 14px Gap 4px" (32), "Icon 16px Text 16px Gap 4px" (40),
"Icon 18px Text 16px Gap 4px" (48). Columns: Icons Off / Icon Left / Icon Right × Default /
Pressed / Disabled. Rows: Attention, Primary, Secondary, Tertiary.

### Geometry

| Property | 32 | 40 | 48 |
|---|---|---|---|
| Height | Button Height/32 Compact = 32 | Button Height/40 Default = 40 | Button Height/48 Comfortable = 48 |
| Padding left / right | Spacing/12 Regular = 12 | 12 | 12 |
| Padding top / bottom | 0 (height fixed, content centered) | 0 | 0 |
| Gap icon ↔ label | Spacing/04 Tight = 4 | 4 | 4 |
| Corner radius | Corner Radius/Full Buttons and Pills = 9999 | same | same |
| Border | none | none | none |
| Icon size | 14 × 14 (raw) | 16 × 16 (raw) | 18 × 18 (raw) |
| Label style | Hanken Grotesk/Label/14 | Hanken Grotesk/Label/16 Tall | Hanken Grotesk/Label/16 Tall |
| Width | fixed: 180 in component (raw), 144 on all specimens (raw); content centered (`justify-center`) | same | same |
| Min width | not defined | — | — |
| Hit target | not defined (= visual bounds) | — | — |
| Layout | horizontal row, items centered, main axis centered; icon before label (Left) or after label (Right) | | |

### Colors per hierarchy and state

Pressed = same fills as Default with **layer opacity 80 % (raw)** applied to the whole button.
Disabled = hierarchy-independent neutral fill (except Tertiary, which stays transparent).

| Hierarchy | State | Container fill | Label color | Icon color |
|---|---|---|---|---|
| Attention | Default | Actions/Attention/Background `#FF5A1F` / `#FF5A1F` | Actions/Attention/Foreground `#1B1B1B` / `#1B1B1B` | `--icons-on-attention` `#1B1B1B` / `#1B1B1B` |
| Attention | Pressed | same as Default, opacity 0.8 | same | same |
| Attention | Disabled | Fills/Tag Background `#0000000A` / `#FFFFFF0A` | Labels/Placeholder `#0000005C` / `#FFFFFF5C` | `--icons-placeholder` `#0000005C` / `#FFFFFF5C` |
| Primary | Default | Actions/Primary/Background `#1B1B1B` / `#E3E3E3` | **Backgrounds/Primary** `#FFFFFF` / `#1B1B1B` | `--icons-on-primary` `#FFFFFF` / `#1B1B1B` |
| Primary | Pressed | same as Default, opacity 0.8 | same | same |
| Primary | Disabled | Fills/Tag Background | Labels/Placeholder | `--icons-placeholder` |
| Secondary | Default | Fills/Control Background `#00000014` / `#FFFFFF14` | Labels/Primary `#000000EB` / `#FFFFFFEB` | `--icons-primary` `#000000EB` / `#FFFFFFEB` |
| Secondary | Pressed | same as Default, opacity 0.8 | same | same |
| Secondary | Disabled | Fills/Tag Background | Labels/Placeholder | `--icons-placeholder` |
| Tertiary | Default | none (transparent) | Labels/Primary | `--icons-primary` |
| Tertiary | Pressed | none, opacity 0.8 | same | same |
| Tertiary | Disabled | none (no fill) | Labels/Placeholder | `--icons-placeholder` |

Effects: none. Loading / focused states: not designed.

### Light vs Dark

`Buttons Dark` (`4090:291`) has an identical layer tree (same node layout, sizes and positions for
all 108 button and 36 icon-button instances). Dark is a pure variable-mode swap; values in the
table above. Note that Attention keeps a dark (`#1B1B1B`) foreground in both modes, per the
guidance text.

---

## 2. Mobile Icon Button

Component set `Mobile Icon Button` (`4090:219`). Section heading "ICON BUTTONS".
Properties: `hierarchy` = Attention | Primary | Secondary | Tertiary; `size` = 32 | 40 | 48;
`state` = Default | Pressed | Disabled; `icon` (instance swap, default `Arrow`).

Usage guidance: same text as Mobile Button ("Icon colors: Set Icon Context on the button
container…").

### Geometry

| Property | 32 | 40 | 48 |
|---|---|---|---|
| Size (w × h) | 32 × 32 (raw) | 40 × 40 (raw) | 48 × 48 (raw) |
| Icon size | 16 (raw) | 18 (raw) | 20 (raw) |
| Padding | none; icon centered | same | same |
| Corner radius | Corner Radius/Full Buttons and Pills (circle) | same | same |
| Border | none | none | none |
| Hit target | not defined | — | — |

Frame captions: "Icon 16px" (32), "Icon 18px" (40), "Icon 20px" (48).

### Colors per hierarchy and state

| Hierarchy | State | Container fill | Glyph color |
|---|---|---|---|
| Attention | Default | Actions/Attention/Background `#FF5A1F` / `#FF5A1F` | Actions/Attention/Foreground `#1B1B1B` / `#1B1B1B` |
| Attention | Pressed | same, opacity 0.8 (raw) | same |
| Attention | Disabled | Fills/Tag Background `#0000000A` / `#FFFFFF0A` | Labels/Placeholder `#0000005C` / `#FFFFFF5C` |
| Primary | Default | Actions/Primary/Background `#1B1B1B` / `#E3E3E3` | **Actions/Primary/Foreground** `#FFFFFF` / `#1B1B1B` |
| Primary | Pressed | same, opacity 0.8 | same |
| Primary | Disabled | Fills/Tag Background | Labels/Placeholder |
| Secondary | Default | Fills/Control Background `#00000014` / `#FFFFFF14` | **Labels/Solid** `#1B1B1B` / `#E3E3E3` |
| Secondary | Pressed | same, opacity 0.8 | same |
| Secondary | Disabled | Fills/Tag Background | Labels/Placeholder |
| Tertiary | Default | none | Labels/Solid |
| Tertiary | Pressed | none, opacity 0.8 | Labels/Solid |
| Tertiary | Disabled | none | Labels/Placeholder |

Effects: none.

### Light vs Dark

Identical structure; variable-mode swap only.

---

## 3. Floating Control

Component `Floating Control` (`4137:839`). Frame heading "FLOATING CONTROLS — Floating actions
for voice input and content views."

Properties: `style` = Glass | Solid; `size` = Large | Medium | Small; icon slot (default `Plus`).
Only a default state is drawn (no pressed / disabled).

### Usage guidance (component description)

> Floating actions for voice input and content views. Usage — Icon colors: Monochrome icons
> inherit Icon Context from the control container. Use the appropriate Default, Primary Action or
> Attention Action mode; avoid individual glyph fill overrides.

`Plus` icon description: "24px icon. Colors follow Icon Context variables. Default uses theme
foreground; Primary Action and Attention Action inherit their parent action foreground."

### Geometry

| Size | Frame caption | Diameter | Icon size |
|---|---|---|---|
| Large | "Large 50px Icon 20px" | 50 × 50 (raw) | 20 (raw; min = max = 20) |
| Medium | "Medium 40px Icon 18px" | 40 × 40 (raw) | 18 (raw; min = max = 18) |
| Small | "Small 32px Icon 16px" | 32 × 32 (raw) | 16 (raw; min = max = 16) |

All sizes: corner radius Corner Radius/Full Buttons and Pills (circle); no padding (icon
centered); no border; content clipped (`overflow: hidden`). Hit target not defined.

### Colors and effects

| Style | Fill | Glyph | Effect |
|---|---|---|---|
| Glass | Fills/Control Background `#00000014` / `#FFFFFF14` | Labels/Solid `#1B1B1B` / `#E3E3E3` (rendered; see Notes on `Foreground`) | Glass/Soft (GLASS, radius 24) |
| Solid | Backgrounds/Translucent/Primary `#FFFFFFEB` **in both frames** | Labels/Solid `#1B1B1B` **in both frames** | Backdrop Blur/lg (BACKGROUND_BLUR 32 → CSS `blur(16px)`) |

### Light vs Dark

Layer tree and geometry are identical. Glass swaps via variable modes. **Solid does not swap:**
in the Dark frame its variables still resolve to the light values (`Labels/Solid = #1B1B1B`,
`Backgrounds/Translucent/Primary = #FFFFFFEB`); the render shows a near-white disc (`#ECECEC`
over `#121212`) with a `#1B1B1B` glyph. The Solid instances are pinned to the Light mode.
Icon layer names also differ between frames ("Icon" / "Plus" in Light, "Source Icon / Plus" /
"Icon" in Dark); this does not affect rendering.

---

## 4. Mobile / Text Field

Component set `Mobile / Text Field` (`4126:14`), shown under the heading "Text Field".
Frame heading "INPUTS & CONTROLS — Inputs and controls for everyday interactions."

Properties: `state` = Empty | Filled | Focused | Error | Disabled | Password; `label`, `value`,
`helper` (text); `trailingIcon` (instance swap; `Eye` in Password).

### Usage guidance (component description)

> Borderless fields. Source: Backup onboarding 1379:1796 and 1379:2023, Settings input 1615:2113.
> Error uses helper text rather than an added outline.

### Structure and geometry

Vertical stack: Label → Row (input pill) → Helper (Error only).

| Element | Property | Value |
|---|---|---|
| Field (outer) | width | 356 (raw) on all specimens |
| Field (outer) | vertical gap | Spacing/08 Small = 8 |
| Label | style | Hanken Grotesk/Caption/12 Compact (12 / lh 1.3 / -0.12) |
| Label | color | Labels/Secondary `#000000CC` / `#FFFFFFCC` |
| Row | height | 48 (raw) |
| Row | padding L / R | Spacing/16 Standard = 16 |
| Row | padding T / B | Spacing/12 Regular = 12 |
| Row | gap (text ↔ trailing icon) | Spacing/08 Small = 8 |
| Row | radius | Corner Radius/Full Buttons and Pills |
| Row | fill | Fills/Control Background `#00000014` / `#FFFFFF14` |
| Row | border | none (all states) |
| Value / placeholder text | style | Body/16 Regular 24 (16 / lh 24 / -0.16), fills remaining width |
| Trailing icon | size | 16 × 16 (raw) |
| Helper text | style | Hanken Grotesk/Caption/12 Compact |
| Effects | — | none |

### States

| State | Text shown | Text color | Trailing icon | Helper | Other |
|---|---|---|---|---|---|
| Empty | placeholder "Enter a value" | Labels/Placeholder `#0000005C` / `#FFFFFF5C` | none | none | — |
| Filled | value "Alex Morgan" | Labels/Primary `#000000EB` / `#FFFFFFEB` | none | none | — |
| Focused | value | Labels/Primary | none | none | **visually identical to Filled** (no ring, no caret, no fill change) |
| Error | value | Labels/Primary | none | "Helper text", `--labels-destructive` `#F14E42` (both modes) | no outline; row unchanged |
| Disabled | value | Labels/Primary | none | none | whole field opacity 0.4 (raw) |
| Password | "••••••••••••" | Labels/Primary | `Eye` 16 px, `--icons-primary` `#000000EB` / `#FFFFFFEB` | none | — |

Field height: 72 (label 15.6 + 8 + row 48, rounded); Error: 96 (adds 8 + helper 15.6).

### Light vs Dark

Identical structure; variable-mode swap only (`--labels-destructive` has the same value in both).

---

## 5. Mobile / Search ("Floating Input")

Component `Floating Input` (`4126:57`); specimen frame named "Mobile / Search", heading text on the
frame "Floating Input".

Properties: `state` = Empty | Filled | Focused | Disabled; `query` (text); `searchIcon`
(instance swap, `Search`); clear icon `Close`.

### Usage guidance (component description)

> Borderless search surface. No invented default or focus outline.

`Close` icon description: "24px icon. Colors follow Icon Context variables. Default uses theme
foreground; Primary Action and Attention Action inherit their parent action foreground."

### Geometry

| Element | Property | Value |
|---|---|---|
| Container | width | 356 (raw) |
| Container | height | 48 (raw) |
| Container | padding L / R | Spacing/16 Standard = 16 |
| Container | padding T / B | Spacing/12 Regular = 12 |
| Container | radius | Corner Radius/Full Buttons and Pills |
| Container | fill | `--popup-surface` `#FFFFFFA3` / `#202020A3` |
| Container | effect | Glass/Compact Surfaces (GLASS, radius 8) |
| Container | border | none |
| Row | gap | Spacing/08 Small = 8 (search icon ↔ text ↔ clear icon) |
| Search icon | size | 16 (raw), leading |
| Text | style | Body/16 Regular 24, fills remaining width |
| Clear icon | size | 16 (raw), trailing |

### States

| State | Search icon | Text | Clear icon | Other |
|---|---|---|---|---|
| Empty | `--icons-placeholder` `#0000005C` / `#FFFFFF5C` | placeholder "Search plugins", Labels/Placeholder | hidden | — |
| Filled | `--icons-primary` `#000000EB` / `#FFFFFFEB` | query "Figma", Labels/Primary | shown, `--icons-primary` | — |
| Focused | same as Filled | same | same | **identical to Filled** (per guidance: no focus outline) |
| Disabled | same as Filled | same | shown | whole control opacity 0.4 (raw) |

### Light vs Dark

Identical structure; variable-mode swap only.

---

## 6. Mobile / Toggle (switch)

Component set `Mobile / Toggle` (`4126:86`), heading "Toggle".

Properties: `value` = Off | On; `state` = Default | Disabled; `size` = Large | Medium | Small.

### Usage guidance (component description)

> Settings switch. Reuses the existing Switcher artwork Value and State are independent.

### Geometry

| Size | Frame caption | Track w × h | Thumb Ø | Thumb inset (all sides) | Thumb x (Off → On) | Travel |
|---|---|---|---|---|---|---|
| Large | "Large 48 × 28px" | 48 × 28 (raw) | 20 (raw) | 4 | 4 → 24 | 20 |
| Medium | "Medium 40 × 24px" | 40 × 24 (raw) | 16 (raw) | 4 | 4 → 20 | 16 |
| Small | "Small 32 × 20px" | 32 × 20 (raw) | 12 (raw) | 4 | 4 → 16 | 12 |

Inset 4 = Spacing/04 Tight (bound on the component). Track radius and thumb: Corner
Radius/Full Buttons and Pills / ellipse. No border. Hit target not defined.

### Colors

| Value | Track | Thumb |
|---|---|---|
| Off | Separators/Default `#00000014` / `#FFFFFF14` | Backgrounds/Primary `#FFFFFF` / `#1B1B1B` |
| On | Accents/Brand `#FF5A1F` / `#FF5A1F` | Labels/Solid `#1B1B1B` / `#E3E3E3` |
| Disabled (either value) | same variables as the value | same variables; whole toggle rendered at ≈ 36 % opacity (measured from the render, not readable as a property) |

Effects: none. No pressed / focused state.

### Light vs Dark

Identical structure; variable-mode swap only. In dark the Off thumb (`#1B1B1B`) sits on an
almost-invisible track (`#FFFFFF14` over the canvas), and the On thumb becomes light (`#E3E3E3`).

---

## 7. Mobile / Header

Component `Mobile / Header` (`4126:297`), heading "Header". Frame heading "NAVIGATION — Headers and
menus for moving through the app."

### Usage guidance (component description)

> From Settings/Header and mobile chat toolbar. Leading and trailing artwork are swappable 40px
> action slots.

Two specimens:

1. **Leading=Menu** (caption "Side task"): leading control, centered title "New side task",
   trailing control.
2. **Chat** (caption "Chat", base component without a variant property shown): leading control,
   centered "Eyes" mark (two vertical pills), trailing control.

### Geometry

| Element | Property | Side task (Leading=Menu) | Chat |
|---|---|---|---|
| Container | width | 380 (raw) | 380 (raw) |
| Container | height | min 64 (raw); renders 72 | fixed 64 (raw) |
| Container | padding (all sides) | Spacing/16 Standard = 16 | Spacing/16 Standard = 16 |
| Container | gap | Spacing/08 Small = 8 | Spacing/10 Intermediate = 10 |
| Container | distribution | items centered; title flexes | `space-between` |
| Container | fill | none | none |
| Container | effect | Navigation/Top backdrop fade (BACKGROUND_BLUR 0) | same |
| Leading / trailing slot ("row") | size | 40 × 40, internal gap Spacing/16 Standard | same |
| Left / Right Control | component | Floating Control, Glass, Medium (40, icon 18) | same |
| Left / Right Control | fill | Fills/Control Background `#00000014` / `#FFFFFF14` | same |
| Left / Right Control | effect | Glass/Soft (GLASS 24) | same |
| Left / Right Control | glyph | Foreground `#000000EB` / `#FFFFFFEB`; left = `Burger` 18, right = collapse glyph 18 | same |
| Title | style | Hanken Grotesk/Label/18 Tall (18 / lh 1.55 / -0.18), centered | — |
| Title | color | Labels/Primary `#000000EB` / `#FFFFFFEB` | — |
| Center mark ("col") | size / padding | — | 40 × 40, padding 12.5 (raw) |
| "Eyes" | size / gap | — | 20 × 15 (raw), gap 5 (raw) |
| Eye pill | size / fill / radius | — | 7.5 × 15 (raw), Labels/Primary, Corner Radius/Full Buttons and Pills |

No states are drawn for the header.

### Light vs Dark

Identical structure; variable-mode swap only.

---

## 8. Menu Item

Component `Menu Item` (`4126:323`), specimen frame "Mobile / Menu Item", heading "Menu Item".

Properties: `state` = Default | Selected | Pressed | Disabled; icon slot (default `Panels`); label.

### Usage guidance (component description)

> Drawer navigation item with Default, Selected, Pressed and Disabled states. Use Popup Menu Item
> for destructive contextual actions. Icon slot: 18px. Usage — Icon colors: Monochrome icons use the
> Default Icon Context and follow semantic label color. Preserve this binding when swapping icons;
> do not override glyph fills.

### Geometry

| Property | Value |
|---|---|
| Width | 380 (raw) on specimens |
| Min height | 48 (raw) |
| Padding L / R | Spacing/08 Small = 8 |
| Padding T / B | Spacing/12 Regular = 12 |
| Gap icon ↔ label | Spacing/08 Small = 8 |
| Corner radius | Corner Radius/16 Compact Cards = 16 |
| Icon | 18 × 18 (raw; min = max = 18) |
| Label style | Body/16 Regular 24 (16 / lh 24 / -0.16), fills remaining width |
| Border / effects | none |

### States

| State | Fill | Label | Icon | Opacity |
|---|---|---|---|---|
| Default | none | Labels/Primary `#000000EB` / `#FFFFFFEB` | follows label color (no variable reported, see Notes) | 1 |
| Selected | Fills/Control Background `#00000014` / `#FFFFFF14` | Labels/Primary | same | 1 |
| Pressed | Fills/Control Background | Labels/Primary | same | 1 — **identical to Selected** |
| Disabled | none | Labels/Primary | same | 0.4 (raw) |

### Light vs Dark

Identical structure; variable-mode swap only.

---

## 9. System Gesture Indicator (home indicator)

Component `System Gesture Indicator` (`4126:369`), specimen frame "Mobile / Navigation Indicator",
heading "System Gesture Indicator". Property `style` = Default (only value).

### Usage guidance (component description)

> Mobile home indicator use at the bottom safe area, never as an action.

### Geometry and color

| Element | Property | Value |
|---|---|---|
| Container | size | 412 × 24 (raw) — full screen width |
| Container | layout | vertical, centered, gap Spacing/08 Small (single child) |
| Home indicator | size | 108 × 4 (raw) |
| Home indicator | radius | Corner Radius/Full Buttons and Pills |
| Home indicator | fill | Labels/Primary `#000000EB` / `#FFFFFFEB` |

Not interactive; no states. Light vs Dark: variable-mode swap only.

---

## 10. Components requested but not present on these frames

Checkbox, radio, slider, segmented control, stepper, tab bar, back button, page indicator,
and a navigation bar other than `Mobile / Header` do not exist on the six frames. The closest
items are: Header (top bar with 40 px action slots), Menu Item (drawer navigation), System Gesture
Indicator (home indicator, not a page indicator).

---

## Notes (ambiguities, inconsistencies, unbound values)

1. **Unbound sizes.** Icon-button sizes (32/40/48), Floating Control sizes (50/40/32), all icon
   sizes, toggle track/thumb sizes, Text Field/Search heights (48), Menu Item min height (48),
   Header heights (64), Chat "Eyes" geometry (7.5, 15, 5, 12.5), home indicator (108 × 4,
   412 × 24) and every component width (144/180/356/380/412) are raw values. Text buttons are the
   only component whose height is bound (`Button Height/*`).
2. **Unbound opacities.** Pressed = 0.8 (buttons, icon buttons), Disabled = 0.4 (Text Field,
   Search, Menu Item) are layer opacities, not variables. Toggle Disabled opacity is not exposed by
   the API (artwork is flattened); ≈ 0.36 was measured from the render — confirm with design
   (0.4 would match the other components).
3. **Variables visible only by code syntax.** `--icons-primary`, `--icons-placeholder`,
   `--icons-on-primary`, `--icons-on-attention`, `--labels-destructive` and `--popup-surface`
   are reported without a collection path. They likely correspond to `icons/primary`,
   `icons/placeholder`, `icons/on primary`, `icons/on attention`, a `Labels/Destructive` and a
   popup-surface variable, but the exact Figma names could not be read. `Labels/Destructive` and
   popup surface are not in the semantic list given for this file.
4. **"Foreground" variable.** Floating Controls and Header controls report a variable named just
   `Foreground` (`#000000EB` light / `#FFFFFFEB` dark; `#FFFFFF` on the Medium Solid control).
   It is probably the Icon Context collection variable. The rendered glyphs on Floating Controls
   are `#1B1B1B` (light) / `#E3E3E3` (dark Glass) — i.e. Labels/Solid — so which of the two
   drives the glyph is ambiguous. Follow the guidance text: glyph color comes from Icon Context
   (Default mode → theme foreground).
5. **Inconsistent foreground variables between text and icon buttons.** Primary text-button label
   uses `Backgrounds/Primary` (not `Actions/Primary/Foreground`) and its icon uses
   `--icons-on-primary`; Primary icon button glyph uses `Actions/Primary/Foreground`. All three
   resolve to the same values (`#FFFFFF` / `#1B1B1B`). Secondary/Tertiary text-button icons use
   `--icons-primary` (`#000000EB`), while Secondary/Tertiary icon-button glyphs use `Labels/Solid`
   (`#1B1B1B`) — a visible difference of alpha vs opaque. Disabled icon-button glyph uses
   `Labels/Placeholder`; text-button icons use `--icons-placeholder` (same value).
6. **Floating Control Solid ignores dark mode.** In the Dark frame the Solid style resolves to
   light values (pinned to Light mode). Confirm whether Solid is intentionally always light; the
   dark value of `Backgrounds/Translucent/Primary` is never shown on these frames.
7. **Focused states have no visual change.** Text Field Focused = Filled; Search Focused = Filled
   (guidance: "No invented default or focus outline"). Implementations still need an
   accessibility focus indicator for keyboard/D-pad (Android) — not specified by the design.
8. **Menu Item Selected and Pressed are identical** (both Fills/Control Background). All four
   Menu Item specimen instances are named "Mobile / Menu Item / State=Default" even though their
   properties differ.
9. **Header Chat height.** The Chat header is fixed at 64 with 16 padding, leaving 32 for 40 px
   controls (they overflow by 4 px top and bottom); the Side task variant uses min-height 64 and
   renders 72. Which height is intended for production is unclear. The Chat specimen is the base
   component without a visible `Leading` property value.
10. **Hit targets** are not defined anywhere. 32 px buttons, icon buttons, Small floating controls
    and all toggles are below the 48 dp Android / 44 pt minimum; extend touch areas
    (hitSlop / TouchDelegate) without changing visuals.
11. **Button width / min width** are not specified: the component default is a fixed 180 and the
    specimens a fixed 144. Whether production buttons should hug content (with 12 px side padding)
    or fill/fix width is undefined.
12. **Loading, focused (keyboard), selected/toggled states** for buttons and icon buttons are not
    designed. Floating Controls and Header have no pressed/disabled states.
13. **Text style naming.** `Body/16 Regular 24` lacks the `Hanken Grotesk/` prefix used by all other
    styles, and its line height is absolute (24 px) rather than a multiplier.
14. **Letter-spacing units.** Component styles use percent (-1 % → -0.16 px at 16 px). The doc-only
    title style `Space Grotesk/Emphasis/48` (letterSpacing -2) is emitted as -2 px, which would be
    -0.96 px if it were percent; it is not used by any component.
15. **Toggle description** says it "Reuses the existing Switcher artwork"; the artwork is flattened,
    so only the bound variables (above) and thumb geometry from layer bounds are available. The
    component also has `Spacing/08 Small` bound somewhere with no visible effect.
16. **Search section naming.** Specimen frame "Mobile / Search", component "Floating Input", on-frame
    heading "Floating Input"; placeholder copy "Search plugins" is sample text.
