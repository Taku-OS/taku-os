import { host, mount, signal, Text, View } from "nsh";
import {
  TakuBadge,
  TakuButton,
  TakuCard,
  TakuDivider,
  TakuSurface,
  TakuTokens,
} from "taku-ui";

interface EveningParams {
  heading?: string;
  title?: string;
  summary?: string;
  items?: string[];
  actions?: Record<string, { label?: string }>;
}

const rawParams = (host.params as EveningParams | undefined) ?? {};
const initialItems = Array.isArray(rawParams.items) && rawParams.items.length > 0
  ? rawParams.items
  : (rawParams.summary ? [rawParams.summary] : ["No evening items."]);

function App() {
  const page = signal(0);
  const pageSize = 3;
  const items = signal<string[]>(initialItems);
  const heading = signal<string>(rawParams.heading || "Tomorrow's brief");
  const subtitle = signal<string>(rawParams.title || `${initialItems.length} items`);
  const status = signal<string>("");

  const totalPages = () => Math.max(1, Math.ceil(items().length / pageSize));
  const currentSlice = () => items().slice(page() * pageSize, page() * pageSize + pageSize);

  const publishState = () => {
    host.call("taku.state", {
      state: {
        page: page(),
        totalPages: totalPages(),
        itemCount: items().length,
        status: status(),
      },
      operations: [
        { id: "setPage", description: "Switch brief page" },
        { id: "action", description: "Trigger feed card action" },
      ],
    });
  };

  host.on("taku.data", (payload: { data?: EveningParams }) => {
    const d = payload?.data;
    if (!d) return;
    if (Array.isArray(d.items) && d.items.length > 0) items.set(d.items);
    if (typeof d.heading === "string") heading.set(d.heading);
    if (typeof d.title === "string") subtitle.set(d.title);
    publishState();
  });

  host.on("taku.operation", (op: { requestId: string; operationId: string; args?: Record<string, unknown> }) => {
    if (op.operationId === "setPage") {
      const next = Math.max(0, Math.min(totalPages() - 1, Number(op.args?.page ?? 0)));
      page.set(next);
      publishState();
      host.call("taku.op.result", { requestId: op.requestId, ok: true, result: { page: next } });
      return;
    }
    host.call("taku.op.result", { requestId: op.requestId, ok: false, code: "UNKNOWN_OP" });
  });

  host.call("taku.ready", {
    state: { page: 0, totalPages: totalPages(), itemCount: items().length },
    operations: [
      { id: "setPage", description: "Switch brief page" },
      { id: "action", description: "Trigger feed card action" },
    ],
  });

  const triggerAction = (actionId: string, label: string) => {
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

  const hideLabel = rawParams.actions?.hide?.label || "Hide";
  const planLabel = rawParams.actions?.plan?.label || "Plan with Taku";

  return (
    <TakuSurface padding={12} gap={10}>
      <TakuCard
        title={heading()}
        subtitle={subtitle()}
        trailing={<TakuBadge label={`${items().length} items`} tone="brand" />}
      >
        <View style={{ gap: 8 }}>
          {currentSlice().map((line, idx) => (
            <View
              key={`${page()}-${idx}`}
              style={{
                flexDirection: "row",
                alignItems: "flex-start",
                gap: 8,
                paddingVertical: 4,
              }}
            >
              <Text style={{ fontSize: 14, fontWeight: "700", color: TakuTokens.colors.brand }}>
                {page() * pageSize + idx + 1}.
              </Text>
              <Text style={{ flex: 1, fontSize: 14, color: TakuTokens.colors.textPrimary }}>
                {line}
              </Text>
            </View>
          ))}
        </View>

        {totalPages() > 1 ? (
          <View style={{ flexDirection: "row", alignItems: "center", justifyContent: "space-between", marginTop: 4 }}>
            <TakuButton
              label="Prev"
              variant="ghost"
              compact
              disabled={page() <= 0}
              onPress={() => {
                page.set(Math.max(0, page() - 1));
                publishState();
              }}
            />
            <Text style={{ fontSize: 12, color: TakuTokens.colors.textTertiary }}>
              Page {page() + 1} of {totalPages()}
            </Text>
            <TakuButton
              label="Next"
              variant="ghost"
              compact
              disabled={page() >= totalPages() - 1}
              onPress={() => {
                page.set(Math.min(totalPages() - 1, page() + 1));
                publishState();
              }}
            />
          </View>
        ) : null}

        <TakuDivider />
        <View style={{ flexDirection: "row", gap: 8 }}>
          <View style={{ flex: 1 }}>
            <TakuButton label={hideLabel} variant="secondary" compact onPress={() => triggerAction("hide", hideLabel)} />
          </View>
          <View style={{ flex: 1 }}>
            <TakuButton label={planLabel} variant="brand" compact onPress={() => triggerAction("plan", planLabel)} />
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
