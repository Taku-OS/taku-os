package org.agentos.localinstaller;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * How an approval card ended. Only the user declines: an answer other than Install, or closing the
 * card. A card that expired, failed to show or went unanswered is a failure with its short code,
 * which `status` reports beside the detail so a caller can tell it from the user's choice.
 */
final class ApprovalDecision {
    static final String TIMEOUT = "APPROVAL_TIMEOUT";
    static final String FAILED = "APPROVAL_FAILED";
    static final String INSTALL_FAILED = "INSTALL_FAILED";

    static final class Failure extends Exception {
        final String code;

        Failure(String code, String detail) {
            super(detail);
            this.code = code;
        }
    }

    /** Settles [approval] from one event of its card; events of other kinds leave it open. */
    static void settle(CompletableFuture<Boolean> approval, String type, long revision, String value) {
        switch (type) {
            case "action" -> {
                if (revision == 1) approval.complete("install".equals(value));
            }
            case "dismissed" -> approval.complete(false);
            case "expired" -> approval.completeExceptionally(new Failure(TIMEOUT, "Approval card expired"));
            case "error" -> approval.completeExceptionally(new Failure(FAILED,
                    value == null || value.isEmpty() ? "Approval card failed" : value));
            default -> { }
        }
    }

    /** True to install, false when the user declined; a [Failure] when no answer came. */
    static boolean await(CompletableFuture<Boolean> approval, long timeout, TimeUnit unit) throws Failure, InterruptedException {
        try {
            return approval.get(timeout, unit);
        } catch (TimeoutException unanswered) {
            throw new Failure(TIMEOUT, "No answer to the approval card");
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            throw cause instanceof Failure coded ? coded : new Failure(FAILED, String.valueOf(cause));
        }
    }

    /** The `status` code of a job that failed with [failure]. */
    static String code(Exception failure) {
        return failure instanceof Failure coded ? coded.code : INSTALL_FAILED;
    }

    private ApprovalDecision() {}
}
