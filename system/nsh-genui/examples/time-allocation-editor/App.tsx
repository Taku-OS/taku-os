import { Canvas, computed, host, mount, Scroll, signal, Text, View } from "nsh";
import {
  TakuBadge,
  TakuButton,
  TakuCard,
  TakuChip,
  TakuDivider,
  TakuKeyValue,
  TakuSlider,
  TakuSurface,
  TakuTabs,
  TakuTokens,
} from "taku-ui";

export interface AllocationTask {
  id: string;
  label: string;
  minutes: number;
  locked: boolean;
  color: string;
}

const TOTAL_DAY_MINUTES = 480; // 8-hour workday budget

const INITIAL_TASKS: AllocationTask[] = [
  { id: "deep", label: "Deep Work", minutes: 210, locked: false, color: "#FF5A1F" },
  { id: "review", label: "Design & Review", minutes: 120, locked: false, color: "#1B1B1B" },
  { id: "sync", label: "Team Sync", minutes: 90, locked: true, color: "#64CE74" },
  { id: "admin", label: "Inbox & Notes", minutes: 60, locked: false, color: "#4766FF" },
];

function redistribute(tasks: AllocationTask[], targetId: string, desired: number): AllocationTask[] {
  const target = tasks.find((t) => t.id === targetId);
  if (!target || target.locked) return tasks;

  const lockedSum = tasks.filter((t) => t.locked).reduce((acc, t) => acc + t.minutes, 0);
  const peers = tasks.filter((t) => !t.locked && t.id !== targetId);
  const minPerPeer = 15;
  const maxForTarget = Math.max(minPerPeer, TOTAL_DAY_MINUTES - lockedSum - peers.length * minPerPeer);
  const clamped = Math.max(minPerPeer, Math.min(maxForTarget, Math.round(desired / 5) * 5));
  const remainingForPeers = TOTAL_DAY_MINUTES - lockedSum - clamped;
  const currentPeerSum = peers.reduce((acc, t) => acc + t.minutes, 0);

  let allocated = 0;
  const peerNext = new Map<string, number>();
  peers.forEach((p, idx) => {
    if (idx === peers.length - 1) {
      peerNext.set(p.id, Math.max(minPerPeer, remainingForPeers - allocated));
    } else {
      const share =
        currentPeerSum > 0
          ? Math.round(((p.minutes / currentPeerSum) * remainingForPeers) / 5) * 5
          : Math.round((remainingForPeers / peers.length) / 5) * 5;
      const safe = Math.max(minPerPeer, share);
      allocated += safe;
      peerNext.set(p.id, safe);
    }
  });

  return tasks.map((t) => {
    if (t.id === targetId) return { ...t, minutes: clamped };
    if (peerNext.has(t.id)) return { ...t, minutes: peerNext.get(t.id)! };
    return t;
  });
}

