package org.agentos.environment.arrival;

import static org.agentos.environment.arrival.VisitDetector.*;

public final class VisitDetectorTest {
    private static final long START = 1_800_000_000_000L;
    static Fix at(int seconds, double meters) {
        return new Fix(START + seconds * 1000L, 37.7931 + meters / 111195, -122.3932, 8);
    }
    static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
    public static void main(String[] args) {
        check(!new Fix(START,Double.NaN,0,1).valid(), "NaN coordinate");
        check(!new Fix(START,0,181,1).valid(), "bad longitude");
        check(!new Fix(START,91,0,1).valid(), "bad latitude");
        check(!new Fix(START,0,0,0).valid(), "unknown accuracy");
        check(!new Fix(START,0,0,Float.NaN).valid(), "bad accuracy");
        Track sparse = sample(null,at(0,0)).track();
        check(sparse.pendingIn(START, START + 1), "one sample in deleted range");
        check(!sparse.pendingIn(START - 1, START), "exclusive deletion end");
        sparse = sample(sparse,at(300,0)).track();
        check(!sparse.confirmed(), "two fixes cannot confirm a visit");
        check(sparse.pendingIn(START + 1, START + 2), "deletion cuts through pending stay");
        check(sparse.pendingIn(sparse.seen(), sparse.seen() + 1), "latest sample in range");
        check(!sparse.pendingIn(sparse.seen() + 1, sparse.seen() + 2), "unrelated range");
        check(!sample(sparse,at(301,0)).track().pendingIn(START, START + 1), "confirmed stay uses visits");

        SamplingRetry retry = new SamplingRetry();
        long now = START;
        for (int delay : new int[]{30, 60, 120, 240, 300, 300}) {
            long due = retry.update(now, true);
            check(due == now + delay * 1000L, "registration backoff " + delay);
            check(retry.update(now + 1, true) == due, "unrelated work cannot defer retry");
            now = due;
        }
        check(retry.update(now, false) == Long.MAX_VALUE, "pause or successful registration cancels retry");
        check(retry.update(now, true) == now + 30_000, "retry starts fresh");
        Track t = null;
        for (int s = 0; s < 3600; s += 30) {
            t = sample(t, at(s, s * 12)).track();
            check(!t.confirmed(), "traffic");
        }
        for (int s = 0; s <= 8 * 3600; s += 60) {
            t = sample(t, at(s + 3600, 30 * Math.sin(s))).track();
            check(t.confirmed() == (s >= 300), "drift or threshold " + s);
        }
        Track original = t;
        // A stationary phone can jump to the same bad point for several minutes.
        for (int seconds=60; seconds<=360; seconds+=60) {
            Step bad = sample(t,at(32400+seconds,275));
            check(bad.closedAt()==0, "nearby drift must not split a stationary visit");
            t=bad.track();
        }
        Step back = sample(t,at(32820,5));
        check(back.track().confirmed() && back.track().outside()==null
                && back.track().anchor().equals(original.anchor()), "back from drift");
        Step move = sample(t,at(32880,276));
        check(move.closedAt()==at(32460,275).time() && move.track().confirmed(),
                "stable nearby move keeps actual time");
        Track edge = original;
        for (int seconds=60; seconds<=720; seconds+=60) {
            edge = sample(edge,at(32400+seconds,110)).track();
            check(edge.anchor().equals(original.anchor()), "edge jitter should not create a new place");
        }
        Track weak = null;
        for (int seconds=0; seconds<=480; seconds+=60) {
            weak = sample(weak,new Fix(START+1000L*seconds,37.79,-122.39,100),"fused").track();
            check(weak.confirmed()==(seconds==480), "8 minutes of stable coarse fixes");
        }
        check(sample(weak,new Fix(START+540000,37.8,-122.39,100),"network").track()==weak,
                "a weak jump cannot close or extend a stop");
        check(sample(null,new Fix(START,37.8,-122.39,101),"network").track()==null,"unusable network");
        check(sample(null,new Fix(START,37.8,-122.39,100),"gps").track()==null,"GPS threshold");
        Track unstable = null;
        for(int i=0;i<15;i++){
            unstable = sample(unstable,new Fix(START+i*60000L,37.79+(i%2)*0.001,-122.39,100),"fused").track();
            check(!unstable.confirmed(),"unstable weak fixes cannot start a visit");
        }
        Track wifi = sample(null,at(10,0),"network").track();
        wifi = sample(wifi,at(100,5),"network").track();
        wifi = sample(wifi,at(310,8),"fused").track();
        check(wifi.confirmed(), "indoor visit without GPS");
        check(sample(wifi,at(311,500),"network").track()==wifi, "network shadowed by fused");
        check(sample(wifi,at(312,5),"gps").track().provider().equals("gps"), "GPS recovery");
        check(sample(original,at(32530,500),"network").track()==original, "GPS priority");
        check(sample(original,at(32536,3),"network").track().provider().equals("network"), "GPS timeout");
        check(sample(original,at(32537,1),"passive").track()==original, "unexpected source");
        check(VisitLabel.area("Ferry Building",null,"San Francisco","CA").equals("Ferry Building, San Francisco"),
                "street and city");
        check(VisitLabel.area("Music Concourse Drive",null,"San Francisco","CA").startsWith("Music Concourse"),
                "another street in same city");
        check(VisitLabel.area(" 8204 ","  ","Paris","FR").equals("Paris"), "no numeric street");
        check(VisitLabel.area("Broadway","Manhattan","New York","NY").equals("Broadway, Manhattan"), "district");
        check(VisitLabel.area("Paris","PARIS",null,null).equals("Paris"), "no duplicate area");
        check(VisitLabel.area(null,null,null,null)==null, "missing geocoder");
        t=original;
        check(t.stale(t.seen()-1), "clock reversal");
        check(!t.stale(t.seen()+GAP), "exact gap boundary");
        check(t.stale(t.seen()+GAP+1), "over gap");
        Track transit = sample(t,at(32460,300)).track();
        check(sample(transit,at(32579,900)).closedAt()==0, "short departure");
        check(sample(transit,at(32580,900)).track().anchor().equals(at(32580,900)), "no false stop in transit");
        check(sample(t, at(500, 300)).track() == t, "out of order");
        check(sample(t, at(32400, 300)).track() == t, "duplicate");
        check(sample(t, new Fix(t.seen()+1, 23, 4, 100)).track() == t, "inaccurate");
        t = sample(t, at(32460, 500)).track();
        t = sample(t, at(32520, 115)).track();
        check(t.outside() == null, "uncertain boundary");
        t = sample(t, at(32580, 0)).track();
        check(t.anchor().equals(original.anchor()), "single spike");
        t = sample(t, at(32640, 500)).track();
        Step next = sample(t, at(32760, 520));
        check(next.closedAt() == at(32640, 500).time() && !next.interrupted(), "first outside");
        t = sample(next.track(), at(32940, 480)).track();
        check(t.confirmed(), "next place");
        next = sample(t, at(33600, 500));
        check(next.interrupted() && next.closedAt() == t.inside() && !next.track().confirmed(), "signal gap");
        check(new Fix(1, 0, 179.9999, 3).distance(new Fix(1, 0, -179.9999, 3)) < 23, "dateline");
        System.out.println("Visit detector: traffic, dwelling, boundaries, repeat, gap and drift passed");
    }
}
