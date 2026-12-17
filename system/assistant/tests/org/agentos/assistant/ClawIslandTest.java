package org.agentos.assistant;

import com.android.systemui.taku.island.IslandPayload;
import org.json.JSONObject;
import com.android.systemui.taku.island.IslandStore;

/** Validate the real payload, including all reachable overlap/cache states, against SystemUI. */
public final class ClawIslandTest {
    static int count;
    static void check(ClawIsland.Frame frame) throws Exception {
        JSONObject data = frame.payload();
        IslandPayload.Result result = IslandPayload.parse(data.toString(),
                new IslandPayload.Publisher("org.agentos.assistant", true));
        if (!result.isValid()) throw new AssertionError(result.error + " " + data);
        assert data.getString("tap").equals(frame.share() ? "open" : "expand");
        assert data.getBoolean("alert") == frame.share();
        assert data.getJSONObject("compact").getJSONObject("b").getString("text").equals(frame.pill());
        assert data.getJSONObject("expanded").has("progress") == (frame.total() != 0);
        if (frame.total() > 0) assert data.getJSONObject("expanded").getJSONObject("progress").getDouble("value")
                == (double)frame.done()/frame.total();
        count++;
    }
    static void longJob(ClawIsland.Frame start, ClawIsland.Frame end, long elapsed) throws Exception {
        IslandStore<String> store = new IslandStore<>();
        for (var frame : new ClawIsland.Frame[]{start, end}) {
            long now = frame == start ? 0 : elapsed;
            assert store.put("work", store.begin("work"), now, 0, frame.payload().getInt("timeoutS"),
                    0, IslandStore.TIER_ACTIVITY, frame.share(), frame.pill());
        }
        assert store.get("work").active(elapsed + 1000);
        assert store.get("work").data.equals(end.pill());
    }
    public static void main(String[] ignored) throws Exception {
        longJob(ClawIsland.generation("0:0:0:8"), ClawIsland.generation("8:8:8:8"), 480000);
        longJob(ClawIsland.publication("start"), ClawIsland.publication("ready"), 660000);
        System.out.println("PASS long generation and deployment, final cards stay active");
        for (int n = 1; n <= 8; n++) for (int f = 0; f <= n; f++)
            for (int s = 0; s <= f; s++) for (int r = 0; r <= s; r++) {
                var frame = ClawIsland.generation(f+":"+s+":"+r+":"+n);
                check(frame);
                assert frame.done() == f + r && frame.total() == 2*n;
                assert !frame.share() && (frame.ttl() == 5) == (r == n);
            }
        for (String e : new String[]{"start","objects:0:9","objects:7:9","objects:2048:2048",
                "materials:1:8","finalize","deploy","verify","ready"}) {
            var frame = ClawIsland.publication(e);
            check(frame);
            assert frame.share() == e.equals("ready");
        }
        for (String e : new String[]{"","ready","9:0:0:8","3:4:2:8","8:8:8:0","1:1:2:8","1:1:1:1:1"}) {
            try { ClawIsland.generation(e); throw new AssertionError(e); }
            catch (IllegalArgumentException expected) {}
        }
        for (String e : new String[]{"", "models","objects:1:0","materials:10:9","objects:1:2049",
                "ready:https://invalid","deploy:1","objects:-1:1","https://invalid"}) {
            try { ClawIsland.publication(e); throw new AssertionError(e); }
            catch (IllegalArgumentException expected) {}
        }
        System.out.println("PASS " + count + " SystemUI payloads, 16 invalid states rejected");
    }
}
