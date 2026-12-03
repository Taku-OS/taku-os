package org.agentos.assistant;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Small process-memory approval cache. No prompt, proposal or credential is persisted. */
final class MeetingLookRecommendationStore {
    static final long TTL_MS = 120_000L, GENERATION_MS = 45_000L;
    static final int MAX_RECORDS = 8;
    private final LongSupplier clock;
    private final Supplier<String> ids;
    private final LinkedHashMap<String, Record> records = new LinkedHashMap<>();
    private final Map<Integer, String> current = new LinkedHashMap<>();

    static final class Fault extends RuntimeException {
        final String code; Fault(String code) { super(code); this.code = code; }
    }
    static final class Ticket {
        final int uid; final String requestId, text, language, meetingTitle;
        final MeetingLookRecommendationParser.Proposal previous;
        final List<String> retired;
        Ticket(Record record, MeetingLookRecommendationParser.Proposal previous, List<String> retired) {
            uid = record.uid; requestId = record.id; text = record.text; language = record.language;
            meetingTitle = record.meetingTitle; this.previous = previous; this.retired = List.copyOf(retired);
        }
    }
    static final class Snapshot {
        final boolean ok;
        final String state, requestId, proposalId, intent, title, reason, garmentPrompt, question, errorCode;
        final long expiresAtElapsedMs;
        Snapshot(Record record, boolean approvedPrompt) {
            ok = !record.state.equals("error"); state = record.state; requestId = record.id;
            proposalId = record.proposalId; expiresAtElapsedMs = record.expires;
            MeetingLookRecommendationParser.Proposal value = record.proposal;
            intent = value == null ? "" : value.intent; title = value == null ? "" : value.title;
            reason = value == null ? "" : value.reason; question = value == null ? "" : value.question;
            garmentPrompt = value != null && (record.state.equals("ready") || approvedPrompt) ? value.garmentPrompt : "";
            errorCode = record.error;
        }
    }
    private static final class Record {
        final int uid; final String id, text, language, meetingTitle; final long created, expires;
        String state = "pending", error = "", proposalId = "", model = ""; long revision;
        MeetingLookRecommendationParser.Proposal proposal;
        Record(int uid, String id, String text, String language, String meetingTitle, long now) {
            this.uid = uid; this.id = id; this.text = text; this.language = language; this.meetingTitle = meetingTitle;
            created = now; expires = now + TTL_MS;
        }
    }

