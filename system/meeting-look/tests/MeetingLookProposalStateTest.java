// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

public final class MeetingLookProposalStateTest {
    private static final String IMAGE_SHA = "a".repeat(64);
    private static int checks;

    public static void main(String[] args) throws Exception {
        initialAndApproval();
        staleRecommendation();
        expireReadyRecommendation();
        invalidateAccepted();
        immutablePrompt();
        invalidInputs();
        concurrentApproval();
        System.out.println("Meeting look proposal authority: " + checks + " checks passed; no media/network");
    }

    private static void initialAndApproval() {
        MeetingLookProposalState state = new MeetingLookProposalState();
        check(state.phase().equals("idle") && state.request().isEmpty() && state.proposal() == null,
                "initial state contains no recommendation or approval");
        check(state.accept("unknown") == null && !state.isAccepted(null), "idle cannot approve");
        long ticket = state.begin("I've got an interview. Help me look the part.");
        check(ticket > 0 && state.ticket() == ticket && state.phase().equals("recommending"),
                "begin issues a recommendation epoch");
        check(state.request().equals("I've got an interview. Help me look the part."), "user request is retained");
        check(state.accept("proposal-1") == null, "pending backend result cannot approve");
        MeetingLookProposalState.Proposal proposal = proposal("proposal-1", "A navy suit");
        check(state.complete(ticket, proposal), "current real backend result becomes ready");
        check(state.phase().equals("proposal_ready") && state.proposal() == proposal, "ready exposes the exact proposal");
        check(state.accept("wrong") == null && state.accept(null) == null, "approval needs the exact current proposal ID");
        check(state.phase().equals("proposal_ready"), "wrong ID cannot consume or change the proposal");
        check(!state.complete(ticket, proposal("replacement", "A tuxedo")), "duplicate backend result cannot replace ready content");
        check(!state.fail(ticket), "late backend failure cannot erase a delivered proposal");
        MeetingLookProposalState.Accepted accepted = state.accept(proposal.id);
        check(accepted != null && state.isAccepted(accepted), "one approval creates the current authority token");
        check(accepted.ticket == ticket && accepted.proposalId.equals(proposal.id)
                        && accepted.outfitPrompt.equals(proposal.outfitPrompt)
                        && accepted.imageSha256.equals(proposal.imageSha256), "authority is bound to epoch, ID, generated prompt and exact garment image");
        check(state.phase().equals("proposal_accepted") && state.proposal() == proposal,
                "approved proposal remains available for conversation snapshot");
        check(state.accept(proposal.id) == null && state.isAccepted(accepted), "duplicate approval cannot mint a second token");
        check(!state.fail(ticket) && !state.complete(ticket, proposal("late", "Different")) && state.isAccepted(accepted),
                "late recommendation callbacks neither replace nor revoke accepted content");
        MeetingLookProposalState other = new MeetingLookProposalState();
        long otherTicket = other.begin("Same words");
        other.complete(otherTicket, proposal(proposal.id, proposal.outfitPrompt));
        MeetingLookProposalState.Accepted otherAccepted = other.accept(proposal.id);
        check(otherAccepted != null && !state.isAccepted(otherAccepted) && !other.isAccepted(accepted),
                "matching fields or ticket in another screen cannot authorize this state");
    }

    private static void staleRecommendation() {
        MeetingLookProposalState state = new MeetingLookProposalState();
        long first = state.begin("First request");
        long second = state.begin("Changed request");
        check(second > first && !state.complete(first, proposal("old", "Old suit")), "late result from old request is ignored");
        check(!state.fail(first) && state.phase().equals("recommending"), "late error cannot fail a newer request");
        check(state.accept("old") == null && state.proposal() == null, "old proposal ID cannot approve a new request");
        check(state.complete(second, proposal("new", "New suit")), "new request receives only its own result");
        check(state.accept("old") == null && state.accept("new") != null, "only new recommendation can be accepted");

        state = new MeetingLookProposalState();
        long failed = state.begin("Unavailable backend");
        check(state.fail(failed) && state.phase().equals("failed"), "current recommendation failure is explicit");
        check(!state.fail(failed) && !state.complete(failed, proposal("late-failed", "Untrusted")),
                "failed recommendation cannot revive through a later success");
        check(state.accept("late-failed") == null, "failed result has no approval path");
        check(state.request().equals("Unavailable backend") && state.proposal() == null, "failure keeps user request without inventing a proposal");
        long retry = state.begin("Explicit retry");
        check(retry > failed && state.complete(retry, proposal("retry", "Actual suit")), "retry requires a fresh epoch and backend result");
    }

