import { signal, Text, View, Image, host } from "nsh";
import { TakuBadge, TakuButton, TakuCard, TakuChip, TakuInput, TakuSurface } from "taku-ui";
import { HeaderBanner } from "./components/HeaderBanner";
import { createCounterStore } from "./state/counter";
import badgeIcon from "./assets/taku-mark.svg";

interface LazySectionModule {
  formatSummary: (count: number, note: string) => string;
}

export function App() {
  const store = createCounterStore(1);
  const note = signal((host.params as { initialNote?: string } | null)?.initialNote ?? "On-device compiled");
  const lazySummary = signal("Not loaded");
  const liveDataRevision = signal(0);
  const remoteMessage = signal("Waiting for host data");

  const reportState = () => {
    void host.call("taku.state", {
      stateRevision: store.count() + liveDataRevision(),
      state: {
        count: store.count(),
        note: note(),
        lazySummary: lazySummary(),
        remoteMessage: remoteMessage(),
      },
      operations: [
        { id: "increment", description: "Increment counter", args: { delta: "number?" } },
        { id: "setNote", description: "Update note text", args: { text: "string" } },
        { id: "loadLazy", description: "Load lazy dynamic import module", args: {} },
      ],
    });
  };

  const loadLazy = async () => {
    const mod = (await import("./lazy/DetailSection")) as LazySectionModule;
    lazySummary.set(mod.formatSummary(store.count(), note()));
    reportState();
  };

  host.on("taku.data", (payload: { dataRevision?: number; data?: { message?: string } }) => {
    if (typeof payload?.dataRevision === "number") liveDataRevision.set(payload.dataRevision);
    if (typeof payload?.data?.message === "string") remoteMessage.set(payload.data.message);
    reportState();
  });

  host.on("taku.operation", (req: { requestId: string; operationId: string; args?: Record<string, unknown> }) => {
    if (req.operationId === "increment") {
      const delta = typeof req.args?.delta === "number" ? req.args.delta : 1;
      store.add(delta);
      reportState();
      void host.call("taku.op.result", { ok: true, requestId: req.requestId, count: store.count() });
    } else if (req.operationId === "setNote") {
      note.set(String(req.args?.text ?? ""));
      reportState();
      void host.call("taku.op.result", { ok: true, requestId: req.requestId, note: note() });
    } else if (req.operationId === "loadLazy") {
      void loadLazy().then(() => {
        void host.call("taku.op.result", { ok: true, requestId: req.requestId, lazySummary: lazySummary() });
      });
    } else {
      void host.call("taku.op.result", { ok: false, requestId: req.requestId, code: "UNKNOWN_OPERATION" });
    }
  });

  void host.call("taku.ready", {
    stateRevision: 1,
    state: { count: store.count(), note: note(), lazySummary: lazySummary(), remoteMessage: remoteMessage() },
    operations: [
      { id: "increment", description: "Increment counter", args: { delta: "number?" } },
      { id: "setNote", description: "Update note text", args: { text: "string" } },
      { id: "loadLazy", description: "Load lazy dynamic import module", args: {} },
    ],
  });

  return (
    <TakuSurface>
      <HeaderBanner title="Taku NSH Stage A" badge="v0.10.1" />
      <TakuCard title="Multi-file + Dynamic Import + Assets" subtitle={remoteMessage()}>
        <View class="flex-row items-center gap-3">
          <Image src={badgeIcon} style={{ width: 32, height: 32 }} accessibilityLabel="Taku emblem" />
          <TakuBadge label={`Count ${store.count()}`} tone="brand" />
          <TakuChip label={lazySummary()} selected={lazySummary() !== "Not loaded"} onPress={loadLazy} />
        </View>
        <TakuInput label="Live Note" value={note()} onChange={(v) => { note.set(v); reportState(); }} placeholder="Type a note..." />
        <View class="flex-row gap-2">
          <TakuButton label="+1" variant="brand" compact onPress={() => { store.add(1); reportState(); }} />
          <TakuButton label="Load Lazy Module" variant="secondary" compact onPress={loadLazy} />
          <TakuButton label="Disabled" variant="secondary" compact disabled />
        </View>
      </TakuCard>
    </TakuSurface>
  );
}

import { mount } from "nsh";
mount(App);
