# Taku Mobile Design System 2026: foundations spec

Source: Figma file `QTAdyYw1weemFA7poVerNY`, frames Typography `1:947`, Backdrop Blur `1:1034`,
Glass `4101:4164`, Box Shadow `30:637`, Corner Radius `1:1060`, Spacing `4077:1541`,
Grid `4082:1657`, Icons `59:907`.

How the values were read: `get_design_context` (generated CSS + style list), `get_variable_defs`,
and read-only Plugin API calls (`getLocalTextStylesAsync`, `getLocalEffectStylesAsync`, local
variable collections, node fills, strokes and effects). Where the sources disagree, the Plugin API value wins
and the difference is noted.

Variable collections in the file: `Color` (modes Light Mode / Dark Mode, 76 vars),
`Dimensions` (one mode, 39 vars), `Dynamic Island` (9 vars), `Icon Context`
(modes Default / Primary Action / Attention Action, 3 vars). Some nodes also bind variables from
remote libraries (`Variables`, `Holoworld Var`, and a library with `main/*`, `content/*`, `rounded/*`).
Those cases are noted per section.

---

## 1. Typography (`1:947`)

Frame copy: "Text styles with variable-based font sizes". Four columns label the families:

| Column | Family | Guidance text on frame |
|---|---|---|
| Hanken Grotesk / Title | Hanken Grotesk SemiBold | "Titles and headings" |
| Hanken Grotesk / Body | Hanken Grotesk Regular | "Body and supporting text" |
| Hanken Grotesk / Label | Hanken Grotesk Medium | "Controls and emphasized labels" |
| Space Grotesk / Emphasis | Space Grotesk Regular | "Headers, dates and key numbers" |

Second block, "SOURCE UI COMPONENT STYLES": "Use these source-aligned styles for the audited mobile
components. Font sizes are bound to the existing size tokens."

The frame does not mention a Chinese (CJK) font or fallback stack. No guidance was found.

### Letter-spacing unit (resolved)

`get_variable_defs` and the get_design_context style list print `letterSpacing` without a unit.
The two style groups use different units:

