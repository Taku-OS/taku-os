package org.agentos.lab;

import java.io.IOException;
import java.util.Objects;

/**
 * Admission decisions for a prospective display-0 controller.
 *
 * This class does not acquire display ownership, classify input events or protect an
 * injected event from racing physical input. The system-side controller must supply
 * an authoritative snapshot and perform validation and dispatch atomically with
 * respect to its ownership/interrupt generation. Do not expose an input endpoint
 * backed by this class alone.
 */
final class MainScreenAdmission {
    enum ConversationMode { READ_ONLY, ASK, FULL, UNKNOWN }
    enum CallerAccess { GRANTED, DENIED, UNKNOWN }
    enum Protection { CLEAR, SECURE, CREDENTIAL_OR_PERMISSION, UNKNOWN }
    enum DisplayState { ON, OFF, UNKNOWN }
    enum LockState { UNLOCKED, LOCKED, UNKNOWN }

    record Snapshot(int displayId, int userId, int width, int height, int rotation,
                    String foreground, long interruptGeneration, DisplayState displayState,
                    LockState lockState, Protection protection) {}

    record Grant(String owner, Snapshot snapshot) {}

    private MainScreenAdmission() {}

    static Grant beginWrite(String owner, boolean explicitlyRequested, CallerAccess caller,
                            ConversationMode mode, boolean exactApproval, Snapshot state)
            throws IOException {
        require(owner != null && !owner.isBlank(), "INVALID_MAIN_SCREEN_OWNER");
        require(explicitlyRequested, "MAIN_SCREEN_EXPLICIT_REQUEST_REQUIRED");
        require(caller == CallerAccess.GRANTED, "PERMISSION_DENIED");
        require(mode == ConversationMode.FULL ||
                (mode == ConversationMode.ASK && exactApproval), "PERMISSION_DENIED");
        requireSafe(state);
        return new Grant(owner, state);
    }

    /** Read-only access does not acquire the write grant or bypass protected content. */
    static void observe(CallerAccess caller, Snapshot state) throws IOException {
        require(caller == CallerAccess.GRANTED, "PERMISSION_DENIED");
        requireSafe(state);
    }

    /** Call before each dispatch, including continued gesture events. */
    static void revalidate(Grant grant, String owner, CallerAccess caller,
                           ConversationMode mode, boolean exactApproval, Snapshot current)
            throws IOException {
        require(grant != null && Objects.equals(grant.owner(), owner), "MAIN_SCREEN_NOT_OWNED");
        require(caller == CallerAccess.GRANTED, "PERMISSION_DENIED");
        require(mode == ConversationMode.FULL ||
                (mode == ConversationMode.ASK && exactApproval), "PERMISSION_DENIED");
        requireSafe(current);
        Snapshot before = grant.snapshot();
        require(before.interruptGeneration() == current.interruptGeneration()
                && before.userId() == current.userId(), "MAIN_SCREEN_USER_INTERRUPTED");
        require(before.width() == current.width() && before.height() == current.height()
                && before.rotation() == current.rotation()
                && before.foreground().equals(current.foreground()), "MAIN_SCREEN_CHANGED");
    }

    static void coordinate(Snapshot state, int x, int y) throws IOException {
        requireSafe(state);
        require(x >= 0 && x < state.width() && y >= 0 && y < state.height(),
                "INVALID_COORDINATE");
    }

    private static void requireSafe(Snapshot state) throws IOException {
        require(state != null && state.displayId() == 0 && state.userId() >= 0
                && state.interruptGeneration() >= 0, "MAIN_SCREEN_UNAVAILABLE");
        require(state.displayState() == DisplayState.ON,
                state.displayState() == DisplayState.OFF ? "SCREEN_OFF" : "MAIN_SCREEN_UNAVAILABLE");
        require(state.lockState() == LockState.UNLOCKED,
                state.lockState() == LockState.LOCKED ? "DEVICE_LOCKED" : "MAIN_SCREEN_UNAVAILABLE");
        require(state.protection() == Protection.CLEAR,
                state.protection() == Protection.SECURE ? "SCREEN_SECURE"
                : state.protection() == Protection.CREDENTIAL_OR_PERMISSION ? "MAIN_SCREEN_PROTECTED"
                : "MAIN_SCREEN_UNAVAILABLE");
        require(state.width() > 0 && state.height() > 0 && state.rotation() >= 0
                && state.rotation() <= 3 && state.foreground() != null
                && !state.foreground().isBlank(), "MAIN_SCREEN_UNAVAILABLE");
    }

    private static void require(boolean condition, String code) throws IOException {
        if (!condition) throw new IOException(code);
    }
}