function App() {
  const tasks = signal<AllocationTask[]>(INITIAL_TASKS.map((t) => ({ ...t })));
  const undoStack = signal<AllocationTask[][]>([]);
  const activeTab = signal("allocate");
  const revision = signal(1);

  const totalMinutes = computed(() => tasks().reduce((sum, t) => sum + t.minutes, 0));
  const lockedCount = computed(() => tasks().filter((t) => t.locked).length);

  const publishState = () => {
    revision.update((r) => r + 1);
    void host.call("taku.state", {
      stateRevision: revision(),
      state: {
        totalMinutes: totalMinutes(),
        lockedCount: lockedCount(),
        canUndo: undoStack().length > 0,
        activeTab: activeTab(),
        tasks: tasks(),
      },
      operations: [
        { id: "setMinutes", description: "Adjust task minutes and redistribute unlocked peers", args: { taskId: "string", minutes: "number" } },
        { id: "toggleLock", description: "Lock or unlock a task row", args: { taskId: "string" } },
        { id: "undo", description: "Undo last allocation edit", args: {} },
        { id: "reset", description: "Reset to default plan", args: {} },
      ],
    });
  };

  const applyMinutes = (taskId: string, minutes: number) => {
    const prev = tasks();
    const next = redistribute(prev, taskId, minutes);
    if (next === prev) return;
    undoStack.update((s) => [...s.slice(-19), prev]);
    tasks.set(next);
    publishState();
  };

  const toggleLock = (taskId: string) => {
    undoStack.update((s) => [...s.slice(-19), tasks()]);
    tasks.update((list) => list.map((t) => (t.id === taskId ? { ...t, locked: !t.locked } : t)));
    publishState();
  };

  const undo = () => {
    const stack = undoStack();
    if (stack.length === 0) return;
    const prev = stack[stack.length - 1];
    undoStack.set(stack.slice(0, -1));
    tasks.set(prev);
    publishState();
  };

  const reset = () => {
    undoStack.update((s) => [...s.slice(-19), tasks()]);
    tasks.set(INITIAL_TASKS.map((t) => ({ ...t })));
    publishState();
  };

  host.on("taku.operation", (req: { requestId: string; operationId: string; args?: Record<string, unknown> }) => {
    if (req.operationId === "setMinutes") {
      applyMinutes(String(req.args?.taskId ?? ""), Number(req.args?.minutes ?? 60));
      void host.call("taku.op.result", { ok: true, requestId: req.requestId, tasks: tasks() });
    } else if (req.operationId === "toggleLock") {
      toggleLock(String(req.args?.taskId ?? ""));
      void host.call("taku.op.result", { ok: true, requestId: req.requestId, tasks: tasks() });
    } else if (req.operationId === "undo") {
      undo();
      void host.call("taku.op.result", { ok: true, requestId: req.requestId, tasks: tasks() });
    } else if (req.operationId === "reset") {
      reset();
      void host.call("taku.op.result", { ok: true, requestId: req.requestId, tasks: tasks() });
    } else {
      void host.call("taku.op.result", { ok: false, requestId: req.requestId, code: "UNKNOWN_OPERATION" });
    }
  });

  publishState();

  return (
    <TakuSurface>
      <TakuCard
        title="Day Plan Allocation"
        subtitle={`${totalMinutes()} / ${TOTAL_DAY_MINUTES} min · ${lockedCount()} locked`}
        trailing={<TakuBadge label="8h Budget" tone="brand" />}
      >
        <TakuTabs
          items={[
            { id: "allocate", label: "Allocate" },
            { id: "summary", label: "Summary" },
          ]}
          value={activeTab()}
          onChange={(tab) => {
            activeTab.set(tab);
            publishState();
          }}
        />

        {/* Signal-driven custom Canvas timeline bar */}
        <Canvas
          style={{ height: 28, borderRadius: 10 }}
          draw={(cx: { fillStyle: string; fillRect: (x: number, y: number, w: number, h: number) => void }, { width, height }: { width: number; height: number }) => {
            let x = 0;
            const total = Math.max(1, totalMinutes());
            for (const item of tasks()) {
              const w = (item.minutes / total) * width;
              cx.fillStyle = item.color;
              cx.fillRect(x, 0, Math.max(2, w - 2), height);
              x += w;
            }
          }}
        />

        {activeTab() === "allocate" ? (
          <View class="gap-3">
            {tasks().map((task) => (
              <View class="gap-1">
                <View class="flex-row items-center justify-between gap-2">
                  <Text style={{ fontSize: 14, fontWeight: "600", color: TakuTokens.colors.textPrimary }}>
                    {task.label}
                  </Text>
                  <View class="flex-row items-center gap-2">
                    <Text style={{ fontSize: 13, fontWeight: "600", color: TakuTokens.colors.brand }}>
                      {`${task.minutes}m`}
                    </Text>
                    <TakuChip
                      label={task.locked ? "Locked" : "Unlock"}
                      selected={task.locked}
                      onPress={() => toggleLock(task.id)}
                    />
                  </View>
                </View>
                <TakuSlider
                  min={15}
                  max={360}
                  step={5}
                  value={task.minutes}
                  disabled={task.locked}
                  onChange={({ value }: { value: number }) => applyMinutes(task.id, value)}
                />
              </View>
            ))}
          </View>
        ) : (
          <View class="gap-2">
            {tasks().map((task) => (
              <TakuKeyValue
                label={`${task.label}${task.locked ? " (locked)" : ""}`}
                value={`${Math.floor(task.minutes / 60)}h ${task.minutes % 60}m`}
                accent={task.id === "deep"}
              />
            ))}
          </View>
        )}

        <TakuDivider />
        <View class="flex-row justify-between gap-2">
          <TakuButton label="Undo" variant="secondary" compact disabled={undoStack().length === 0} onPress={undo} />
          <TakuButton label="Reset" variant="ghost" compact onPress={reset} />
          <TakuButton
            label="Save Plan"
            variant="brand"
            compact
            onPress={() => {
              void host.call("taku.action", {
                actionId: "schedule.applyPlan",
                args: { tasks: tasks(), totalMinutes: totalMinutes() },
              });
            }}
          />
        </View>
      </TakuCard>
    </TakuSurface>
  );
}

mount(App);
