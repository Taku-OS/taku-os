import { host, mount, signal, Text, View } from "nsh";
import {
  TakuBadge,
  TakuButton,
  TakuCard,
  TakuDivider,
  TakuSurface,
  TakuTokens,
} from "taku-ui";

interface MessageParams {
  sender?: string;
  message?: string;
  say?: string;
  summary?: string;
  kind?: string;
  actions?: Record<string, { label?: string }>;
}

const rawParams = (host.params as MessageParams | undefined) ?? {};

function App() {
  const sender = signal<string>(rawParams.sender || "Message");
  const incoming = signal<string>(rawParams.message || "");
  const say = signal<string>(rawParams.say || rawParams.summary || "Memory follow-up");
  const kind = signal<string>((rawParams.kind || "NOTICE").toUpperCase());
  const status = signal<string>("");

  const publishState = () => {
    host.call("taku.state", {
      state: { sender: sender(), kind: kind(), status: status() },
      operations: [{ id: "action", description: "Invoke card action" }],
    });
  };

  host.on("taku.data", (payload: { data?: MessageParams }) => {
    const d = payload?.data;
    if (!d) return;
    if (typeof d.sender === "string") sender.set(d.sender);
    if (typeof d.message === "string") incoming.set(d.message);
    if (typeof d.say === "string") say.set(d.say);
    if (typeof d.kind === "string") kind.set(d.kind.toUpperCase());
    publishState();
  });

  host.call("taku.ready", {
    state: { sender: sender(), kind: kind() },
    operations: [{ id: "action", description: "Invoke card action" }],
  });

  const secondaryId = rawParams.actions?.open ? "open" : "hide";
  const secondaryLabel = rawParams.actions?.[secondaryId]?.label || (secondaryId === "open" ? "Open app" : "Hide");
  const primaryLabel = rawParams.actions?.go?.label || (kind() === "NOTICE" ? "Ask Taku" : "Reply");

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
        title="Taku Memory"
        subtitle={`From ${sender()}`}
        trailing={
          kind() === "CONFLICT" ? (
            <TakuBadge label="Conflict" tone="destructive" />
          ) : kind() === "REQUEST" ? (
            <TakuBadge label="Request" tone="brand" />
          ) : (
            <TakuBadge label="Reminder" tone="neutral" />
          )
        }
      >
        {incoming() ? (
          <View
            style={{
              backgroundColor: TakuTokens.colors.surfaceSecondary,
              borderRadius: TakuTokens.radius.md,
              padding: 12,
              gap: 4,
            }}
          >
            <Text style={{ fontSize: 12, fontWeight: "600", color: TakuTokens.colors.textTertiary }}>
              {sender()}
            </Text>
            <Text style={{ fontSize: 13, color: TakuTokens.colors.textSecondary }}>
              {incoming()}
            </Text>
          </View>
        ) : null}

        <Text style={{ fontSize: 15, fontWeight: "600", color: TakuTokens.colors.textPrimary }}>
          {say()}
        </Text>

        <TakuDivider />
        <View style={{ flexDirection: "row", gap: 8 }}>
          <View style={{ flex: 1 }}>
            <TakuButton
              label={secondaryLabel}
              variant="secondary"
              compact
              onPress={() => trigger(secondaryId, secondaryLabel)}
            />
          </View>
          <View style={{ flex: 1 }}>
            <TakuButton
              label={primaryLabel}
              variant="brand"
              compact
              onPress={() => trigger("go", primaryLabel)}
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
