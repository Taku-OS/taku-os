# `taku-ui` (`v1.0.0`)

TakuOS foundation component library for on-device compiled NSH TSX projects.

Import directly from `"taku-ui"` (resolved from the fixed on-device dependency set; no package installation required):

```tsx
import {
  TAKU_UI_VERSION,
  TakuTokens,
  TakuSurface,
  TakuCard,
  TakuButton,
  TakuChip,
  TakuBadge,
  TakuInput,
  TakuTabs,
  TakuDialog,
  TakuSectionHeader,
  TakuKeyValue,
  TakuDivider,
  TakuEmptyState,
  TakuSwitch,
  TakuSlider,
  TakuProgress,
} from "taku-ui";
```

## Conventions
- Built on `nsh/base` controls (`Button`, `Input`, `Tabs`, `Tab`, `Dialog`, `Switch`, `Slider`, `Progress`), preserving focus traversal, keyboard interaction, disabled states, and TalkBack semantics.
- Applies TakuOS semantic design tokens (`Tokens.kt` / `Theme.kt`) for canvas (`#E3E3E3`), surfaces (`#FFFFFF`, `#F1F1F3`), foreground (`#1B1B1B`), brand accent (`#FF5A1F`), positive (`#64CE74`), and destructive (`#CF343E`).
- Prefer `taku-ui` controls for standard UI chrome, and combine freely with custom NSH primitives (`View`, `Text`, `Canvas`, `List`, `Scroll`, gestures, animation, `nsh/base/plot`, `Editor`, `RichEditor`) for task-specific visualizations and interactions.
- **Entry point MUST call `mount(App);`** at the end of `App.tsx` (exporting default without `mount(App)` renders blank).
- **Signals:** read with `s()`, write with `s.set(next)` or `s.update(fn)` — never `.value` or React `useState`.
- **Host bridge:** import `{ host }` from `"nsh"` (not `"nsh/host"`).
- **Charts (`nsh/base/plot`):** `<Bar>` requires `xScale={{ type: "band", paddingInner: 0.3, paddingOuter: 0.2 }}` and `yScale={{ type: "linear", domain: [lo, hi] }}` on `<Plot>`.
- **Virtualized lists (`<List each={rows}>`):** child callback receives an accessor `{(item) => <Text>{item().label}</Text>}`.

## Minimal Starter (`App.tsx`)

```tsx
import { host, mount, signal, Text, View } from "nsh";
import { TakuBadge, TakuButton, TakuCard, TakuSurface } from "taku-ui";

function App() {
  const unit = signal<"F" | "C">("F");
  const temp = () => (unit() === "F" ? "58°F" : "14°C");
  void host.call("taku.state", { state: { unit: unit() }, operations: [] });
  return (
    <TakuSurface>
      <TakuCard title="San Francisco" subtitle="Today" trailing={<TakuBadge label={unit()} tone="brand" />}>
        <Text style={{ fontSize: 32, fontWeight: "700" }}>{temp()}</Text>
        <TakuButton
          label={unit() === "F" ? "Switch to °C" : "Switch to °F"}
          variant="brand"
          onPress={() => unit.set(unit() === "F" ? "C" : "F")}
        />
      </TakuCard>
    </TakuSurface>
  );
}

mount(App);
```
