import { host, mount, signal, Text, View } from "nsh";
import { TakuBadge, TakuButton, TakuCard, TakuDivider, TakuKeyValue, TakuSurface, TakuTabs, TakuTokens } from "taku-ui";

interface ScoreboardParams {
  gameId?: string;
  homeTeam?: string;
  awayTeam?: string;
  homeScore?: number;
  awayScore?: number;
  quarter?: string;
  clock?: string;
}

function App() {
  const initial = (host.params ?? {}) as ScoreboardParams;
  const gameId = signal(initial.gameId ?? "game-default");
  const homeTeam = signal(initial.homeTeam ?? "Home");
  const awayTeam = signal(initial.awayTeam ?? "Away");
  const homeScore = signal(initial.homeScore ?? 0);
  const awayScore = signal(initial.awayScore ?? 0);
  const quarter = signal(initial.quarter ?? "Q1");
  const clock = signal(initial.clock ?? "12:00");
  const tab = signal("score");
  const revision = signal(1);

  const reportState = () => {
    revision.update((r) => r + 1);
    void host.call("taku.state", {
      stateRevision: revision(),
      state: {
        gameId: gameId(),
        homeTeam: homeTeam(),
        awayTeam: awayTeam(),
        homeScore: homeScore(),
        awayScore: awayScore(),
        quarter: quarter(),
        clock: clock(),
        tab: tab(),
      },
      operations: [
        { id: "switchTab", description: "Switch scoreboard tab", args: { tab: "score|box" } },
      ],
    });
  };

  host.on("taku.data", (payload: { data?: ScoreboardParams }) => {
    const d = payload?.data;
    if (!d) return;
    if (d.gameId !== undefined) gameId.set(d.gameId);
    if (d.homeTeam !== undefined) homeTeam.set(d.homeTeam);
    if (d.awayTeam !== undefined) awayTeam.set(d.awayTeam);
    if (typeof d.homeScore === "number") homeScore.set(d.homeScore);
    if (typeof d.awayScore === "number") awayScore.set(d.awayScore);
    if (d.quarter !== undefined) quarter.set(d.quarter);
    if (d.clock !== undefined) clock.set(d.clock);
    reportState();
  });

  host.on("taku.operation", (req: { requestId: string; operationId: string; args?: Record<string, unknown> }) => {
    if (req.operationId === "switchTab") {
      tab.set(String(req.args?.tab ?? "score"));
      reportState();
      void host.call("taku.op.result", { ok: true, requestId: req.requestId, tab: tab() });
    } else {
      void host.call("taku.op.result", { ok: false, requestId: req.requestId, code: "UNKNOWN_OPERATION" });
    }
  });

  reportState();

  return (
    <TakuSurface>
      <TakuCard
        title={`${awayTeam()} @ ${homeTeam()}`}
        subtitle={`Game ${gameId()}`}
        trailing={<TakuBadge label={`${quarter()} · ${clock()}`} tone="brand" />}
      >
        <TakuTabs
          items={[
            { id: "score", label: "Live Score" },
            { id: "box", label: "Details" },
          ]}
          value={tab()}
          onChange={(next) => {
            tab.set(next);
            reportState();
          }}
        />
        {tab() === "score" ? (
          <View class="flex-row items-center justify-around" style={{ paddingVertical: 14 }}>
            <View class="items-center gap-1">
              <Text style={{ fontSize: 15, fontWeight: "600", color: TakuTokens.colors.textSecondary }}>
                {awayTeam()}
              </Text>
              <Text style={{ fontSize: 36, fontWeight: "600", color: TakuTokens.colors.textPrimary }}>
                {String(awayScore())}
              </Text>
            </View>
            <Text style={{ fontSize: 20, color: TakuTokens.colors.textTertiary }}>–</Text>
            <View class="items-center gap-1">
              <Text style={{ fontSize: 15, fontWeight: "600", color: TakuTokens.colors.textSecondary }}>
                {homeTeam()}
              </Text>
              <Text style={{ fontSize: 36, fontWeight: "600", color: TakuTokens.colors.brand }}>
                {String(homeScore())}
              </Text>
            </View>
          </View>
        ) : (
          <View class="gap-2">
            <TakuKeyValue label="Game ID" value={gameId()} />
            <TakuKeyValue label="Lead" value={homeScore() >= awayScore() ? homeTeam() : awayTeam()} accent />
            <TakuKeyValue label="Margin" value={`${Math.abs(homeScore() - awayScore())} pts`} />
          </View>
        )}
        <TakuDivider />
        <TakuButton
          label="Refresh Live Feed"
          variant="secondary"
          compact
          onPress={() => {
            void host.call("taku.action", { actionId: "scoreboard.refresh", args: { gameId: gameId() } });
          }}
        />
      </TakuCard>
    </TakuSurface>
  );
}

mount(App);
