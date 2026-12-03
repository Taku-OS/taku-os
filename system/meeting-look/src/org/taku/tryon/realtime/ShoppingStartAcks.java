// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** Process-local reference-specific startup receipts. No images, credentials or replay permission. */
final class ShoppingStartAcks<T> {
    enum State { PENDING, ATTACHED, FAILED, CANCELLED }
    private record Receipt<T>(State state, String error, String prompt, T presentation) {}
    private static final int MAX_RECEIPTS = 64;
    private final Map<String, Receipt<T>> receipts = new LinkedHashMap<>();

    synchronized boolean register(String id) {
        return register(id, null);
    }
    /** A recognized outfit description travels with its exact one-shot reference, never an Intent. */
    synchronized boolean register(String id, String prompt) {
        return register(id, prompt, null);
    }
    /** The same shared presentation object moves once to its exact reference's service owner. */
    synchronized boolean register(String id, String prompt, T presentation) {
        if (prompt != null && (prompt.isBlank() || prompt.length() > 2000
                || prompt.codePoints().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\t'))) return false;
        if (id == null || id.isBlank() || receipts.containsKey(id)) return false;
        if (receipts.size() >= MAX_RECEIPTS) {
            Iterator<Receipt<T>> old = receipts.values().iterator();
            while (old.hasNext()) {
                State state = old.next().state;
                if (state == State.FAILED || state == State.CANCELLED) { old.remove(); break; }
            }
        }
        if (receipts.size() >= MAX_RECEIPTS) return false;
        receipts.put(id, new Receipt<>(State.PENDING, "", prompt, presentation)); return true;
    }

    /** Legacy in-app callers may not pre-register. A terminal receipt never permits a restart. */
    synchronized boolean accept(String id) {
        Receipt<T> receipt = receipts.get(id);
        return receipt == null ? register(id) : receipt.state == State.PENDING;
    }
    synchronized boolean pending(String id) {
        Receipt<T> receipt = receipts.get(id); return receipt != null && receipt.state == State.PENDING;
    }
    synchronized String takePrompt(String id) {
        Receipt<T> receipt = receipts.get(id);
        if (receipt == null || receipt.state != State.PENDING) return null;
        receipts.put(id, new Receipt<>(receipt.state, receipt.error, null, receipt.presentation));
        return receipt.prompt;
    }
    synchronized T takePresentation(String id) {
        Receipt<T> receipt = receipts.get(id);
        if (receipt == null || receipt.state != State.PENDING) return null;
        receipts.put(id, new Receipt<>(receipt.state, receipt.error, receipt.prompt, null));
        return receipt.presentation;
    }
    synchronized boolean attached(String id) {
        if (!pending(id)) return false;
        receipts.put(id, new Receipt<>(State.ATTACHED, "", null, null)); return true;
    }
    synchronized void fail(String id, String error) {
        Receipt<T> receipt = receipts.get(id);
        if (receipt == null || receipt.state == State.CANCELLED || receipt.state == State.FAILED) return;
        receipts.put(id, new Receipt<>(State.FAILED, error == null || error.isBlank() ? "Could not open the camera window. Please try again." : error, null, null));
    }
    synchronized void cancel(String id) {
        Receipt<T> receipt = receipts.get(id);
        if (receipt == null || receipt.state == State.FAILED || receipt.state == State.CANCELLED) return;
        receipts.put(id, new Receipt<>(State.CANCELLED, "This try-on was cancelled. Confirm again to retry.", null, null));
    }
    synchronized State state(String id) {
        Receipt<T> receipt = receipts.get(id); return receipt == null ? null : receipt.state;
    }
    synchronized String failure(String id) {
        Receipt<T> receipt = receipts.get(id); return receipt == null ? "" : receipt.error;
    }
}