    private static void invalidateAccepted() {
        MeetingLookProposalState state = new MeetingLookProposalState();
        long oldTicket = state.begin("Original context");
        state.complete(oldTicket, proposal("accepted-old", "Accepted suit"));
        MeetingLookProposalState.Accepted old = state.accept("accepted-old");
        long newTicket = state.begin("Edited request");
        check(newTicket > oldTicket && !state.isAccepted(old), "editing request immediately invalidates captured permission/camera authority");
        check(state.proposal() == null && state.accept("accepted-old") == null, "new request clears old proposal and approval");
        check(!state.complete(newTicket, proposal("accepted-old", "Replay old ID")), "retired proposal ID cannot be replayed in a new epoch");
        check(state.complete(newTicket, proposal("accepted-new", "Updated suit")), "rejected replay does not block a genuine new proposal");
        MeetingLookProposalState.Accepted next = state.accept("accepted-new");
        check(next != null && state.isAccepted(next) && !state.isAccepted(old), "fresh approval never revives the old token");
        state.cancel();
        check(state.ticket() > newTicket && !state.isAccepted(next) && state.phase().equals("idle"), "cancel retires the active approval epoch");
        check(state.request().isEmpty() && state.proposal() == null, "cancel clears user request and proposal snapshot");
        check(!state.complete(newTicket, proposal("late-cancelled", "Cancelled")) && state.accept("accepted-new") == null,
                "callback or ID after leaving cannot restore authorization");

        long contextTicket = state.begin("Another meeting");
        state.complete(contextTicket, proposal("meeting-context", "Meeting suit"));
        MeetingLookProposalState.Accepted context = state.accept("meeting-context");
        state.changeContext();
        check(state.ticket() > contextTicket && !state.isAccepted(context) && state.proposal() == null,
                "changed destination explicitly retires approval before asynchronous callbacks");
        check(!state.fail(contextTicket) && !state.complete(contextTicket, proposal("late-context", "Old destination")),
                "old destination callbacks cannot write into the idle context");

        long pending = state.begin("Cancel before response");
        state.cancel();
        check(!state.complete(pending, proposal("never-ready", "Late")), "cancel while recommending discards late real response");
        long ready = state.begin("Another proposal");
        state.complete(ready, proposal("retired-ready", "First idea"));
        long another = state.begin("Another proposal");
        check(state.accept("retired-ready") == null && !state.complete(another, proposal("retired-ready", "Replay")),
                "another-proposal invalidates an unaccepted ready ID too");
    }

    private static void expireReadyRecommendation() {
        MeetingLookProposalState state = new MeetingLookProposalState();
        long expiredTicket = state.begin("Prepare an interview outfit");
        MeetingLookProposalState.Proposal old = new MeetingLookProposalState.Proposal(
                "old", "Interview look", "Navy blazer", "Suitable for the interview", IMAGE_SHA, 200);
        check(state.complete(expiredTicket, old) && !state.readyExpired(199) && state.readyExpired(200),
                "ready proposal expires on the backend deadline");
        check(!state.failReady(expiredTicket - 1), "stale expiry cannot retire the current proposal");
        check(state.failReady(expiredTicket) && state.phase().equals("failed") && state.proposal() == null,
                "expiry retires the old proposal and leaves explicit retry state");
        check(!state.request().isBlank() && state.accept(old.id) == null,
                "retry keeps the original request without permitting the expired approval");
        long replacement = state.begin(state.request());
        check(!state.failReady(expiredTicket) && state.complete(replacement, proposal("fresh", "Blue suit")),
                "retry starts fresh and ignores the previous expiry");
        MeetingLookProposalState.Accepted accepted = state.accept("fresh");
        check(state.isAccepted(accepted) && !state.readyExpired(Long.MAX_VALUE) && !state.failReady(replacement),
                "recommendation expiry never cancels an already approved private preview");
    }

