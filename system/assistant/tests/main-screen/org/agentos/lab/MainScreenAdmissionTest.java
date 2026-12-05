package org.agentos.lab;

import static org.agentos.lab.MainScreenAdmission.*;

public final class MainScreenAdmissionTest {
    private static final Snapshot SAFE = new Snapshot(0, 0, 1080, 2400, 0,
            "com.example/.Main", 12, DisplayState.ON, LockState.UNLOCKED, Protection.CLEAR);
    private static int checks;

    @FunctionalInterface interface Check { void run() throws Exception; }

    private static void passes(Check check) throws Exception {
        check.run();
        checks++;
    }

    private static void refuses(String code, Check check) throws Exception {
        try {
            check.run();
        } catch (java.io.IOException error) {
            if (!code.equals(error.getMessage())) throw new AssertionError(code, error);
            checks++;
            return;
        }
        throw new AssertionError("Expected " + code);
    }

    private static Snapshot state(long generation, DisplayState display, LockState lock,
                                  Protection protection, int rotation, String foreground) {
        return new Snapshot(0, 0, 1080, 2400, rotation, foreground, generation,
                display, lock, protection);
    }

    public static void main(String[] args) throws Exception {
        passes(() -> observe(CallerAccess.GRANTED, SAFE));
        for (CallerAccess access : new CallerAccess[]{CallerAccess.DENIED, CallerAccess.UNKNOWN}) {
            refuses("PERMISSION_DENIED", () -> observe(access, SAFE));
            refuses("PERMISSION_DENIED", () -> beginWrite("turn", true, access,
                    ConversationMode.FULL, true, SAFE));
        }
        refuses("MAIN_SCREEN_EXPLICIT_REQUEST_REQUIRED", () -> beginWrite("turn", false,
                CallerAccess.GRANTED, ConversationMode.FULL, true, SAFE));
        for (ConversationMode mode : new ConversationMode[]{ConversationMode.READ_ONLY, ConversationMode.UNKNOWN}) {
            refuses("PERMISSION_DENIED", () -> beginWrite("turn", true, CallerAccess.GRANTED,
                    mode, true, SAFE));
        }
        refuses("PERMISSION_DENIED", () -> beginWrite("turn", true, CallerAccess.GRANTED,
                ConversationMode.ASK, false, SAFE));
        passes(() -> beginWrite("turn", true, CallerAccess.GRANTED, ConversationMode.ASK, true, SAFE));
        Grant grant = beginWrite("turn", true, CallerAccess.GRANTED, ConversationMode.FULL, false, SAFE);
        passes(() -> revalidate(grant, "turn", CallerAccess.GRANTED, ConversationMode.FULL, false, SAFE));
        refuses("MAIN_SCREEN_NOT_OWNED", () -> revalidate(grant, "other", CallerAccess.GRANTED,
                ConversationMode.FULL, false, SAFE));
        refuses("PERMISSION_DENIED", () -> revalidate(grant, "turn", CallerAccess.GRANTED,
                ConversationMode.READ_ONLY, true, SAFE));
        for (Protection protection : new Protection[]{Protection.SECURE, Protection.CREDENTIAL_OR_PERMISSION, Protection.UNKNOWN}) {
            Snapshot protectedState = state(12, DisplayState.ON, LockState.UNLOCKED, protection,
                    0, SAFE.foreground());
            String code = protection == Protection.SECURE ? "SCREEN_SECURE"
                    : protection == Protection.CREDENTIAL_OR_PERMISSION ? "MAIN_SCREEN_PROTECTED"
                    : "MAIN_SCREEN_UNAVAILABLE";
            refuses(code, () -> observe(CallerAccess.GRANTED, protectedState));
            refuses(code, () -> revalidate(grant, "turn", CallerAccess.GRANTED,
                    ConversationMode.FULL, false, protectedState));
        }
        Snapshot locked = state(13, DisplayState.ON, LockState.LOCKED, Protection.CLEAR, 0, SAFE.foreground());
        refuses("DEVICE_LOCKED", () -> observe(CallerAccess.GRANTED, locked));
        refuses("DEVICE_LOCKED", () -> revalidate(grant, "turn", CallerAccess.GRANTED,
                ConversationMode.FULL, false, locked));
        Snapshot off = state(12, DisplayState.OFF, LockState.UNLOCKED, Protection.CLEAR, 0, SAFE.foreground());
        refuses("SCREEN_OFF", () -> observe(CallerAccess.GRANTED, off));
        Snapshot interrupted = state(13, DisplayState.ON, LockState.UNLOCKED, Protection.CLEAR, 0, SAFE.foreground());
        refuses("MAIN_SCREEN_USER_INTERRUPTED", () -> revalidate(grant, "turn", CallerAccess.GRANTED,
                ConversationMode.FULL, false, interrupted));
        Snapshot rotated = state(12, DisplayState.ON, LockState.UNLOCKED, Protection.CLEAR, 1, SAFE.foreground());
        refuses("MAIN_SCREEN_CHANGED", () -> revalidate(grant, "turn", CallerAccess.GRANTED,
                ConversationMode.FULL, false, rotated));
        Snapshot changed = state(12, DisplayState.ON, LockState.UNLOCKED, Protection.CLEAR, 0, "com.example/.Other");
        refuses("MAIN_SCREEN_CHANGED", () -> revalidate(grant, "turn", CallerAccess.GRANTED,
                ConversationMode.FULL, false, changed));
        Snapshot background = new Snapshot(2, 0, 1080, 2400, 0, SAFE.foreground(), 12,
                DisplayState.ON, LockState.UNLOCKED, Protection.CLEAR);
        refuses("MAIN_SCREEN_UNAVAILABLE", () -> observe(CallerAccess.GRANTED, background));
        refuses("MAIN_SCREEN_UNAVAILABLE", () -> observe(CallerAccess.GRANTED, null));
        passes(() -> coordinate(SAFE, 0, 0));
        passes(() -> coordinate(SAFE, 1079, 2399));
        refuses("INVALID_COORDINATE", () -> coordinate(SAFE, -1, 0));
        refuses("INVALID_COORDINATE", () -> coordinate(SAFE, 1080, 2399));
        refuses("INVALID_COORDINATE", () -> coordinate(SAFE, 1079, 2400));

        // Revocation is checked again after a grant, including an ASK approval that ended.
        for (CallerAccess access : new CallerAccess[]{CallerAccess.DENIED, CallerAccess.UNKNOWN, null}) {
            refuses("PERMISSION_DENIED", () -> revalidate(grant, "turn", access,
                    ConversationMode.FULL, true, SAFE));
        }
        for (ConversationMode mode : new ConversationMode[]{ConversationMode.UNKNOWN, null}) {
            refuses("PERMISSION_DENIED", () -> revalidate(grant, "turn", CallerAccess.GRANTED,
                    mode, true, SAFE));
        }
        refuses("PERMISSION_DENIED", () -> revalidate(grant, "turn", CallerAccess.GRANTED,
                ConversationMode.ASK, false, SAFE));
        refuses("MAIN_SCREEN_NOT_OWNED", () -> revalidate(null, "turn", CallerAccess.GRANTED,
                ConversationMode.FULL, true, SAFE));
        for (String owner : new String[]{null, "", " \t"}) {
            refuses("INVALID_MAIN_SCREEN_OWNER", () -> beginWrite(owner, true,
                    CallerAccess.GRANTED, ConversationMode.FULL, false, SAFE));
        }

        Snapshot otherUser = new Snapshot(0, 10, 1080, 2400, 0, SAFE.foreground(), 12,
                DisplayState.ON, LockState.UNLOCKED, Protection.CLEAR);
        refuses("MAIN_SCREEN_USER_INTERRUPTED", () -> revalidate(grant, "turn",
                CallerAccess.GRANTED, ConversationMode.FULL, false, otherUser));
        Snapshot resized = new Snapshot(0, 0, 2400, 1080, 1, SAFE.foreground(), 12,
                DisplayState.ON, LockState.UNLOCKED, Protection.CLEAR);
        passes(() -> coordinate(resized, 2399, 1079));
        refuses("INVALID_COORDINATE", () -> coordinate(resized, 2400, 1079));
        refuses("INVALID_COORDINATE", () -> coordinate(resized, 2399, 1080));
        refuses("INVALID_COORDINATE", () -> coordinate(SAFE, 0, -1));
        refuses("INVALID_COORDINATE", () -> coordinate(SAFE, Integer.MAX_VALUE, Integer.MIN_VALUE));
        refuses("MAIN_SCREEN_CHANGED", () -> revalidate(grant, "turn", CallerAccess.GRANTED,
                ConversationMode.FULL, false, resized));
        // A same-component activity on a newly sized display also invalidates coordinates.
        Snapshot widthChanged = new Snapshot(0, 0, 1079, 2400, 0, SAFE.foreground(), 12,
                DisplayState.ON, LockState.UNLOCKED, Protection.CLEAR);
        refuses("MAIN_SCREEN_CHANGED", () -> revalidate(grant, "turn", CallerAccess.GRANTED,
                ConversationMode.FULL, false, widthChanged));

        // Missing framework metadata must never become an unlocked/clear display by default.
        Snapshot[] unavailable = {
            state(12, DisplayState.UNKNOWN, LockState.UNLOCKED, Protection.CLEAR, 0, SAFE.foreground()),
            state(12, DisplayState.ON, LockState.UNKNOWN, Protection.CLEAR, 0, SAFE.foreground()),
            state(12, null, LockState.UNLOCKED, Protection.CLEAR, 0, SAFE.foreground()),
            state(12, DisplayState.ON, null, Protection.CLEAR, 0, SAFE.foreground()),
            state(12, DisplayState.ON, LockState.UNLOCKED, null, 0, SAFE.foreground()),
            state(-1, DisplayState.ON, LockState.UNLOCKED, Protection.CLEAR, 0, SAFE.foreground()),
            state(12, DisplayState.ON, LockState.UNLOCKED, Protection.CLEAR, -1, SAFE.foreground()),
            state(12, DisplayState.ON, LockState.UNLOCKED, Protection.CLEAR, 4, SAFE.foreground()),
            state(12, DisplayState.ON, LockState.UNLOCKED, Protection.CLEAR, 0, null),
            state(12, DisplayState.ON, LockState.UNLOCKED, Protection.CLEAR, 0, " "),
            new Snapshot(0, -1, 1080, 2400, 0, SAFE.foreground(), 12,
                    DisplayState.ON, LockState.UNLOCKED, Protection.CLEAR),
            new Snapshot(0, 0, 0, 2400, 0, SAFE.foreground(), 12,
                    DisplayState.ON, LockState.UNLOCKED, Protection.CLEAR),
            new Snapshot(0, 0, 1080, -1, 0, SAFE.foreground(), 12,
                    DisplayState.ON, LockState.UNLOCKED, Protection.CLEAR)
        };
        for (Snapshot invalid : unavailable) {
            refuses("MAIN_SCREEN_UNAVAILABLE", () -> observe(CallerAccess.GRANTED, invalid));
            refuses("MAIN_SCREEN_UNAVAILABLE", () -> beginWrite("turn", true,
                    CallerAccess.GRANTED, ConversationMode.FULL, false, invalid));
            refuses("MAIN_SCREEN_UNAVAILABLE", () -> revalidate(grant, "turn", CallerAccess.GRANTED,
                    ConversationMode.FULL, false, invalid));
        }
        System.out.println("MainScreenAdmission: " + checks + " checks passed (host decisions only)");
    }
}
