import { Canvas, host, mount, signal, Text, View } from "nsh";
import {
  TakuBadge,
  TakuButton,
  TakuCard,
  TakuChip,
  TakuDivider,
  TakuProgress,
  TakuSurface,
  TakuSwitch,
  TakuTokens,
} from "taku-ui";

interface SampleParams {
  app?: string;
  summary?: string;
  projectId?: string;
  state?: Record<string, unknown>;
}

const rawParams = (host.params as SampleParams | undefined) ?? {};
const SLEEP_BARS = [0.5, 0.78, 0.42, 0.71, 0.5, 0.35, 0.64, 0.78, 0.57, 0.28, 0.64, 0.5];
const TODO_ITEMS = ["Order food", "Prep meeting", "UI review", "Clean dishes"];

function App() {
  const appName = signal<string>(rawParams.app || "Taku Feed");
  const summary = signal<string>(rawParams.summary || "Live NSH card");
  const projectId = rawParams.projectId || "taku.sample.card";

  // Interactive per-card local state
  const playing = signal<boolean>(false);
  const locked = signal<boolean>(false);
  const drinkSize = signal<string>("tall");
  const doneMap = signal<Record<string, boolean>>({});
  const lastAction = signal<string>("");

  const publishState = () => {
    host.call("taku.state", {
      state: {
        projectId,
        app: appName(),
        playing: playing(),
        locked: locked(),
        drinkSize: drinkSize(),
        doneCount: Object.values(doneMap()).filter(Boolean).length,
        lastAction: lastAction(),
      },
      operations: [{ id: "toggle", description: "Toggle interactive card state" }],
    });
  };

  host.on("taku.data", (payload: { data?: SampleParams }) => {
    const d = payload?.data;
    if (!d) return;
    if (typeof d.app === "string") appName.set(d.app);
    if (typeof d.summary === "string") summary.set(d.summary);
    publishState();
  });

  host.call("taku.ready", {
    state: { projectId, app: appName() },
    operations: [{ id: "toggle", description: "Toggle interactive card state" }],
  });

  const fire = (actionId: string, label: string) => {
    lastAction.set(`${label}…`);
    publishState();
    host.call("taku.action", { actionId }).then(
      () => {
        lastAction.set(label);
        publishState();
      },
      (err: unknown) => {
        const msg = err instanceof Error ? err.message : String(err || "Action unavailable");
        lastAction.set(`Failed: ${msg}`);
        publishState();
      },
    );
  };

  const renderBody = () => {
    if (projectId.includes("weather")) {
      return (
        <View style={{ gap: 8 }}>
          <View style={{ flexDirection: "row", alignItems: "baseline", gap: 10 }}>
            <Text style={{ fontSize: 36, fontWeight: "700", color: TakuTokens.colors.textPrimary }}>23°</Text>
            <Text style={{ fontSize: 14, color: TakuTokens.colors.textSecondary }}>Halifax · Sunny</Text>
          </View>
          <Text style={{ fontSize: 13, color: TakuTokens.colors.textSecondary }}>{summary()}</Text>
        </View>
      );
    }
    if (projectId.includes("music")) {
      return (
        <View style={{ gap: 10 }}>
          <Text style={{ fontSize: 16, fontWeight: "700", color: TakuTokens.colors.textPrimary }}>365 · Charli xcx</Text>
          <Text style={{ fontSize: 13, color: TakuTokens.colors.textSecondary }}>{playing() ? "Playing now" : "Paused · brat"}</Text>
          <TakuButton
            label={playing() ? "Pause" : "Play"}
            variant="brand"
            compact
            onPress={() => {
              playing.set(!playing());
              fire("playPause", playing() ? "Playing" : "Paused");
            }}
          />
        </View>
      );
    }
    if (projectId.includes("sleep")) {
      return (
        <View style={{ gap: 10 }}>
          <View style={{ flexDirection: "row", justifyContent: "space-between", alignItems: "baseline" }}>
            <Text style={{ fontSize: 28, fontWeight: "700", color: TakuTokens.colors.textPrimary }}>8h 21m</Text>
            <Text style={{ fontSize: 12, color: TakuTokens.colors.textTertiary }}>11:48 PM – 8:09 AM</Text>
          </View>
          <Canvas
            style={{ width: "100%", height: 52 }}
            draw={(cx, { width, height }) => {
              cx.clearRect(0, 0, width, height);
              const gap = 4;
              const bw = Math.max(4, (width - gap * (SLEEP_BARS.length - 1)) / SLEEP_BARS.length);
              SLEEP_BARS.forEach((v, idx) => {
                const bh = Math.max(6, Math.round(v * (height - 4)));
                cx.fillStyle = idx % 3 === 0 ? TakuTokens.colors.brand : TakuTokens.colors.foreground;
                cx.fillRect(idx * (bw + gap), height - bh, bw, bh);
              });
            }}
          />
        </View>
      );
    }
    if (projectId.includes("car") || projectId.includes("tesla")) {
      const pct = projectId.includes("tesla") ? 0.31 : 0.82;
      const pctLabel = projectId.includes("tesla") ? "31%" : "82%";
      return (
        <View style={{ gap: 10 }}>
          <View style={{ flexDirection: "row", justifyContent: "space-between", alignItems: "center" }}>
            <Text style={{ fontSize: 24, fontWeight: "700", color: TakuTokens.colors.textPrimary }}>{pctLabel}</Text>
            <TakuBadge label={projectId.includes("tesla") ? "Low battery" : "Parked"} tone={projectId.includes("tesla") ? "destructive" : "positive"} />
          </View>
          <TakuProgress value={pct} />
          <Text style={{ fontSize: 13, color: TakuTokens.colors.textSecondary }}>{summary()}</Text>
        </View>
      );
    }
    if (projectId.includes("home-lock")) {
      return (
        <View style={{ flexDirection: "row", alignItems: "center", justifyContent: "space-between", gap: 12 }}>
          <View style={{ flex: 1, gap: 4 }}>
            <Text style={{ fontSize: 15, fontWeight: "600", color: TakuTokens.colors.textPrimary }}>
              {locked() ? "House locked" : "Lock my house"}
            </Text>
            <Text style={{ fontSize: 12, color: TakuTokens.colors.textSecondary }}>{summary()}</Text>
          </View>
          <TakuSwitch
            value={locked()}
            onChange={(next: boolean) => {
              locked.set(next);
              if (next) fire("lock", "Lock requested");
              else publishState();
            }}
          />
        </View>
      );
    }
    if (projectId.includes("todo")) {
      return (
        <View style={{ gap: 6 }}>
          {TODO_ITEMS.map((item) => {
            const checked = Boolean(doneMap()[item]);
            return (
              <TakuChip
                key={item}
                label={checked ? `✓ ${item}` : item}
                selected={checked}
                onPress={() => {
                  doneMap.set({ ...doneMap(), [item]: !checked });
                  publishState();
                }}
              />
            );
          })}
        </View>
      );
    }
    if (projectId.includes("starbucks")) {
      const prices: Record<string, string> = { tall: "$5.50", grande: "$6.05", venti: "$6.45" };
      return (
        <View style={{ gap: 10 }}>
          <Text style={{ fontSize: 14, color: TakuTokens.colors.textPrimary }}>
            Iced Latte · {prices[drinkSize()] ?? "$5.50"}
          </Text>
          <View style={{ flexDirection: "row", gap: 6 }}>
            {(["tall", "grande", "venti"] as const).map((sz) => (
              <TakuChip
                key={sz}
                label={sz[0].toUpperCase() + sz.slice(1)}
                selected={drinkSize() === sz}
                onPress={() => {
                  drinkSize.set(sz);
                  publishState();
                }}
              />
            ))}
          </View>
          <TakuButton
            label={`Order ${drinkSize()} (${prices[drinkSize()] ?? "$5.50"})`}
            variant="brand"
            compact
            onPress={() => fire("orderNow", `Order ${drinkSize()}`)}
          />
        </View>
      );
    }
    return (
      <View style={{ gap: 8 }}>
        <Text style={{ fontSize: 14, color: TakuTokens.colors.textPrimary }}>{summary()}</Text>
      </View>
    );
  };

  return (
    <TakuSurface padding={12} gap={8}>
      <TakuCard title={appName()} trailing={<TakuBadge label="NSH" tone="neutral" />}>
        {renderBody()}
        {lastAction() ? (
          <>
            <TakuDivider />
            <Text style={{ fontSize: 12, color: TakuTokens.colors.textTertiary }}>
              {lastAction()}
            </Text>
          </>
        ) : null}
      </TakuCard>
    </TakuSurface>
  );
}

mount(App);
