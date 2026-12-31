import { host, List, mount, signal, Text, View } from "nsh";
import { createRichEditor, Editor, RichEditor, StarterKit } from "nsh/base";
import { Bar, Grid, Plot, PlotAxis } from "nsh/base/plot";
import { availableLocales, setLocale, t } from "nsh/i18n";
import {
  TakuBadge,
  TakuButton,
  TakuCard,
  TakuSurface,
  TakuTabs,
  TakuTokens,
} from "taku-ui";
import spaceGrotesk from "./fonts/space_grotesk_regular.ttf";

const CHART_DATA = [
  { day: "Mon", value: 42 },
  { day: "Tue", value: 68 },
  { day: "Wed", value: 55 },
  { day: "Thu", value: 84 },
  { day: "Fri", value: 73 },
];

const LIST_ROWS = Array.from({ length: 120 }, (_, i) => ({
  id: i,
  label: `Row #${i + 1}`,
  metric: `${((i * 17) % 100) + 1}%`,
}));

function App() {
  const tab = signal<string>("plot");
  const locale = signal<string>("en");
  const codeText = signal<string>(
    `function allocate(hours: number) {\n  return Math.max(0, hours * 60);\n}\n`,
  );
  const richSession = createRichEditor({
    extensions: [StarterKit],
    content: "# Stage B Rich Document\n\n- **Native** Rust editor\n- *Offline* TakuOS NSH runtime\n",
    format: "markdown",
  });
  const richRevision = signal<number>(richSession.revision);
  richSession.on("revision", ({ revision }) => richRevision.set(revision));

  const publishState = () => {
    void host.call("taku.state", {
      state: {
        tab: tab(),
        locale: locale(),
        locales: availableLocales(),
        chartPoints: CHART_DATA.length,
        listCount: LIST_ROWS.length,
        codeLength: codeText().length,
        richRevision: richRevision(),
        customFontLoaded: Boolean(spaceGrotesk),
      },
      operations: [
        { id: "setTab", description: "Switch tab (plot|editor|rich|list)" },
        { id: "setLocale", description: "Switch active locale (en|zh-CN)" },
      ],
    });
  };

  host.on("taku.operation", (req: { requestId: string; operationId: string; args?: Record<string, unknown> }) => {
    if (req.operationId === "setTab") {
      tab.set(String(req.args?.tab ?? "plot"));
      publishState();
      void host.call("taku.op.result", { ok: true, requestId: req.requestId, tab: tab() });
      return;
    }
    if (req.operationId === "setLocale") {
      const next = String(req.args?.locale ?? "en");
      locale.set(next);
      setLocale(next);
      publishState();
      void host.call("taku.op.result", { ok: true, requestId: req.requestId, locale: next, title: t("title") });
      return;
    }
    void host.call("taku.op.result", { ok: false, requestId: req.requestId, code: "UNKNOWN_OP" });
  });

  publishState();

  return (
    <TakuSurface padding={12} gap={10}>
      <TakuCard
        title={t("title")}
        subtitle={t("subtitle")}
        trailing={<TakuBadge label={locale()} tone="brand" />}
      >
        <View style={{ flexDirection: "row", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
          <Text style={{ fontFamily: spaceGrotesk, fontSize: 16, color: TakuTokens.colors.brand }}>
            Space Grotesk Custom Font · 2026
          </Text>
          <TakuButton
            label={t("switchLang")}
            variant="secondary"
            compact
            onPress={() => {
              const next = locale() === "en" ? "zh-CN" : "en";
              locale.set(next);
              setLocale(next);
              publishState();
            }}
          />
        </View>

        <TakuTabs
          items={[
            { id: "plot", label: t("tabPlot") },
            { id: "editor", label: t("tabEditor") },
            { id: "rich", label: t("tabRich") },
            { id: "list", label: t("tabList") },
          ]}
          value={tab()}
          onChange={(next) => {
            tab.set(next);
            publishState();
          }}
        />

        {tab() === "plot" ? (
          <View style={{ height: 180, paddingTop: 8 }}>
            <Plot
              data={CHART_DATA}
              xScale={{ type: "band", paddingInner: 0.3, paddingOuter: 0.2 }}
              yScale={{ type: "linear", domain: [0, 100] }}
              style={{ flex: 1 }}
            >
              <Grid y={[25, 50, 75, 100]} />
              <Bar value="value" cornerRadii={4} style={{ fill: TakuTokens.colors.brand }} />
              <PlotAxis placement="bottom" format={(_, i) => CHART_DATA[i]?.day ?? ""} />
              <PlotAxis placement="left" tickValues={[0, 25, 50, 75, 100]} />
            </Plot>
          </View>
        ) : null}

        {tab() === "editor" ? (
          <View style={{ height: 180, borderRadius: 10, overflow: "hidden", borderWidth: 1, borderColor: TakuTokens.colors.strokeHairline }}>
            <Editor
              defaultValue={codeText()}
              language="typescript"
              lineNumbers={true}
              softWrap={true}
              onChange={({ value }) => {
                codeText.set(value);
                publishState();
              }}
              style={{ flex: 1 }}
            />
          </View>
        ) : null}

        {tab() === "rich" ? (
          <View style={{ height: 180, borderRadius: 10, overflow: "hidden", borderWidth: 1, borderColor: TakuTokens.colors.strokeHairline }}>
            <RichEditor
              editor={richSession}
              accessibilityLabel="Rich document editor"
              style={{ flex: 1 }}
            />
          </View>
        ) : null}

        {tab() === "list" ? (
          <View style={{ height: 220, gap: 6 }}>
            <Text style={{ fontSize: 12, color: TakuTokens.colors.textSecondary }}>
              {t("itemsCount", { count: LIST_ROWS.length })}
            </Text>
            <List
              each={LIST_ROWS}
              estimatedItemSize={36}
              style={{ flex: 1 }}
            >
              {(item) => (
                <View
                  style={{
                    flexDirection: "row",
                    justifyContent: "space-between",
                    paddingVertical: 8,
                    paddingHorizontal: 10,
                    borderBottomWidth: 1,
                    borderColor: TakuTokens.colors.strokeHairline,
                  }}
                >
                  <Text style={{ fontSize: 14, color: TakuTokens.colors.textPrimary }}>{item().label}</Text>
                  <Text style={{ fontSize: 14, fontWeight: "600", color: TakuTokens.colors.brand }}>{item().metric}</Text>
                </View>
              )}
            </List>
          </View>
        ) : null}
      </TakuCard>
    </TakuSurface>
  );
}

mount(App);