    private static void immutablePrompt() throws Exception {
        String prompt = "  Navy wool suit; preserve my face and camera framing.  ";
        MeetingLookProposalState state = new MeetingLookProposalState();
        long ticket = state.begin("  Original spoken request  ");
        MeetingLookProposalState.Proposal value = proposal("immutable", prompt);
        state.complete(ticket, value);
        MeetingLookProposalState.Accepted accepted = state.accept("immutable");
        check(accepted.outfitPrompt.equals(prompt) && state.request().equals("  Original spoken request  "),
                "authority binds exact backend prompt without substituting or trimming user draft");
        for (Class<?> type : new Class<?>[] { MeetingLookProposalState.Proposal.class, MeetingLookProposalState.Accepted.class }) {
            check(Modifier.isFinal(type.getModifiers()), "approval value type cannot be subclassed");
            for (Field field : type.getDeclaredFields())
                check(Modifier.isFinal(field.getModifiers()) && (field.getType() == String.class || field.getType() == long.class),
                        "approval snapshots contain only immutable final metadata");
        }
        for (Constructor<?> constructor : MeetingLookProposalState.Accepted.class.getDeclaredConstructors())
            check(Modifier.isPrivate(constructor.getModifiers()), "only authoritative state can mint Accepted");
    }

    private static void invalidInputs() {
        for (String invalid : new String[] { null, "", " \t\n", "nul\0text" }) {
            MeetingLookProposalState state = new MeetingLookProposalState();
            long ticket = state.begin("Previously approved");
            state.complete(ticket, proposal("before-invalid", "Suit"));
            MeetingLookProposalState.Accepted old = state.accept("before-invalid");
            expectInvalid(() -> state.begin(invalid));
            check(!state.isAccepted(old) && state.phase().equals("idle") && state.proposal() == null,
                    "even invalid replacement request cannot leave a prior approval live");
            expectInvalid(() -> new MeetingLookProposalState.Proposal(invalid, "Title", "Prompt", "Reason", IMAGE_SHA, 100));
            expectInvalid(() -> new MeetingLookProposalState.Proposal("id", invalid, "Prompt", "Reason", IMAGE_SHA, 100));
            expectInvalid(() -> new MeetingLookProposalState.Proposal("id", "Title", invalid, "Reason", IMAGE_SHA, 100));
            expectInvalid(() -> new MeetingLookProposalState.Proposal("id", "Title", "Prompt", invalid, IMAGE_SHA, 100));
        }
        for (String digest : new String[] { null, "", "a".repeat(63), "a".repeat(65), "Z".repeat(64), "../garment" })
            expectInvalid(() -> new MeetingLookProposalState.Proposal("id", "Title", "Prompt", "Reason", digest, 100));
        MeetingLookProposalState state = new MeetingLookProposalState();
        long ticket = state.begin("A real request");
        check(!state.complete(ticket, null) && state.proposal() == null, "null backend content is never a proposal");
        state.cancel();
        long cancelled = state.ticket(); state.cancel();
        check(state.ticket() > cancelled && state.phase().equals("idle"), "repeated cancellation remains invalidating and inert");
    }

    private static void concurrentApproval() throws Exception {
        MeetingLookProposalState state = new MeetingLookProposalState();
        long ticket = state.begin("Two simultaneous approval paths");
        state.complete(ticket, proposal("concurrent", "Only one suit"));
        CountDownLatch ready = new CountDownLatch(2), start = new CountDownLatch(1);
        AtomicInteger acceptedCount = new AtomicInteger();
        Runnable accept = () -> {
            ready.countDown();
            try { start.await(); } catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
            if (state.accept("concurrent") != null) acceptedCount.incrementAndGet();
        };
        Thread gui = new Thread(accept, "proposal-gui"), api = new Thread(accept, "proposal-api");
        gui.start(); api.start(); ready.await(); start.countDown(); gui.join(); api.join();
        check(acceptedCount.get() == 1, "concurrent GUI/API confirmation mints exactly one authority token");
    }

    private static MeetingLookProposalState.Proposal proposal(String id, String prompt) {
        return new MeetingLookProposalState.Proposal(id, "Interview look", prompt, "A suitable outfit for the actual request.", IMAGE_SHA, Long.MAX_VALUE);
    }
    private static void expectInvalid(Runnable action) {
        try { action.run(); } catch (IllegalArgumentException expected) { checks++; return; }
        throw new AssertionError("invalid proposal metadata was accepted");
    }
    private static void check(boolean value, String label) { checks++; if (!value) throw new AssertionError(label); }
}
