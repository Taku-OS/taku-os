package org.agentos.localinstaller;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Only the user's own answer declines an install; an expired, failed or unanswered card is a coded failure. */
public final class ApprovalDecisionTest {
    private static int checks;

    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }

    private static CompletableFuture<Boolean> settled(String type, long revision, String value) {
        CompletableFuture<Boolean> approval = new CompletableFuture<>();
        ApprovalDecision.settle(approval, type, revision, value);
        return approval;
    }

    private static String failure(CompletableFuture<Boolean> approval, long timeoutMs) throws Exception {
        try {
            ApprovalDecision.await(approval, timeoutMs, TimeUnit.MILLISECONDS);
        } catch (ApprovalDecision.Failure failed) {
            return failed.code;
        }
        throw new AssertionError("The card ended without a failure");
    }

    public static void main(String[] args) throws Exception {
        check(ApprovalDecision.await(settled("action", 1, "install"), 1, TimeUnit.SECONDS), "Install installs");
        check(!ApprovalDecision.await(settled("action", 1, "cancel"), 1, TimeUnit.SECONDS), "Another answer declines");
        check(!ApprovalDecision.await(settled("dismissed", 1, ""), 1, TimeUnit.SECONDS), "Closing the card declines");
        check(!settled("action", 2, "install").isDone(), "An answer to another revision is not this card's");
        check(!settled("published", 1, "").isDone(), "Showing the card answers nothing");

        check(ApprovalDecision.TIMEOUT.equals(failure(settled("expired", 1, ""), 1000)), "An expired card is a timeout, not a decline");
        check(ApprovalDecision.TIMEOUT.equals(failure(new CompletableFuture<>(), 10)), "An unanswered card is a timeout");
        check(ApprovalDecision.FAILED.equals(failure(settled("error", 1, "Display unavailable"), 1000)), "A card that could not show failed");
        CompletableFuture<Boolean> unavailable = new CompletableFuture<>();
        unavailable.completeExceptionally(new SecurityException("Untrusted approval host"));
        check(ApprovalDecision.FAILED.equals(failure(unavailable, 1000)), "An approval host that cannot be used failed");

        check(ApprovalDecision.TIMEOUT.equals(ApprovalDecision.code(new ApprovalDecision.Failure(ApprovalDecision.TIMEOUT, "x"))),
                "A coded failure keeps its code");
        check(ApprovalDecision.INSTALL_FAILED.equals(ApprovalDecision.code(new SecurityException("APK is not the requested package"))),
                "Anything else failed the install");
        System.out.println("ApprovalDecisionTest: " + checks + " checks passed");
    }
}