- **Space Grotesk / Emphasis/*** use **PIXELS** (Plugin API `letterSpacing.unit = "PIXELS"`).
  Example: `Emphasis/48` has letterSpacing `-2`. The generated CSS for "TYPOGRAPHY" (48px) is
  `tracking-[-2px]`, so the value is -2px. Read as a percentage it would be -0.96px.
- **Compact / Tall / "Regular 24" styles** use **PERCENT** of font size (`unit = "PERCENT"`).
  Example: `Space Grotesk/Title/24 Compact` has letterSpacing `-1`. The generated CSS for
  "SOURCE UI COMPONENT STYLES" (24px) is `tracking-[-0.24px]`, which is 24 × -1% = -0.24px. Likewise
  `Body/16 Regular 24` gives `tracking-[-0.16px]` and `Body/18 Tall` gives `-0.18px`.
- Every other style has letterSpacing 0. Some are stored as `PIXELS 0` and some as `PERCENT 0`.

### Font-size variables (`Dimensions` collection, scope FONT_SIZE)

| Variable | Value | Description |
|---|---|---|
| `Font Size/12 Caption` | 12 | Small captions and status labels |
| `Font Size/14 Label` | 14 | Control labels and helper text |
| `Font Size/16 Body` | 16 | Body copy and input text |
| `Font Size/18 Lead` | 18 | Introductory and conversational text |
| `Font Size/20 Heading` | 20 | Section headings |
| `Font Size/24 Title` | 24 | Screen titles |
| `Font Size/28 Large Title` | 28 | (none) |
| `Font Size/32 Display Small` | 32 | (none) |
| `Font Size/40 Display Medium` | 40 | (none) |
| `Font Size/48 Display Large` | 48 | (none) |

Every text style binds `fontSize` to one of these variables.

### Text styles (complete list of local text styles)

Line height is stored as PERCENT unless marked px. "px" columns are computed (size × multiplier).

**Hanken Grotesk / Title** (SemiBold, wght 600, **textCase TITLE**, meaning every word is capitalized):

| Style | Size var | Size | LH × | LH px | Letter spacing |
|---|---|---|---|---|---|
| `Hanken Grotesk/Title/32` | 32 Display Small | 32 | 1.2 | 38.4 | 0 |
| `Hanken Grotesk/Title/28` | 28 Large Title | 28 | 1.2 | 33.6 | 0 |
| `Hanken Grotesk/Title/24` | 24 Title | 24 | 1.2 | 28.8 | 0 |
| `Hanken Grotesk/Title/20` | 20 Heading | 20 | 1.2 | 24 | 0 |
| `Hanken Grotesk/Title/18` * | 18 Lead | 18 | 1.2 | 21.6 | 0 (textCase ORIGINAL) |
| `Hanken Grotesk/Title/16` | 16 Body | 16 | 1.2 | 19.2 | 0 |

**Hanken Grotesk / Body** (Regular, wght 400, textCase ORIGINAL):

| Style | Size | LH × | LH px | Letter spacing |
|---|---|---|---|---|
| `Hanken Grotesk/Body/32` * | 32 | 1.4 | 44.8 | 0 |
| `Hanken Grotesk/Body/28` * | 28 | 1.4 | 39.2 | 0 |
| `Hanken Grotesk/Body/24` * | 24 | 1.4 | 33.6 | 0 |
| `Hanken Grotesk/Body/20` | 20 | 1.4 | 28 | 0 |
| `Hanken Grotesk/Body/18` | 18 | 1.4 | 25.2 | 0 |
| `Hanken Grotesk/Body/16` | 16 | 1.4 | 22.4 | 0 |
| `Hanken Grotesk/Body/14` | 14 | 1.4 | 19.6 | 0 |
| `Hanken Grotesk/Body/12` | 12 | 1.4 | 16.8 | 0 |

**Hanken Grotesk / Label** (Medium, wght 500):

| Style | Size | LH × | LH px | Letter spacing |
|---|---|---|---|---|
| `Hanken Grotesk/Label/20` | 20 | 1.4 | 28 | 0 |
| `Hanken Grotesk/Label/18` | 18 | 1.4 | 25.2 | 0 |
| `Hanken Grotesk/Label/16` | 16 | 1.4 | 22.4 | 0 |
| `Hanken Grotesk/Label/14` | 14 | 1.4 | 19.6 | 0 |
| `Hanken Grotesk/Label/12` | 12 | 1.4 | 16.8 | 0 |

**Space Grotesk / Emphasis** (Regular, wght 400, letter spacing in **px**):

| Style | Size | LH × | LH px | Letter spacing (px) | ≈ em |
|---|---|---|---|---|---|
| `Space Grotesk/Emphasis/48` | 48 | 1.2 | 57.6 | -2 | -0.0417 |
| `Space Grotesk/Emphasis/40` | 40 | 1.2 | 48 | -2 | -0.05 |
| `Space Grotesk/Emphasis/32` | 32 | 1.2 | 38.4 | -2 | -0.0625 |
| `Space Grotesk/Emphasis/24` | 24 | 1.2 | 28.8 | -1.5 | -0.0625 |
| `Space Grotesk/Emphasis/20` | 20 | 1.2 | 24 | -1.5 | -0.075 |
| `Space Grotesk/Emphasis/16` | 16 | 1.2 | 19.2 | -1 | -0.0625 |
| `Space Grotesk/Emphasis/14` | 14 | 1.2 | 16.8 | -1 | -0.0714 |
| `Space Grotesk/Emphasis/12` | 12 | 1.2 | 14.4 | -0.5 | -0.0417 |

**Source UI component styles** (letter spacing in **percent**: -1% = -0.01em):

| Style (exact Figma name) | Family / weight | Size | LH | LH px | Letter spacing | Frame label |
|---|---|---|---|---|---|---|
| `Hanken Grotesk/Caption/12 Compact` | Hanken Regular 400 | 12 | 1.3 | 15.6 | -1% (-0.12px) | Caption / 12 Compact · 130% · −1% |
| `Hanken Grotesk/Body/14 Compact` | Hanken Regular 400 | 14 | 1.42 | 19.88 | -1% (-0.14px) | Body / 14 Compact · 142% · −1% |
| `Body/16 Regular 24` | Hanken Regular 400 | 16 | **24px fixed** (1.5) | 24 | -1% (-0.16px) | Body / 16 Regular 24 · −1% |
| `Hanken Grotesk/Label/16 Tall` | Hanken Medium 500 | 16 | 1.5 | 24 | -1% (-0.16px) | Label / 16 Tall · 150% · −1% |
| `Hanken Grotesk/Body/18 Tall` | Hanken Regular 400 | 18 | 1.55 | 27.9 | -1% (-0.18px) | Body / 18 Tall · 155% · −1% |
| `Hanken Grotesk/Label/18 Tall` | Hanken Medium 500 | 18 | 1.55 | 27.9 | -1% (-0.18px) | Label / 18 Tall · 155% · −1% |
| `Space Grotesk/Title/20 Compact` | **Space Grotesk** Regular 400 | 20 | 1.05 | 21 | -1% (-0.2px) | Title / 20 Compact · 105% · −1% |
| `Space Grotesk/Title/24 Compact` | **Space Grotesk** Regular 400 | 24 | 1.05 | 25.2 | -1% (-0.24px) | Title / 24 Compact · 105% · −1% |

**Other local styles (not shown on the frame)** \*:

| Style | Family | Size | LH | Letter spacing |
|---|---|---|---|---|
| `Hanken Grotesk/Chat/16` | Hanken Regular 400 | 16 | 24px fixed | 0 |
| `Chat/Reaction Emoji 16` | Hanken Regular 400 | 16 | 24px fixed | 0 |
| `Hanken Grotesk/Title/18`, `Body/24`, `Body/28`, `Body/32` | see tables above | | | |

Text colours used on the frame: `Labels/Primary` #000000eb, `Labels/Tertiary` #000000a3 (row
captions), `Labels/Secondary` #000000cc (header copy), `Labels/Solid` #1b1b1b (page title). The page
background is `Backgrounds/Canvas` #e3e3e3.

**Notes**
- \* marks styles that exist locally but are not shown on the frame.
- The Title (Hanken) styles have `textCase: TITLE`. Production tokens must apply title-casing
  (CSS `text-transform: capitalize`) or the rendering differs from Figma. `Title/18` is the exception: its textCase is ORIGINAL.
- The "Compact" Title styles are **Space Grotesk Regular 400**, not Hanken SemiBold. The frame
  labels them "Title / 20 Compact" and "Title / 24 Compact", but the style names carry the
  `Space Grotesk/` prefix.
- `Body/16 Regular 24` has no family prefix. It is the only style besides Chat/* with a fixed px line height.
- Line heights are stored as float32: 1.2000000476837158, 1.399999976158142, 1.4199999570846558,
  1.2999999523162842, 1.5499999523162842 and 1.0499999523162842. Round them to 1.2, 1.4, 1.42, 1.3, 1.55 and 1.05.
- Fonts carry `variationSettings {wght}` (400/500/600), so Figma treats them as variable fonts.
- The frame title "TYPOGRAPHY" uses Emphasis/48 rendered upper-case via its text content, not via textCase.

---

## 2. Backdrop Blur (`1:1034`) and Glass (`4101:4164`)

### 2a. Backdrop Blur effect styles

Frame copy: "Utilities for applying backdrop blur filters to an element." plus the link
https://tailwindcss.com/docs/backdrop-blur. Each specimen is a 100×100 "Blur Block" over a photo.
The block has a `#FFFFFF` fill at **36% opacity** (`#ffffff5c`), corner radius 8 and the blur effect style.

| Effect style | Figma BACKGROUND_BLUR radius | Frame label (CSS class) | CSS `backdrop-filter: blur()` |
|---|---|---|---|
| `Backdrop Blur/sm` | 8 | `.backdrop-blur-sm` | 4px |
| `Backdrop Blur/base` | 16 | `.backdrop-blur` | 8px |
| `Backdrop Blur/md` | 24 | `.backdrop-blur-md` | 12px |
| `Backdrop Blur/lg` | 32 | `.backdrop-blur-lg` | 16px |
| `Backdrop Blur/xl` | 48 | `.backdrop-blur-xl` | 24px |
| `Backdrop Blur/2xl` | 80 | `.backdrop-blur-2xl` | 40px |
| `Backdrop Blur/3xl` | 128 | `.backdrop-blur-3xl` | 64px |

All seven are `blurType NORMAL`, visible, with no bound variables.

**Conversion rule:** the Figma radius is 2× the CSS blur value. The frame labels (4…64px) and the
generated CSS (`backdrop-blur-[4px]` for radius 8) both use the halved value, which matches Tailwind's scale.
Use the CSS column for `backdrop-filter`. For Android `RenderEffect.createBlurEffect`, verify against
the Figma render on device, because Android's radius-to-sigma mapping differs from CSS.

Other blur effect styles in the file (not on the frame):

| Effect style | Definition |
|---|---|
| `Backdrop Blur/Task Content` | BACKGROUND_BLUR NORMAL radius 32 |
| `Backdrop Blur/Transcript Reveal` | BACKGROUND_BLUR PROGRESSIVE, startRadius 4 → 0; start offset (0.4714, 0.5) → end (0, 0.5), so it fades horizontally toward the left |
| `Navigation/Top backdrop fade` | BACKGROUND_BLUR PROGRESSIVE, startRadius 48 at top (0.5, 0) → 0 at bottom (0.5, 1) |
| `Voice/Progressive Backdrop`, `Voice/Source Progressive Backdrop` | BACKGROUND_BLUR PROGRESSIVE, radius 24 at bottom; startRadius 0 at top (0.5, 0) → 24 at (0.5, 1) |
| `Voice/Glow Blur`, `Voice/Dark Glow Blur` | LAYER_BLUR NORMAL radius 58 |

**Notes**
- The Blur Block fill is a raw `#FFFFFF` with paint opacity 0.36, not bound. `get_variable_defs` lists
  `WhiteAlpha/500` for this node, but the fill paint has no bound variable, so the source of that entry is unclear.
- The Blur Block corner radius is bound to the remote variable `spacing/2` (= 8) from the
  `Holoworld Var` library. This is a legacy binding. Use `Corner Radius/08 Small Elements`.

### 2b. Glass effect styles

Frame copy: "Glass effects used by system components. Surface opacity is defined separately."
Each preset is the Figma `GLASS` effect type. Its parameters (Plugin API) are:

| Effect style | Frost (`radius`) | Refraction | Depth | Light intensity | Light angle | Dispersion | Splay |
|---|---|---|---|---|---|---|---|
| `Glass/Clear` | 0 | 1.00 (100%) | 24 | 0.80 | -45° | 0.20 | (not set) |
| `Glass/Light` | 8 | 0.80 | 24 | 0.80 | -45° | 0.20 | (not set) |
| `Glass/Soft` | 24 | 0.40 | 24 | 0.80 | -45° | 0.20 | (not set) |
| `Glass/Compact Surfaces` | 8 | 0.96 | 32 | 0.80 | -45° | 0.55 | 0 |
| `Glass/Popup Menu` | 24 | 0.96 | 32 | 0.80 | -45° | 0.55 | 0 |

Usage, from the frame text and the effect-style descriptions:

| Preset | Frame usage text | Effect-style description |
|---|---|---|
| Clear | "Clear refractive surfaces. Closest clear preset." | "Floating controls with pronounced refraction." |
| Light | "Headers, reply previews and contextual controls." | "Compact controls over simple backgrounds." |
| Soft | "Dynamic Island, voice controls and action sheets." | "Content cards over detailed backgrounds." |
| Compact Surfaces | "Task cards, composer and plugin picker" | "Task cards, composer and plugin picker … Source 1725:1987 and 1725:2188." |
| Popup Menu | "Attachment menus over conversation content" | "Attachment popup menu … Source 1725:2101. Closest existing preset for strongly refractive frosted cards." |

Frame note: "Clear, Light and Soft use Depth 24 Light 80% Angle -45° Dispersion 20%".

**Sample surface construction** (`Documentation/Glass Sample/Light|Dark`, identical for all five presets):

| Layer | Light sample | Dark sample |
|---|---|---|
| Sample background (272×200, radius 24) | `#f1f1f3` solid (raw; equals `Backgrounds/Secondary` light) | `#242424` solid (raw; ≠ `Backgrounds/Secondary` dark `#202020`) |
| Content behind glass | Taku logo 256px (squircle `Labels/Solid`, dot `#ff5a1f`) | same, squircle `#e3e3e3` raw |
| Glass Surface frame | 240×168 at (16,16), radius 24 | same |
| Fill | `#FFFFFF` @ 0.149 (`#ffffff26`) | `#000000` @ 0.149 (`#00000026`) |
| Stroke | 1px **INSIDE**, `#FFFFFF` @ 0.40 (`#ffffff66`) | 1px **INSIDE**, `#FFFFFF` @ 0.161 (`#ffffff29`) |
| Effect | the preset's `Glass/*` effect style (the only effect: no drop shadow, no noise, no gradient highlight layer) | same |

None of the sample fills, strokes or backgrounds is bound to a variable. Per the frame copy,
"surface opacity is defined separately". Candidate surface tokens in the Color collection:
`Backgrounds/Translucent/Primary` #ffffffeb / #1b1b1ba3, `…/Secondary` #ffffffcc / #1b1b1b7a,
`…/Tertiary` #ffffffa3 / #1b1b1b52, `Overlays/Popup Surface` #ffffffa3 / #202020a3,
`Inputs/Composer Background` #ffffffeb / #202020a3, `Dynamic Island/Refraction carrier` #ffffff @ 0.001.

**Practical approximation** (for platforms without Figma GLASS):

1. Backdrop blur: Frost radius (0 / 8 / 24) is the Figma blur radius. Use CSS `blur(frost/2)`, the same
   2× rule as BACKGROUND_BLUR: Clear none, Light and Compact 4px, Soft and Popup 12px. This conversion is an inference;
   GLASS frost was not measured separately.
2. Translucent fill: light `rgba(255,255,255,0.15)`, dark `rgba(0,0,0,0.15)`, or the
   component's surface token when it defines one.
3. Border: 1px inside. Light `rgba(255,255,255,0.40)`, dark `rgba(255,255,255,0.16)`.
4. Specular highlight for Light 80% at -45°: add a 1px gradient rim on the lit edge, white at about
   0.5–0.8 alpha fading to 0 by mid-edge. Optionally add a faint inner top-left glow. In the renders the rim is
   brightest on the top-left and bottom-right corners.
5. Refraction, depth and dispersion (edge lensing and chromatic fringe) have no CSS or View equivalent.
   On Android they are reproduced with an AGSL shader over the recorded backdrop
   (`android/glass/.../LiquidGlass.kt`, see the README's "Liquid glass"). In the Figma samples the
   edge pulls content in from inside the shape, compressed and folded at the very edge, with a
   colour fringe at 55% dispersion. CSS (the web gallery) keeps only steps 1–4.

Related glass styles in the file (not on the frame): `Voice/Refractive Glass` and `Voice/Source Glass
Refraction`. Each is GLASS radius 0, refraction 1, depth 24, lightAngle 0, intensity 1, dispersion 1,
splay 0, plus DROP_SHADOW 0 0 32 0 `#00000014` (showShadowBehindNode false). `Voice/Hint Highlight` is
DROP_SHADOW 0 2 4 0 `#ffffff3d`.

**Notes**
- Light vs dark: the GLASS effect parameters are the same in both appearances. Only the fill and
  stroke differ, as tabled above. The effect styles do not vary by mode.
- The effect-style descriptions and the frame captions give different usage text for Clear, Light and Soft.
  Both are listed above.

---

## 3. Box Shadow (`30:637`)

Frame copy: "Shadows provide visual cues about the distance between layers."
plus https://tailwindcss.com/docs/box-shadow. The frame gives no per-step usage guidance. Samples are
`Main/White` #fdfdfd cards (remote library variable). Radius is 12 for sm/base/md and 16 for lg/xl/2xl (raw).
Card text is `Main/Background` #121212.

All layers are DROP_SHADOW, blendMode NORMAL, colour black. Figma radius maps directly to CSS box-shadow
blur and spread maps directly to spread.

| Effect style | Layer | x | y | blur | spread | colour | showShadowBehindNode |
|---|---|---|---|---|---|---|---|
| `Shadow/sm` (`.shadow-sm`) | 1 | 0 | 1 | 2 | 0 | #000000 @ 0.04 (`#0000000a`) | true |
| `Shadow/base` (`.shadow`) | 1 | 0 | 1 | 2 | -1 | #000000 @ 0.08 (`#00000014`) | true |
| | 2 | 0 | 1 | 3 | 0 | #000000 @ 0.04 | false |
| `Shadow/md` (`.shadow-md`) | 1 | 0 | 4 | 6 | -1 | #000000 @ 0.04 | true |
| | 2 | 0 | 2 | 4 | -2 | #000000 @ 0.08 | false |
| `Shadow/lg` (`.shadow-lg`) | 1 | 0 | 10 | 15 | -3 | #000000 @ 0.04 | true |
| | 2 | 0 | 4 | 6 | -4 | #000000 @ 0.08 | false |
| `Shadow/xl` (`.shadow-xl`) | 1 | 0 | 8 | 10 | -6 | #000000 @ 0.08 | true |
| | 2 | 0 | 20 | 25 | -5 | #000000 @ 0.04 | false |
| `Shadow/2xl` (`.shadow-2xl`) | 1 | 0 | 25 | 50 | -12 | #000000 @ 0.12 (`#0000001f`) | true |

CSS equivalents:
```
--shadow-sm:   0 1px 2px 0 rgb(0 0 0 / .04);
--shadow:      0 1px 2px -1px rgb(0 0 0 / .08), 0 1px 3px 0 rgb(0 0 0 / .04);
--shadow-md:   0 4px 6px -1px rgb(0 0 0 / .04), 0 2px 4px -2px rgb(0 0 0 / .08);
--shadow-lg:   0 10px 15px -3px rgb(0 0 0 / .04), 0 4px 6px -4px rgb(0 0 0 / .08);
--shadow-xl:   0 8px 10px -6px rgb(0 0 0 / .08), 0 20px 25px -5px rgb(0 0 0 / .04);
--shadow-2xl:  0 25px 50px -12px rgb(0 0 0 / .12);
```

**Notes**
- The geometry follows Tailwind's shadow scale. Alphas are lower than Tailwind's (0.04 and 0.08 instead of 0.1 and 0.05).
- `Shadow/sm` colour is stored as r=g=b=0.00063, which equals #000000.
- The generated CSS used `filter: drop-shadow()` with halved blur and no spread. That is a codegen artifact;
  use the table.
- Layer order is Figma's order (first = bottom). Within a style, the second layer has
  `showShadowBehindNode: false`, so it is hidden behind translucent fills. This only matters on translucent surfaces.
- There are no dark-mode shadow variants.

---

## 4. Corner Radius (`1:1060`)

Frame copy: "Default cards 24px. Compact task cards 16px. Use 60% corner smoothing."
Variables are in `Dimensions`, scope CORNER_RADIUS.

| Variable | Value | Frame label | Intended usage (variable description) |
|---|---|---|---|
| `Corner Radius/00 Square` | 0 | 00 Square | Square corners |
| `Corner Radius/04 Minimal` | 4 | 04 Minimal | Small rectangular details |
| `Corner Radius/06 Small` | 6 | 06 Small | Compact elements |
| `Corner Radius/08 Small Elements` | 8 | 08 Small Elements | Small controls and thumbnails |
| `Corner Radius/12 Medium Elements` | 12 | 12 Medium Elements | Cards and previews |
| `Corner Radius/16 Compact Cards` | 16 | 16 Compact Cards | Compact task cards pinned above chat |
| `Corner Radius/24 Cards and Menus` | 24 | 24 Cards and Menus | Default content cards, Settings cards, attachment menus and plugin picker surfaces |
| `Corner Radius/32 Multiline Composer` | 32 | 32 Multiline Composer | (no description) multiline composer |
| `Corner Radius/40 Sheets` | 40 (alias → `Spacing/40 Extra Large`) | 40 Sheets | Sheets. Code syntax WEB `var(--radius-sheet)` |
| `Corner Radius/48 Phone Frame` | 48 | 48 Phone Frame | Phone outer frame |
| `Corner Radius/Full Buttons and Pills` | 9999 | Full Buttons and Pills | Pill buttons and circular elements |

**Notes**
- Corner smoothing is 60% everywhere: "Set corner smoothing to 60% on the component. Smoothing is not
  variable-bound." Android and CSS have no native smoothing; the token `shape.corner-smoothing` and
  the squircle paths (`SmoothCorners.kt`, `smoothCorners.ts`) reproduce it.
- `40 Sheets` is an alias of a spacing variable, not a raw 40. The documentation frames use it for their own
  40px corners (`--radius-sheet`).
- The `00 Square` specimen's radius is unbound (raw 0). The preview tiles use raw radius 12 on
  `Fills/Control Background` #00000014.

---

## 5. Spacing (`4077:1541`)

Frame copy: "Gaps and padding for mobile layouts". Variables are in `Dimensions`, scope GAP. Most alias a
remote library collection `Variables` (`Spacing/N`).

| Variable | px | Aliased to | Usage (variable description) |
|---|---|---|---|
| `Spacing/00 None` | 0 | (raw) | No gap or padding |
| `Spacing/01 Micro` | 1 | `Spacing/1` (remote) | Fine spacing adjustments |
| `Spacing/02 Extra Tight` | 2 | `Spacing/2` | Closely related labels |
| `Spacing/04 Tight` | 4 | `Spacing/4` | Icon and label gaps |
| `Spacing/06 Compact` | 6 | `Spacing/6` | Compact control spacing |
| `Spacing/08 Small` | 8 | `Spacing/8` | Control padding and small gaps |
| `Spacing/10 Intermediate` | 10 | (raw) | (no description) |
| `Spacing/12 Regular` | 12 | `Spacing/12` | Card padding and content gaps |
| `Spacing/16 Standard` | 16 | `Spacing/16` | Page and container padding |
| `Spacing/20 Relaxed` | 20 | `Spacing/20` | Roomier container padding |
| `Spacing/24 Section` | 24 | `Spacing/24` | Spacing between content groups |
| `Spacing/32 Large` | 32 | `Spacing/32` | Large section gaps |
| `Spacing/40 Extra Large` | 40 | `Spacing/40` | Onboarding section spacing |
| `Spacing/48 Spacious` | 48 | `Spacing/48` | Reserved for spacious layouts |
| `Spacing/64 Screen` | 64 | `Spacing/64` | Reserved for major screen sections |

Other sizing variables in `Dimensions` (scope WIDTH_HEIGHT): `Button Height/32 Compact` 32,
`Button Height/40 Default` 40, `Button Height/48 Comfortable` 48.
The `Dynamic Island` collection holds `Compact Width` 120, `Compact Height` 32, `Expanded Width` 396, and the colours
`Surface` #000000, `Foreground` #ffffff, `Camera` #121212, `Surface subtle` #0000000a
(`--island-surface-subtle`), `Refraction carrier` #ffffff @ 0.001 (`--island-refraction-carrier`)
and `Foreground muted` #ffffff3d (`--island-foreground-muted`).

**Notes**
- The table rows' scale bars are raw widths, not bound. The "10 Intermediate" row reuses the 8px row
  component, so its bar draws 8px wide. The value is 10.
- `00 None` and `10 Intermediate` are raw local values. The rest are aliases into a remote library.
  The resolved values were confirmed equal to the names.
- The spacing variables are scoped to GAP only, although the descriptions also say padding.

---

## 6. Grid (`4082:1657`)

Frame copy: "MOBILE GRID. Grid examples use Android Compact at 412px wide. Cards and widgets scale with the grid."

| Layout | Device width | Columns | Margins | Gutters | Column width (derived) |
|---|---|---|---|---|---|
| Feed/Panel | 412 (Android Compact) | 6 | 16px | 16px | 50px ((412-32-5×16)/6) |
| Legacy screen | 412 | 4 widget cells | 16px | 16px gaps | 83px ((412-32-3×16)/4) |

Card and widget spans:

| Layout | Span name | Span | Sample size |
|---|---|---|---|
| Feed/Panel | Large | 6 columns | 380 × 156 |
| Feed/Panel | Medium | 3 columns | 182 × 144 |
| Feed/Panel | Small | 2 columns | 116.667 × 128 |
| Legacy | Small | 1 × 1 cell | 83 × 83 |
| Legacy | Square | 2 × 2 cells | 182 × 182 |
| Legacy | Full width | 4 columns | 380 × 217 ("Height follows content.") |

Sample construction: the panel has padding 16 horizontal / 32 vertical, a vertical gap of 16 between rows, and background
`Backgrounds/Canvas`. Cards are `#ffffffcc` (raw; equals `Backgrounds/Translucent/Secondary` light)
with radius `Corner Radius/24 Cards and Menus` and text `Labels/Primary`. Column overlays are `#ff5a1f12` (brand at 7%).

**Notes**
- No breakpoints, safe-area insets, status or nav bar heights, or tablet layouts are specified. Only
  the 412px compact width exists.
- Margins, gutters and padding in the samples are raw 16/32, not bound to Spacing variables.
- Small cards drawn at 116.667px in a 3-up row overflow 380px by 2px. The 2-column span is
  2×50+16 = 116px.
- The header uses library variables `main/canvas`, `main/foreground` and `content/800` instead of the local Color
  variables used in the other frames.

---

## 7. Icons (`59:907`)

Frame copy: "Icons are small SVG shapes, ranging from basic UI shapes to brand logos. Can use Lucide
Icon assets if icons are not included." (The frame layer is named "Colors_Light Mode".)

- **Icon set:** custom Taku icons, not Material Symbols. Component descriptions cite "Source: Taku Mobile OS"
  and link to source file `kFBJAfwVNt0jaPUeS0Fzwa`. The frame names Lucide as the fallback for missing icons.
- **Size:** one size only, **24 × 24** for all 44 component sets (160 variants). There are no 16 or 20px variants.
- **Style:** all shipped vectors are **filled outlines**. No downloaded SVG uses `stroke` attributes,
  so strokes are already expanded. `Expand and Collapse` describes a "2px stroke" design, which ships as an outline.
- **Naming in Figma:** component set = icon name (`Chevron`, `New Chat`, `File attachment`).
  Variant properties are `Color=Dark|Light|Brand` (`Saved`/`Share` use `White` instead of `Light`),
  plus `Direction=` (Chevron: Down/Up/Left/Right/Double; Arrow: Right/Left/Up/Down/Top Right),
  `Type=` (Pin/Saved: Line/Filled; Eye/Voice Mic: On/Off; Expand and Collapse: Expand/Collapse) and
  `Status=` (Switcher: Off/On; Checkbox: Unchecked/Disabled/Checked; Power: Low/Medium/High).
- **File naming used for the SVGs:** `<set>[-<direction|type|status>]-<color>` in kebab case. Examples:
  `chevron-down-dark`, `arrow-top-right-brand`, `eye-on-light`, `saved-line-white`, `power-low`,
  `switcher-on`. `WiFi` is saved as `wifi`.

### Colour bindings

| Variant colour | Bound variable (`Icon Context`, mode Default) | Resolves to (Light / Dark mode) |
|---|---|---|
| Dark | `Icon Context/Foreground` → `Icons/Primary` → `Labels/Primary` | #000000eb / #ffffffeb |
| Light / White | `Icon Context/Inverse` → `Backgrounds/Primary` | #ffffff / #1b1b1b |
| Brand | `Icon Context/Brand` → `Accents/Brand` | #ff5a1f |

`Icon Context` modes: **Primary Action**, where Foreground = `Icons/On Primary` (→ `Actions/Primary/Foreground` #ffffff / #1b1b1b)
and Inverse and Brand = `Actions/Primary/Foreground`. **Attention Action**, where Foreground = `Icons/On Attention`
(→ `Actions/Attention/Foreground` #1b1b1b) and Inverse and Brand = `Actions/Attention/Foreground`.
Component description: "Colors follow Icon Context variables. Default uses theme foreground; Primary
Action and Attention Action inherit their parent action foreground."

Exceptions:
- `More/Dark` and `Pause/Dark` use `Main/Foreground` #1b1b1b (library). `Pause/Light` uses
  `Actions/Primary/Foreground`. `Plus` has an extra layer bound to `Labels/Solid` / `Accents/Brand` /
  `Backgrounds/Primary`, and its SVG fill is #1B1B1B.
- `Power`: `Status/Low` (#ff5a1f), `Status/Warning` (#ffc53d), `Status/Positive` (#64ce74).
- `Switcher` (24×14 artwork): Off uses track `Separators/Default` #00000014 and knob `Backgrounds/Primary`. On uses
  track `Accents/Brand` and knob `Labels/Solid`.
- `Checkbox` (24×24, radius `rounded/md` = 6 from a library, backdrop blur 4px CSS / 8 Figma):
  Unchecked has a 2px border `Labels/Quaternary` #0000007a. Disabled has fill `Fills/Control Background` and an 18px minus glyph
  in `Dot Matrix/Trend/Opacity 24` #0000003d. Checked has fill `Icons/Default` #000000eb and an 18px check glyph
  in `Icon Context/Inverse`.

### Complete icon list (44 sets, 160 variants)

| Set (node) | Variants | Saved SVGs |
|---|---|---|
| Chevron (59:1499) | Dark/Light/Brand × Down, Up, Left, Right, Double | 15 `chevron-{down,up,left,right,double}-{dark,light,brand}` |
| Arrow (59:1543) | Dark/Light/Brand × Right, Left, Up, Down, Top Right | 15 `arrow-{right,left,up,down,top-right}-{…}` |
| Plus (61:328) | Dark, Light, Brand | 3 |
| Minus (61:292) | Dark, Light, Brand | 3 |
| Mic (61:270) | Dark, Light, Brand | 3 |
| Close (61:234) | Dark, Light | 2 |
| Edit (61:216) | Dark, Light | 2 |
| Check (61:398) | Dark, Light, Brand | 3 |
| New Chat (61:430) | Dark, Light, Brand | 3 |
| Switcher (62:3010) | Status Off, On | 2 `switcher-{off,on}` (24×14) |
| More (1725:1165) | Dark, Light | 2 |
| Trash (1729:1200) | Dark, Light | 2 |
| Checkbox (1748:116) | Unchecked, Disabled, Checked | 2 glyphs only: `checkbox-disabled-glyph`, `checkbox-checked-glyph` (18×18) |
| Settings (1753:350) | Dark, Light | 2 |
| Pin (1870:130) | Line Dark/Light/Brand, Filled Brand | 4 `pin-line-*`, `pin-filled-brand` |
| Saved (1908:141) | Line Dark/White/Brand, Filled Brand | 4 `saved-line-{dark,white,brand}`, `saved-filled-brand` |
| Share (1908:173) | Dark, White, Brand | 3 `share-{dark,white,brand}` |
| Search (1972:37) | Dark, Light, Brand | 3 |
| Internet (1976:97) | Dark, Light, Brand | 3 |
| Home (4100:25) | Dark, Light, Brand | 3 |
| Expand and Collapse (4100:40) | Collapse/Expand × Dark/Light/Brand | 6 `expand-and-collapse-{collapse,expand}-*` |
| AI (4100:73) | Dark, Light, Brand | 3 |
| Voice (4100:107) | Dark, Light, Brand | 3 |
| Locate (4100:122) | Dark, Light, Brand | 3 |
| Star Filled (4100:137) | Dark, Light, Brand | 3 (22.26×21.26 artwork) |
| WiFi (4100:213) | Dark, Light, Brand | 3 `wifi-*` |
| Lock (4121:21) | Dark, Light, Brand | 3 |
| Unlock (4121:33) | Dark, Light, Brand | 3 |
| Passenger (4121:45) | Dark, Light, Brand | 3 (16×18.5 artwork) |
| Clock (4121:69) | Dark, Light, Brand | 3 |
| Map (4121:81) | Dark, Light, Brand | 3 |
| Reply (4121:93) | Dark, Light, Brand | 3 |
| Video (4121:105) | Dark, Light, Brand | 3 |
| Voice Mic (4121:120) | On/Off × Dark/Light/Brand | 6 `voice-mic-{on,off}-*` |
| Copy (4121:141) | Dark, Light, Brand | 3 |
| Eye (4121:153) | On/Off × Dark/Light/Brand | 6 `eye-{on,off}-*` |
| Panels (4121:180) | Dark, Light, Brand | 3 |
| Camera (4121:201) | Dark, Light, Brand | 3 |
| Photos (4121:216) | Dark, Light, Brand | 3 |
| File attachment (4121:234) | Dark, Light, Brand | 3 `file-attachment-*` |
| Plugins (4121:246) | Dark, Light, Brand | 3 |
| Burger (4121:267) | Dark, Light, Brand | 3 |
| Pause (4158:7320) | Dark, Light | **none**: no SVG asset |
| Power (54773:2354) | Status Low, Medium, High | 3 `power-{low,medium,high}` |
| Logo (59:1119, brand logos) | Dark/Light × Full Horizontal (Square On/Off), Full Vertical, Icon (Square On/Off) | 10 `logo-*` |

### Downloaded SVGs

All files are in `system/design-system/icons/svg/`, downloaded unmodified from the get_design_context asset URLs.

- **167 files:** 155 icon variants, 2 checkbox glyphs and 10 logo variants.
- **147 icons are 24×24** (`viewBox 0 0 24 24`, `preserveAspectRatio="none"`).
- **Exceptions:** these SVGs contain only the inner artwork, so they must be placed at an offset inside a 24px box:
  - `passenger-*`: 16×18.5, placed at x 4, y 2.5.
  - `star-filled-*`: 22.264×21.261, placed at x 0.867, y 1.532.
  - `switcher-*`: 24×14, centred vertically (y 5).
  - checkbox glyphs: 18×18, centred (offset 3,3).
- **Logos:** native sizes 393.452×100, 280.096×247.087, 160×160, and 363.157×99.621 for the inner frame of "Full Horizontal Square=Off". That variant is drawn at (16.71, 30.19) inside a 396×160 frame.
- **Colours are baked in as resolved light-mode values:**
  - Dark: `fill="black" fill-opacity="0.92"`.
  - Light: `white`.
  - Brand: `#FF5A1F`.
  - Exceptions: plus-dark and more-dark use `#1B1B1B`. Dark logos also use `#16140F`.
  - To theme them, map these fills to `currentColor` or the Icon Context tokens at build time. The files on disk are unmodified.
- **AI, Passenger and Star Filled clip masks:** the generated code wraps these icons in a clip-path mask. The mask is a plain full 24×24 rectangle, so it has no visual effect and was not saved.
- **Not available as SVG:**
  - `Pause` is a CSS shape: a 16×16 rounded rectangle at inset 4px, radius `Corner Radius/04 Minimal`, fill `Main/Foreground` / `Actions/Primary/Foreground`. Visually it is a "stop" square.
  - The Checkbox container (border, fill and radius) is CSS. Only its glyphs are SVG.

### Icons from the Memory boards (12)

The library frame has no glyph for these, so they come from the Memory page (`2828:7651`) of the Taku Mobile
OS file. Each has one `-dark` SVG. Its masters are mostly 2px strokes; the SVGs here hold the same lines as
filled outlines, as in the rest of the set, and every line is 2px.

| Icon | Master | Changed |
|---|---|---|
| `folder`, `note`, `link`, `calendar`, `cart`, `restaurant`, `code` | `2834:1561`, `1557`, `1564`, `1571`, `1607`, `1612`, `1626` | outlined |
| `bell` | `2930:7500` | outlined |
| `person` | `2934:14799` | outlined |
| `shield` | `2898:6801` | outlined, line 1.8 to 2 |
| `chat` | in `2899:7151` | filled already; scaled 1.1 so its 1.82 line is 2 |
| `sync` | `2947:11858` | filled already; scaled 0.89 so its 2.25 line is 2 |

### Overlap with `system/agent-app/src/theme/icons.json` (26 icons)

| icons.json | Figma equivalent |
|---|---|
| `arrow_left` | Arrow Left |
| `arrow_up` | Arrow Up |
| `arrow_up_right` | Arrow Top Right |
| `check` | Check |
| `chevron_down` | Chevron Down |
| `chevron_right` | Chevron Right |
| `close` | Close |
| `copy` | Copy |
| `expand` | Expand and Collapse / Expand |
| `minus` | Minus |
| `more` | More |
| `new_chat` | New Chat |
| `plus` | Plus |
| `settings` | Settings |
| `stop` | likely Pause (rounded square; no SVG) |
| `schedule` / `history` | possibly Clock |
| `location` | possibly Locate or Map |

That is 14 direct matches. The partial matches (`stop`, `schedule`/`history`, `location`) need a visual check.
No Figma equivalent: `bell`, `bolt`, `calendar`, `chat`, `check_circle`, `lightbulb`,
`notifications_off`, `refresh` (use Lucide per the frame guidance). Figma-only icons not in icons.json: Mic,
Edit, Trash, Search, Internet, Home, AI, Voice, Voice Mic, Star Filled, WiFi, Lock, Unlock, Passenger, Map,
Reply, Video, Eye, Panels, Camera, Photos, File attachment, Plugins, Burger, Pin, Saved, Share,
Switcher, Checkbox, Power, Chevron Up/Left/Double, Arrow Right/Down, Collapse.

**Notes**
- Several components say "Audit pending: no matching usage in the supplied source UI has been verified…
  do not treat this component as source-approved": Pin, Share, WiFi and Logo.
- The icons.json format strokes some paths (e.g. `new_chat` uses `stroke: currentColor, strokeWidth 2`),
  while the Figma icons are filled outlines. Geometry was not compared path-by-path.
- On the canvas, the specimen frames for Pause and Power are misnamed "Burger component set". This is cosmetic.
