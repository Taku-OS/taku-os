import { host, mount, signal, Text, View } from "nsh";
import {
  TakuBadge,
  TakuButton,
  TakuCard,
  TakuDivider,
  TakuKeyValue,
  TakuSurface,
  TakuTokens,
} from "taku-ui";

interface DiningParams {
  restaurantName?: string;
  scheduled?: string;
  seating?: string;
  photoUrl?: string;
}

const rawParams = (host.params as DiningParams | undefined) ?? {};

function App() {
  const restaurantName = signal<string>(rawParams.restaurantName || "Confirmed Reservation");
  const scheduled = signal<string>(rawParams.scheduled || "Upcoming booking");
  const seating = signal<string>(rawParams.seating || "");
  const status = signal<string>("");

  const publishState = () => {
    host.call("taku.state", {
      state: {
        restaurantName: restaurantName(),
        scheduled: scheduled(),
        seating: seating(),
        status: status(),
      },
      operations: [
        { id: "edit", description: "Open OpenTable reservation" },
        { id: "share", description: "Share reservation to group" },
      ],
    });
  };

  host.on("taku.data", (payload: { data?: DiningParams }) => {
    const d = payload?.data;
    if (!d) return;
    if (typeof d.restaurantName === "string") restaurantName.set(d.restaurantName);
    if (typeof d.scheduled === "string") scheduled.set(d.scheduled);
    if (typeof d.seating === "string") seating.set(d.seating);
    publishState();
  });

  host.call("taku.ready", {
    state: {
      restaurantName: restaurantName(),
      scheduled: scheduled(),
      seating: seating(),
    },
    operations: [
      { id: "edit", description: "Open OpenTable reservation" },
      { id: "share", description: "Share reservation to group" },
    ],
  });

  const trigger = (actionId: string, label: string) => {
    status.set(`Running: ${label}…`);
    publishState();
    host.call("taku.action", { actionId }).then(
      () => {
        status.set(`Done: ${label}`);
        publishState();
      },
      (err: unknown) => {
        const msg = err instanceof Error ? err.message : String(err || "Action unavailable");
        status.set(`Failed: ${msg}`);
        publishState();
      },
    );
  };

  return (
    <TakuSurface padding={12} gap={10}>
      <TakuCard
        title="OpenTable"
        subtitle="Reservation confirmed"
        trailing={<TakuBadge label="Confirmed" tone="positive" />}
      >
        <View
          style={{
            backgroundColor: TakuTokens.colors.surfaceSecondary,
            borderRadius: TakuTokens.radius.md,
            padding: 12,
            gap: 6,
          }}
        >
          <Text style={{ fontSize: 18, fontWeight: "700", color: TakuTokens.colors.textPrimary }}>
            {restaurantName()}
          </Text>
          <TakuKeyValue label="When" value={scheduled()} accent />
          {seating() ? <TakuKeyValue label="Seating" value={seating()} /> : null}
        </View>

        <TakuDivider />
        <View style={{ flexDirection: "row", gap: 8 }}>
          <View style={{ flex: 1 }}>
            <TakuButton
              label="Open OpenTable"
              variant="secondary"
              compact
              onPress={() => trigger("edit", "Open OpenTable")}
            />
          </View>
          <View style={{ flex: 1 }}>
            <TakuButton
              label="Share to group"
              variant="brand"
              compact
              onPress={() => trigger("share", "Share to group")}
            />
          </View>
        </View>
        {status() ? (
          <Text style={{ fontSize: 12, color: TakuTokens.colors.textSecondary }}>{status()}</Text>
        ) : null}
      </TakuCard>
    </TakuSurface>
  );
}

mount(App);
