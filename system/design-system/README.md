# Taku design system

One source for the colors, type, spacing, radii, effects, icons, fonts and base components of
every Taku app and system surface, in light and dark. The values come from the Figma file
[Taku Mobile Design System 2026](https://www.figma.com/design/QTAdyYw1weemFA7poVerNY/Taku-Mobile-Design-System-2026?node-id=0-1&m=dev)
(32 frames, indexed in Linear TAKU-577); `spec/` records what each frame specifies.

| Path | What it is |
|---|---|
| `tokens/taku.tokens.json` | **The token source.** W3C Design Tokens (2025.10). Two layers: `palette` (base colors) and semantic roles (`color.labels.primary`); a role's `$value` is light, `$extensions["ai.taku.modes"].dark` dark. Each token names its Figma variable in `$extensions["ai.taku.figma"]`. |
| `fonts.json`, `res/font/`, `licenses/` | The bundled faces (Hanken Grotesk 400/500/600, Space Grotesk, Noto Sans SC, JetBrains Mono), one copy for every platform, with their licenses. |
| `icons/svg/`, `icons/icons.json` | Figma's icon exports and the 71 monochrome glyphs made from them (`scripts/import-icons.py`). |
| `generated/` | Code for each platform, generated from the above. Never edit it. |
| `../nsh-genui/assets/taku-ui/tokens.json`, `icons.json` | The theme and the glyphs of the cards an agent writes on the phone (`taku-ui`), generated with the rest. Never edit them. |
| `android/src/org/agentos/design/` | Android components (Kotlin, callable from Java). |
| `android/glass/org/agentos/design/glass/` | The liquid glass renderer and Figma corner smoothing, depending only on the platform: the Kotlin components and the React Native app (`modules/taku-agent`) both compile it. |
| `../agent-app/src/design-system/` | React Native components. They live in the React Native package so they resolve its `react-native`. |
| `spec/` | Per-frame specifications read from Figma, with open questions for design. |

## Using it

**React Native** (`system/agent-app`):

```tsx
import {Button, ListGroup, ListRow, TakuThemeProvider, useTakuTheme} from '../design-system';

const {colors} = useTakuTheme();            // follows the system light/dark setting
<ListGroup title="Settings">
  <ListRow label="Voice" value="Luna" onPress={open} />
  <ListRow type="toggle" label="Voice replies" selected={on} onValueChange={setOn} />
</ListGroup>
<Button label="Continue" hierarchy="attention" icon="arrowRight" />
```

Components: `Button`, `IconButton`, `FloatingControl`, `Toggle`, `TextField`, `SearchField`,
`ListGroup`, `ListRow` (nav, info, toggle, select, secret, action, destructive, external), `Divider`,
`StatusIndicator`, `MenuItem`, `PopupMenu`, `Toast`, `Dialog`, `BottomSheet`, `Scrim`,
`GlassSurface`, `FrostedSurface`, `SmoothSurface`, `SmoothShape`, `WindowBlur`, `Header`,
`GestureIndicator`, `TakuText`, `TakuIcon`, and for settings `AccountCard` (Figma Mobile / Account), `Meter`
(a usage bar), `SkeletonRow` (a loading row as tall as the row it stands for) and `EmptyState`. `ListRow`
takes a trailing `status` (StatusIndicator) and `noteTone`; a `BottomSheet` scrolls content taller than
about half the window. React Native only so far. Tokens: `colors.light|dark`, `text`, `space`, `radius`,
`shape`, `size`, `opacity`, `shadow` (for `boxShadow`), `blur`, `glass`.
`<TakuThemeProvider appearance="dark">` pins an appearance below it. Glass and frosted surfaces blur
what is behind them by default: on Android through the native `TakuGlassView` (the shared
renderer, below), on web through CSS `backdrop-filter`. A `Modal` is its own window, so `Dialog`
and `BottomSheet` frost the app behind them with the window (`<Scrim window />`). See every component
in both appearances at `npm run gallery` → `/components?design=light` or `?design=dark`.

**Kotlin and Java** (`org.agentos.design`):

```kotlin
val colors = TakuTheme.colors(view)                         // light or dark for this view
TakuTheme.text(label, TakuText.BODY_16_24, colors.labelsPrimary)
val group = TakuListGroup(context).apply { setTitle("Settings") }
group.addRow(TakuListRow(context).apply { setLabel("Voice"); setValue("Luna") })
TakuDialog(context).apply {
    setContent("Delete chat?", "This cannot be undone.", "Cancel", "Delete", { delete() }, destructive = true)
}.show()
```

Views: `TakuButton`, `TakuIconButton`, `TakuFloatingControl` (glass, solid or the dark primary "+"),
`TakuToggle`, `TakuCheckBox`, `TakuRadioButton`, `TakuSegmentedControl`, `TakuFilterBar` and
`TakuFilterChip`, `TakuTextField` (one line or `multiline`), `TakuSearchField`, `TakuListGroup`,
`TakuListRow`, `TakuDivider`, `TakuStatusIndicator`, `TakuContentCard`, `TakuAvatar`, `TakuEmptyState`,
`TakuMenuItem`, `TakuHeader` (one or two trailing controls, each with an optional brand dot) and
`TakuGlassView`. Windows: `TakuPopupMenu`, `TakuToast` (with an optional `TakuToastAction`), `TakuDialog`
(`setContent` for a message, `setCustomContent` for fields or a card), `TakuBottomSheet` and `TakuDrawer`.
What moves between two states eases from where it is, so a second tap turns it around, and lands at once
when animations are off. A drag toward the start edge closes the drawer with the finger, and letting go
carries its speed on.

Java uses the same API (`TakuTheme.colors(view).labelsPrimary`, `new TakuButton(context)`);
`tests/android/JavaCaller.java` compiles every component from Java. Components restyle on attach
and on configuration change, so they switch with the system appearance;
`TakuTheme.setAppearance(view, DARK)` pins a subtree. Glass is `TakuGlassDrawable(host, preset,
surface, colors, radiusDp)` as a background or a `TakuGlassView` container; `TakuShapes.fill`
draws smoothed-corner fills. Dialogs and sheets use the window's dim and, where the device allows
cross-window blur, real backdrop blur. `TakuBottomSheet` stays above the keyboard, and its content
scrolls when the room left is too short. XML layouts can use the generated
resources: `@color/taku_ds_labels_primary` (with `values-night`), `@dimen/taku_ds_space_standard`,
`@style/TextAppearance.Taku.Body.16`, `@drawable/taku_ic_chevron_right` (tint it).

**Jetpack Compose**: there is no Compose build in the tree yet; wrap a component in `AndroidView`
and read colors and sizes from `TakuColors`, `TakuSpace`, `TakuRadius` and `TakuText`.

**NSH cards** (`system/nsh-genui`): `taku-ui` and every card read the tokens as an NSH theme, in
shadcn/ui's roles (`bg-card`, `text-muted-foreground`, `bg-accent` for the attention color) and
under their own names (`text-labels-secondary`, `p-(--space-standard)`, `token("chart-1")`).
`NSH_ROLES` in `scripts/generate.py` says which token each role is.

**WebView**: link `generated/tokens.css`; it sets `--taku-*` variables for light, switches to dark
with `prefers-color-scheme`, and `data-taku-theme="light|dark"` on `<html>` pins one.

### How each build links it

| Consumer | How |
|---|---|
| Agent app (React Native) | Relative imports of `src/design-system` and `../design-system/generated`; Metro watches `system/design-system`; `app.json` embeds `res/font`. `image/agent_ui.py` pins the bundled design-system files with the APK's sources. |
| Assistant (`system/assistant/build.sh`) | Compiles `res/` and `generated/android/res` as aapt2 overlays and the Kotlin sources with its own. |
| SystemUI, Launcher and other platform modules (Soong) | Add `static_libs: ["taku-design-system"]` (`Android.bp` here, an `android_library`). Its resources merge into the module and resolve under the module's package, which is why the components load fonts and icons by name. SystemUI and Launcher code arrives through the exact-version patches in `system/island`, `system/lockscreen` and `image/apply-*-patches.py`: the patch that moves a surface onto the library also adds the dependency to that module's `Android.bp`. |
| NSH cards (`system/nsh-genui`) | The generated theme ships in the app's assets beside `taku-ui`. The compiler checks a card's classes against it and the render host sets it on every `NshView`, with the faces of `res/font`, which both builds of the app copy into its assets. |

## Changing the design system

1. Change the variable in Figma, then the matching token in `tokens/taku.tokens.json` (the
   `ai.taku.figma` name says which). New icons: export the SVGs into `icons/svg/` and run
   `python3 scripts/import-icons.py`.
2. Run `python3 scripts/generate.py` and commit the tokens with the regenerated `generated/`
   and `../nsh-genui/assets/taku-ui/tokens.json` and `icons.json`.
3. `npm run verify` fails when either does not match the tokens (`check:design-system`), and
   lists, without failing, new color literals that repeat a token so they can use it instead.
   Apps may still define their own style variables for values the design system does not have.
   `npm run check:design-system-android` compiles the Android library and a Java caller against
   `android.jar` and links its resources (it needs a JDK, the Android SDK and kotlinc).
   With Android SDK 36 and Gradle 9.4.1, `gradle -p tests/design-system-host --project-cache-dir
   "$PWD/out/design-system-gradle" testDebugUnitTest` runs the component tests in Robolectric.
   Use JDK 21 or newer for the Gradle test JVM. JDK 17 can compile the tests but cannot run
   Robolectric against SDK 36. On macOS, select an installed JDK before running Gradle with
   `export JAVA_HOME="$(/usr/libexec/java_home -v '21+')"`. If you use Android Studio's bundled
   JDK, set `export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"`.
   Check the selected version with `"$JAVA_HOME/bin/java" -version`.

## Liquid glass

Figma's GLASS effect (frost, refraction, depth, dispersion, light) is reproduced by one renderer,
`android/glass/.../LiquidGlass.kt` (Android 13+):

1. **Backdrop.** Before each frame it records into its own `RenderNode` everything drawn behind the
   glass in its window: the backgrounds of its ancestors and every sibling drawn before them, at
   their current scroll and transform, never the glass itself or anything above it. Glass can sit
   in scrolling content, inside or over other glass. When nothing changes, nothing is recorded.
2. **Frost.** A Gaussian blur of the backdrop at the preset's `glass.blur` (σ, the CSS radius).
3. **Lens.** An AGSL shader. Within `glass.depth` of the edge, the backdrop is read
   `refraction × depth × (1 − √(1 − (1 − x/depth)²))` further in along the edge's normal, so
   content is pulled in from inside and folded at the very edge, as in Figma's render. Red and blue
   read slightly nearer and farther (`glass.dispersion`).
4. **Light and fill.** The surface fill lies over the bent backdrop. The edges facing
   `glass.light-angle`, and more faintly the opposite ones, glow at `glass.light-intensity`. A 1dp
   rim brightens toward the light.
5. **Shape.** Everything is clipped to the smoothed outline (below).

**Circular glass controls** (Figma `4137:855` and `4137:864`) use the soft lens with its panel
glow and continuous rim disabled. `FloatingControlGlass` and `TakuFloatingControl` both use
`glass.floating-control` for the surface, tint gradient, inner edge, rim colors, width and fade.
The gradient follows `glass.light-angle` across the circle's diameter. Only the two ends catch
light. Light mode uses `shadow.base` for contrast against white. Chat reuses its header blur.
Change the shared tokens and regenerate to adjust all three sizes. Solid controls keep their
separate light fill in either appearance.

What it cannot do: read another window. Glass in a dialog or sheet window gets its frost from the
window (`TakuWindows.glass`, `WindowBackdrop`, `<Scrim window />`) and refracts only its own
window's content. `TakuPopupMenu.show` places the menu in the anchor's own window, over its
content (the root's top layer, modal to touch, Back and accessibility), so its glass frosts and
refracts the app behind it; it returns a `TakuShownMenu` to `dismiss()`. It stays inside the
window's visible area (clear of the system bars, cutout and keyboard): below the anchor, else above
it, else on the roomier side cut to fit, and the actions scroll when the menu is shorter than they
are (`TakuPopupMenu.placement`). A window shows one menu at a time; showing another closes the open
one first, so accessibility is restored exactly once. A panel window's background
blur did not reliably take effect, so where the root cannot hold the menu it opens in a panel window
with an opaque surface. The surface is translucent only where the glass frosts
(`TakuPopupMenu.frosted`: the host's window, hardware drawing, Android 13+). Placing
`TakuPopupMenu.content` in the host's window yourself works the same way. Views drawn outside the view
system (`SurfaceView`, video) show as empty behind glass. Before Android 13 and in software drawing, the fill and rim stand in.

## Corner smoothing

`shape.corner-smoothing` (0.6) is Figma's corner smoothing, reproduced exactly (Figma's squircle):
each corner is a cubic out of the edge, an arc of the radius through 90° × (1 − smoothing) and the
mirrored cubic, reaching (1 + smoothing) × radius along each edge. Where a side is too short,
smoothing shrinks, so pills and circles stay round. Android draws it with `SmoothCorners`
(fills, glass, outlines for clipping); React Native with `smoothRectPath` as SVG (`SmoothShape`,
`SmoothSurface`, glass on web). A view's own clip keeps plain corners of the same radius, which
contain the smoothed outline. A window blur region uses (1 + smoothing) × radius, which stays
inside it.

## Decisions where Figma is silent

These are recorded so every platform makes the same choice; the specs list each as a question for design.

- **Unbound sizes** (icon-button 32/40/48, toggle tracks, field 48, row 56, menu widths, dialog
  332, sheet 380) are tokens in `size`, marked as raw Figma values.
- **Touch targets**: controls under 48dp extend their hit area to 48 without changing their look.
- **States**: pressed is 0.8 opacity everywhere (Figma's buttons); disabled 0.4 (fields, rows, menu
  items) and 0.36 for a lone toggle (measured). Rows and popup menu items, which have no pressed
  state in Figma, use the same 0.8 feedback.
- **Glass** frost is the CSS radius, half of Figma's. The lens profile, the dispersion strength
  and the edge glow width (6dp) were matched by eye to Figma's glass samples. Figma's splay is not
  reproduced.
- **Overlay fills** that Figma stacks under one effect (control background under the popup
  surface) are composed into one color over the glass.
- **Floating control, Solid** stays light in both appearances, as Figma pins it.
- **Destructive button**: the dialogs' red confirmation is a fifth `Button` hierarchy.
- **Floating control, Primary** (Android) takes the primary action's colors, so it is dark in light and
  light in the dark.
- **Segments and filter chips** are 36 high and a drawer 320 wide (raw in the Memory boards of Taku Mobile
  OS, `2828:7651`); they are constants of those components, not tokens. In the dark a segment's thumb has
  the card's lit edge, since its fill nearly matches the track.
- **Radio button**: Figma has no component. It is the checkbox's size, and its ring thickens into the brand color.
- **Toast with an action** holds two lines, stays 5 seconds and longer where accessibility settings ask for it.