    MeetingLookRecommendationStore(LongSupplier clock) { this(clock, () -> UUID.randomUUID().toString().replace("-", "")); }
    MeetingLookRecommendationStore(LongSupplier clock, Supplier<String> ids) { this.clock = clock; this.ids = ids; }
    synchronized Ticket begin(int uid, String text, String language, String meetingTitle, String previousProposalId) {
        if (text == null || text.isBlank() || text.length() > 1000 || text.indexOf('\0') >= 0
                || !("en-US".equals(language) || "zh-CN".equals(language)) || meetingTitle == null
                || meetingTitle.length() > 160 || meetingTitle.indexOf('\0') >= 0 || previousProposalId == null
                || !previousProposalId.isEmpty() && !id(previousProposalId)) throw new Fault("invalid_request");
        prune(); Record prior = records.get(current.get(uid));
        MeetingLookRecommendationParser.Proposal previous = null;
        if (!previousProposalId.isEmpty()) {
            if (prior == null || !(prior.state.equals("ready") || prior.state.equals("confirmed"))
                    || !prior.proposalId.equals(previousProposalId)) throw new Fault("stale_proposal");
            previous = prior.proposal;
        }
        List<String> retired = new ArrayList<>();
        for (Record record : records.values()) if (record.uid == uid) {
            retired.add(record.id); retire(record, "cancelled", "cancelled");
        }
        while (records.size() >= MAX_RECORDS) {
            Iterator<Record> iterator = records.values().iterator(); Record candidate = null;
            while (iterator.hasNext()) { Record record = iterator.next(); if (!record.state.equals("pending")) { candidate = record; iterator.remove(); break; } }
            if (candidate == null) throw new Fault("busy");
            if (candidate.id.equals(current.get(candidate.uid))) current.remove(candidate.uid);
        }
        String requestId = newId(); Record record = new Record(uid, requestId, text.trim(), language, meetingTitle, clock.getAsLong());
        records.put(requestId, record); current.put(uid, requestId); return new Ticket(record, previous, retired);
    }
    synchronized Snapshot status(int uid, boolean privileged, String requestId) {
        return new Snapshot(owned(uid, privileged, requestId), false);
    }
    synchronized boolean complete(int uid, String requestId, MeetingLookRecommendationParser.Proposal proposal, String model, long revision) {
        Record record = records.get(requestId); if (!pending(record, uid)) return false;
        if (clock.getAsLong() - record.created >= GENERATION_MS) { retire(record, "error", "timeout"); return false; }
        if (proposal == null || model == null || model.isBlank() || revision < 0) { retire(record, "error", "invalid_model_response"); return false; }
        record.proposal = proposal; record.model = model; record.revision = revision;
        record.proposalId = proposal.intent.equals("meeting_look") ? newId() : ""; record.state = "ready"; return true;
    }
    synchronized void fail(int uid, String requestId, String code) {
        Record record = records.get(requestId); if (pending(record, uid)) retire(record, "error", code);
    }
    synchronized void invalidate(int uid, boolean privileged, String requestId, String code) {
        Record record = owned(uid, privileged, requestId);
        if (record.state.equals("pending") || record.state.equals("ready")) retire(record, "error", code);
    }
    synchronized Snapshot cancel(int uid, boolean privileged, String requestId) {
        Record record = owned(uid, privileged, requestId); retire(record, "cancelled", "cancelled"); return new Snapshot(record, false);
    }
    synchronized Snapshot confirm(int uid, boolean privileged, String requestId, String proposalId, String model, long revision) {
        Record record = owned(uid, privileged, requestId);
        if (!record.id.equals(current.get(record.uid))) throw new Fault("stale_proposal");
        if (record.state.equals("confirmed")) throw new Fault("already_consumed");
        if (!record.state.equals("ready") || record.proposal == null || !record.proposal.intent.equals("meeting_look")
                || !id(proposalId) || !record.proposalId.equals(proposalId)) throw new Fault("stale_proposal");
        if (record.revision != revision || !record.model.equals(model)) { retire(record, "error", "route_changed"); throw new Fault("route_changed"); }
        record.state = "confirmed"; return new Snapshot(record, true);
    }
    /** Claim a general request exactly once, at the last point before ordinary Agent navigation. */
    synchronized void claimGeneral(int uid, boolean privileged, String requestId, String text) {
        Record record = owned(uid, privileged, requestId);
        if (!record.id.equals(current.get(record.uid)) || !record.state.equals("ready") || record.proposal == null
                || !record.proposal.intent.equals("general") || text == null || !record.text.equals(text))
            throw new Fault("stale_proposal");
        record.state = "forwarded";
    }
    synchronized int size() { prune(); return records.size(); }
    synchronized boolean isPending(int uid, String requestId) {
        Record record = records.get(requestId);
        return pending(record, uid) && clock.getAsLong() - record.created < GENERATION_MS;
    }
    private boolean pending(Record record, int uid) {
        return record != null && record.uid == uid && record.state.equals("pending")
                && record.id.equals(current.get(uid)) && clock.getAsLong() < record.expires;
    }
    private Record owned(int uid, boolean privileged, String requestId) {
        if (!id(requestId)) throw new Fault("invalid_request");
        Record record = records.get(requestId);
        if (record == null || record.uid != uid && !privileged) throw new Fault("not_found");
        if (clock.getAsLong() >= record.expires) { retire(record, "error", "expired"); throw new Fault("expired"); }
        if (record.state.equals("pending") && clock.getAsLong() - record.created >= GENERATION_MS) retire(record, "error", "timeout");
        return record;
    }
    private void prune() {
        long now = clock.getAsLong(); Iterator<Record> iterator = records.values().iterator();
        while (iterator.hasNext()) { Record record = iterator.next(); if (now >= record.expires) {
            iterator.remove(); if (record.id.equals(current.get(record.uid))) current.remove(record.uid);
        } }
    }
    private String newId() {
        String value = ids.get(); if (!id(value) || records.containsKey(value)) throw new Fault("unavailable"); return value;
    }
    static boolean id(String value) { return value != null && value.matches("[a-f0-9]{32}"); }
    private static void retire(Record record, String state, String error) {
        record.state = state; record.error = error; record.proposal = null; record.proposalId = ""; record.model = ""; record.revision = -1;
    }
}
