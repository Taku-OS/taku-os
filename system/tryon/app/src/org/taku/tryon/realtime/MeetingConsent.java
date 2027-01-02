// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import java.util.UUID;
import org.taku.cosplay.api.CosplayContract;

/** A tap on the Home recommendation permits exactly one garment rendering, never camera access. */
final class MeetingConsent {
    record Ticket(String id, String brief, long deadline) {}
    private static Ticket current;

    static synchronized Ticket issue(String brief, long tap, long now) {
        if (brief == null || brief.isBlank() || brief.length() > 360 || brief.chars().anyMatch(Character::isISOControl)
                || tap < 0 || now < tap || now - tap >= CosplayContract.TICKET_TTL_MS
                || tap > Long.MAX_VALUE - CosplayContract.TICKET_TTL_MS) return null;
        current = new Ticket(UUID.randomUUID().toString().replace("-", ""), brief, tap + CosplayContract.TICKET_TTL_MS);
        return current;
    }

    static synchronized Ticket consume(String id, long now) {
        Ticket ticket = current;
        if (ticket == null || !ticket.id().equals(id)) return null;
        current = null;
        return now < ticket.deadline() && now >= ticket.deadline() - CosplayContract.TICKET_TTL_MS ? ticket : null;
    }

    static synchronized void discard(String id) {
        if (current != null && current.id().equals(id)) current = null;
    }

    private MeetingConsent() {}
}
