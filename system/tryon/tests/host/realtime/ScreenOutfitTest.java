// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import java.util.HashMap;
import java.util.Map;
import org.taku.cosplay.api.CosplayContract;
import org.taku.tryon.contract.OutfitContract;

/** Real admission policy and ticket store, without camera, credentials, or network. */
public final class ScreenOutfitTest {
    private static void check(boolean value) { if (!value) throw new AssertionError(); }
    private static void rejects(Runnable action) {
        try { action.run(); throw new AssertionError("Unexpected admission"); }
        catch (IllegalArgumentException | IllegalStateException expected) { }
    }
    private static Map<String, Object> input(String source) {
        return new HashMap<>(Map.of("schema", OutfitContract.SCHEMA, "sourcePackage", source,
                "requestId", "a1".repeat(16), "command", OutfitContract.COMMAND,
                "invokedAtElapsedMs", 10L, "capturedAtElapsedMs", 50L, "confirmedAtElapsedMs", 90L,
                "jpeg", new byte[] {-1, -40, -1, -1, -39}));
    }
    private static CosplayPolicy.Request outfit(Map<String, Object> fields) {
        return outfit(fields, 100);
    }
    private static CosplayPolicy.Request outfit(Map<String, Object> fields, long now) {
        return CosplayPolicy.validateForTarget(fields, now, CosplayPolicy.TARGET_SCREEN_OUTFIT);
    }

    private static void delayedConfirmation(String album) {
        var frame = input(album);
        long tap = 245_000L;
        frame.put("requestId", "e1".repeat(16));
        frame.put("confirmedAtElapsedMs", tap);
        var request = outfit(frame, tap + 25);
        var prepared = CosplayRequestStore.prepare(request, tap + 25);
        check(prepared.expiresAtElapsedMs() == tap + 25 + CosplayContract.TICKET_TTL_MS);
        var crop = CosplayRequestStore.takeOutfit(prepared.ticket(), tap + 30);
        check(crop.invokedAtElapsedMs() == 10L && crop.capturedAtElapsedMs() == 50L && crop.confirmedAtElapsedMs() == tap);
        long deadline = tap + OutfitContract.CONFIRMATION_TTL_MS;
        rejects(() -> CosplayRequestStore.prepare(outfit(frame, deadline - 1), deadline - 1));
        frame.put("requestId", "d1".repeat(16));
        var late = CosplayRequestStore.prepare(outfit(frame, deadline - 1), deadline - 1);
        check(late.expiresAtElapsedMs() == deadline);
        check(CosplayRequestStore.takeOutfit(late.ticket(), deadline) == null);
        rejects(() -> outfit(frame, deadline));

        frame.put("capturedAtElapsedMs", 10 + CosplayContract.MAX_INVOCATION_AGE_MS);
        rejects(() -> outfit(frame, tap));
        frame.put("capturedAtElapsedMs", 50L);
        for (Object invalid : new Object[] {49L, tap + 1, 100, "100"}) {
            frame.put("confirmedAtElapsedMs", invalid);
            rejects(() -> outfit(frame, tap));
        }
        frame.remove("confirmedAtElapsedMs");
        rejects(() -> outfit(frame));
        frame.put("schema", "taku.tryon.screen.v1");
        rejects(() -> outfit(frame));
        frame.put("confirmedAtElapsedMs", 90L);
        rejects(() -> outfit(frame));
    }

    public static void main(String[] args) {
        String album = "com.android.gallery3d";
        check(!OutfitContract.allowedSource(null));
        for (String source : new String[] {album, "com.google.android.apps.photos", "org.mozilla.firefox",
                "com.zhiliaoapp.musically", "org.example.product"}) {
            check(outfit(input(source)).sourcePackage().equals(source));
        }
        for (String source : new String[] {"org.taku.tryon", "com.android.systemui", "com.example.BANK",
                "org.agentos.agent", "com.example.credentials", "com.android.settings", "com.wallet.store",
                album + "/Activity", "a".repeat(256) + ".app", ""}) rejects(() -> outfit(input(source)));

        Map<String, Object> frame = input(album);
        rejects(() -> CosplayPolicy.validate(frame, 100));
        rejects(() -> outfit(frame, 90L + OutfitContract.CONFIRMATION_TTL_MS));
        for (var extra : Map.of("capturedAtElapsedMs", 101L, "invokedAtElapsedMs", 60L,
                "command", CosplayContract.COMMAND, "schema", CosplayContract.SCHEMA,
                "requestId", "bad", "prompt", "unexpected", "jpeg", new byte[3]).entrySet()) {
            var malformed = input(album);
            malformed.put(extra.getKey(), extra.getValue());
            rejects(() -> outfit(malformed));
        }

        for (String source : new String[] {album, "com.amazon.mShop.android.shopping", "com.google.android.youtube", "org.mozilla.firefox"}) {
            var screen = input(source);
            screen.put("command", OutfitContract.command("character"));
            var acceptedCharacter = CosplayPolicy.validateForTarget(screen, 100, CosplayPolicy.TARGET_SCREEN_CHARACTER);
            check(acceptedCharacter.sourcePackage().equals(source));
            rejects(() -> outfit(screen));
            screen.put("sourcePackage", "com.private.payment");
            rejects(() -> CosplayPolicy.validateForTarget(screen, 100, CosplayPolicy.TARGET_SCREEN_CHARACTER));
        }
        // Even a valid linked TikTok invocation cannot cross the two confirmation routes.
        var legacy = input("com.zhiliaoapp.musically");
        legacy.put("command", CosplayContract.COMMAND);
        legacy.put("schema", CosplayContract.SCHEMA);
        long now = 100;
        rejects(() -> CosplayPolicy.validate(legacy, now));
        legacy.remove("confirmedAtElapsedMs");
        rejects(() -> CosplayPolicy.validate(legacy, 10 + CosplayContract.MAX_INVOCATION_AGE_MS));
        String character = CosplayRequestStore.prepare(CosplayPolicy.validate(legacy, now), now).ticket();
        check(CosplayRequestStore.takeOutfit(character, now) == null);
        check(CosplayRequestStore.take(character, now) != null);

        var accepted = outfit(frame);
        String ticket = CosplayRequestStore.prepare(accepted, now).ticket();
        check(CosplayRequestStore.take(ticket, now) == null);
        rejects(() -> CosplayRequestStore.prepare(accepted, 100));
        accepted.jpeg()[0] = 0;
        var request = CosplayRequestStore.takeOutfit(ticket, now);
        check(request.jpeg()[0] == -1 && request.sourcePackage().equals(album));
        check(CosplayRequestStore.takeOutfit(ticket, now) == null);
        accepted.jpeg()[0] = -1;
        frame.put("requestId", "b1".repeat(16));
        String cancelled = CosplayRequestStore.prepare(outfit(frame), now).ticket();
        CosplayRequestStore.discardOutfit(cancelled);
        check(CosplayRequestStore.takeOutfit(cancelled, now) == null);
        frame.put("requestId", "c1".repeat(16));
        String expired = CosplayRequestStore.prepare(outfit(frame), now).ticket();
        check(CosplayRequestStore.takeOutfit(expired, now + CosplayContract.TICKET_TTL_MS) == null);
        delayedConfirmation(album);
        System.out.println("Screen outfit sources, delayed confirmation, timestamp bounds, ticket isolation, cancellation, replay and expiry passed");
    }
}
