// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import static org.taku.tryon.realtime.MeetingConsent.*;
import org.taku.cosplay.api.CosplayContract;

public final class MeetingConsentTest {
    static void check(boolean pass) { if (!pass) throw new AssertionError(); }
    public static void main(String[] args) {
        long now = 100_000;
        long ttl = CosplayContract.TICKET_TTL_MS;
        for (String bad : new String[]{null, "", " ", "x".repeat(361), "bad\nbrief"})
            check(issue(bad, now, now) == null);
        check(issue("suit", now + 1, now) == null && issue("suit", now - ttl, now) == null);
        Ticket first = issue("suit", now, now);
        Ticket next = issue("blazer", now, now);
        check(consume(first.id(), now) == null && consume("intent-only", now) == null);
        discard(first.id());
        check("blazer".equals(consume(next.id(), now + ttl - 1).brief()));
        check(consume(next.id(), now + ttl - 1) == null);
        Ticket cancelled = issue("jacket", now, now);
        discard(cancelled.id());
        check(consume(cancelled.id(), now) == null);
        Ticket late = issue("shirt", now, now + ttl - 1);
        check(consume(late.id(), now + ttl) == null);
        System.out.println("Meeting suggestion: consent, replacement, cancellation, single use and deadline passed");
    }
}
