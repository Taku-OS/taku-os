// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import java.util.HashSet;
import java.util.Set;

/** First approval only. This metadata never starts permissions, a camera, or generation. */
final class MeetingLookProposalState {
    static final class Proposal {
        final String id, title, outfitPrompt, reason, imageSha256;
        final long expiresAtElapsedMs;

        Proposal(String id, String title, String outfitPrompt, String reason, String imageSha256, long expiresAtElapsedMs) {
            this.id = text(id, "proposal_id");
            this.title = text(title, "proposal_title");
            this.outfitPrompt = text(outfitPrompt, "proposal_prompt");
            this.reason = text(reason, "proposal_reason");
            if (imageSha256 == null || !imageSha256.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("invalid_proposal_image");
            this.imageSha256 = imageSha256;
            if (expiresAtElapsedMs <= 0) throw new IllegalArgumentException("invalid_proposal_expiry");
            this.expiresAtElapsedMs = expiresAtElapsedMs;
        }
    }

    static final class Accepted {
        final long ticket;
        final String proposalId, outfitPrompt, imageSha256;

        private Accepted(long ticket, Proposal proposal) {
            this.ticket = ticket;
            this.proposalId = proposal.id;
            this.outfitPrompt = proposal.outfitPrompt;
            this.imageSha256 = proposal.imageSha256;
        }
    }

    // Retain opaque IDs for this screen's lifetime so a retired confirmation cannot be replayed.
    private final Set<String> seenProposalIds = new HashSet<>();
    private long ticket;
    private String phase = "idle", request = "";
    private Proposal proposal;
    private Accepted accepted;

    synchronized long begin(String userRequest) {
        clear();
        request = text(userRequest, "user_request");
        phase = "recommending";
        return ticket;
    }

    synchronized boolean complete(long expectedTicket, Proposal value) {
        if (expectedTicket != ticket || !phase.equals("recommending") || value == null
                || !seenProposalIds.add(value.id)) return false;
        proposal = value;
        phase = "proposal_ready";
        return true;
    }

    synchronized boolean fail(long expectedTicket) {
        if (expectedTicket != ticket || !phase.equals("recommending")) return false;
        phase = "failed";
        return true;
    }

    synchronized boolean readyExpired(long now) {
        return phase.equals("proposal_ready") && now >= proposal.expiresAtElapsedMs;
    }

    synchronized boolean failReady(long expectedTicket) {
        if (expectedTicket != ticket || !phase.equals("proposal_ready")) return false;
        proposal = null;
        phase = "failed";
        return true;
    }

    /** Call only after the backend has confirmed this exact proposal ID. */
    synchronized Accepted accept(String proposalId) {
        if (!phase.equals("proposal_ready") || proposal == null || !proposal.id.equals(proposalId)) return null;
        accepted = new Accepted(ticket, proposal);
        phase = "proposal_accepted";
        return accepted;
    }

    /** Recheck this same token after every permission/camera callback before continuing. */
    synchronized boolean isAccepted(Accepted value) {
        return value != null && value == accepted && value.ticket == ticket && phase.equals("proposal_accepted");
    }

    synchronized void cancel() { clear(); }
    synchronized void changeContext() { clear(); }
    synchronized String phase() { return phase; }
    synchronized String request() { return request; }
    synchronized Proposal proposal() { return proposal; }
    synchronized long ticket() { return ticket; }

    private void clear() {
        if (ticket == Long.MAX_VALUE) throw new IllegalStateException("proposal_ticket_exhausted");
        ticket++;
        phase = "idle";
        request = "";
        proposal = null;
        accepted = null;
    }

    private static String text(String value, String field) {
        if (value == null || value.isBlank() || value.indexOf('\0') >= 0)
            throw new IllegalArgumentException("invalid_" + field);
        return value;
    }
}
