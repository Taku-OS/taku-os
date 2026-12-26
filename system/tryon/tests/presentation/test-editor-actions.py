#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Run the editor's actual tap handlers against deterministic state changes, with no Android or model."""
import os
from pathlib import Path
import re
import subprocess
import tempfile

SRC = Path(__file__).resolve().parents[2] / 'app/src/org/taku/tryon/realtime'
activity = (SRC / 'TryOnActivity.java').read_text(encoding='utf-8')
controller = (SRC / 'TryOnController.java').read_text(encoding='utf-8')


def method(source, name):
    match = re.search(r'^    [^\n]+\b' + name + r'\([^)]*\) \{.*?^    \}', source, re.M | re.S)
    if not match:
        raise AssertionError(f'Missing {name}')
    return match.group()


fixture = r'''package org.taku.tryon.realtime;
import java.net.URI;

public final class TryOnActivity {
    private static final int CAMERA = 1;
    static class Manifest { static class permission { static final String CAMERA = "camera"; } }
    record Uri(URI value) {
        static Uri parse(String raw) { return new Uri(URI.create(raw)); }
        String getScheme() { return value.getScheme(); }
        String getAuthority() { return value.getAuthority(); }
        String getPath() { return value.getPath(); }
        @Override public String toString() { return value.toString(); }
    }
    record Bundle(long revision, String mode, String reference, String prompt) {
        Bundle() { this(0, "outfit", "", ""); }
        String getString(String key, String fallback) {
            return switch (key) {
                case "mode" -> mode;
                case "referenceUri" -> reference;
                case "prompt" -> prompt;
                default -> fallback;
            };
        }
        long getLong(String key) { return "revision".equals(key) ? revision : 0; }
    }
    static class CallTryOnService {
        static boolean busy;
        static boolean busy() { return busy; }
    }
    record Request(String mode, Uri reference, String prompt, long referenceExpires, long referenceGeneration) {
        private static final boolean admittedLiveOutfit = false;
        boolean preparedTikTokOutfit() { return false; }
    }
    static class ReferenceImport {
        static long generation;
        static long generation() { return generation; }
    }
    static class TryOnController {
        static Request previous;
        static Bundle stored;
        static Bundle draft(TryOnActivity page, Bundle edit) { return stored; }
        static Bundle start(TryOnActivity page, Bundle draft) { return page.begin("start"); }
        static Bundle retry(TryOnActivity page) { return page.begin("retry"); }
        static Bundle stop(TryOnActivity page) { page.actions += "stop"; return new Bundle(); }
''' + method(controller, 'referenceGeneration') + '\n' + method(controller, 'matchesPrevious') + r'''
    }
    static class Tile {
        int loads;
        long targetGeneration, displayedGeneration;
        boolean ready(long generation) { return displayedGeneration == generation; }
        void load(String uri, long generation, boolean character, boolean expired) {
            loads++;
            targetGeneration = generation;
            displayedGeneration = -1;
        }
        void finishLoad() { displayedGeneration = targetGeneration; }
    }
    static class Prompt {
        final Prompt editText = this;
        String text = "";
        String getText() { return text; }
        void setText(String value) { text = value; }
        void setHint(String hint) {}
    }

    private static final String OUTFIT = "outfit", CHARACTER = "character";
    private static final String IMPORTED = "content://org.taku.tryon.api/reference/current";
    private TryOnStep step;
    private int reads, staleAt, renders;
    private String actions = "";
    private String mode = OUTFIT, reference = "";
    private long expires, referenceGeneration, revision = -1;
    private boolean expired, syncing;
    private static class Suggestion { int resets; void close() { resets++; } }
    private final Suggestion suggestion = new Suggestion();
    private final Tile tile = new Tile();
    private final Prompt prompt = new Prompt();

    private boolean isExpired() { return false; }

    // State can change before the tap or between the tap and the locked start check.
    private boolean stale() { return ++reads >= staleAt; }
    private void render() {
        renders++;
        step = CallTryOnService.busy() ? TryOnStep.CLOSING : TryOnStep.START;
        if (TryOnController.stored == null) return;
        syncDraft();
        boolean retry = TryOnController.matchesPrevious(mode, reference, prompt.getText(), expires, referenceGeneration);
        step = TryOnStep.next(false, CallTryOnService.busy(), !reference.isEmpty(), tile.displayedGeneration < 0,
                tile.ready(referenceGeneration), true, true, true, retry);
    }
    private void result(Bundle value) { render(); }
    private void pick() { actions += "pick"; }
    private void providerKey() { actions += "key"; }
    private void permission(String name, int request) { actions += "camera"; }
    private void openOverlay() { actions += "overlay"; }
    private Bundle begin(String operation) {
        if (!Thread.holdsLock(TryOnController.class)) throw new AssertionError("unlocked " + operation);
        actions += operation;
        CallTryOnService.busy = true;
        return new Bundle();
    }
''' + '\n'.join(method(activity, name) for name in ('act', 'startPreview', 'syncDraft')) + r'''

    private static int checks;
    private static void tap(TryOnStep shown, boolean busy, int staleAt, String expected) {
        TryOnActivity page = new TryOnActivity();
        page.step = shown;
        page.staleAt = staleAt;
        CallTryOnService.busy = busy;
        page.act();
        if (!page.actions.equals(expected) || page.renders == 0) {
            throw new AssertionError(shown + " busy=" + busy + " staleAt=" + staleAt
                    + " expected [" + expected + "] got [" + page.actions + "] renders=" + page.renders);
        }
        checks++;
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        checks++;
    }

    private static void importedImageChanges() {
        TryOnActivity page = new TryOnActivity();
        page.staleAt = Integer.MAX_VALUE;
        CallTryOnService.busy = false;
        ReferenceImport.generation = 1;
        TryOnController.stored = new Bundle(1, OUTFIT, IMPORTED, "initial prompt");
        page.render();
        page.tile.finishLoad();
        page.render();
        check(page.step == TryOnStep.START, "first imported image is ready");

        ReferenceImport.generation = 2;
        TryOnController.stored = new Bundle(3, OUTFIT, IMPORTED, "edited prompt");
        page.act();
        check(page.actions.isEmpty(), "tap with old image cannot start while next image is waiting");
        check(page.step == TryOnStep.LOADING && page.tile.loads == 2 && page.tile.targetGeneration == 2,
                "two imports with a prompt edit between refreshes reload the image");
        page.tile.finishLoad();
        page.render();
        page.act();
        check(page.actions.equals("start"), "the displayed second image can start");

        CallTryOnService.busy = false;
        TryOnController.stored = new Bundle(4, OUTFIT, IMPORTED, "final prompt");
        page.render();
        check(page.tile.loads == 2 && page.step == TryOnStep.START, "editing only the prompt keeps the loaded image");
        check(page.suggestion.resets >= 3, "changing image or briefing invalidates an old recommendation");
        TryOnController.previous = new Request(OUTFIT, Uri.parse(IMPORTED), "final prompt", 0, 2);
        page.render();
        check(page.step == TryOnStep.RETRY, "the unchanged image can be retried");

        ReferenceImport.generation = 3;
        TryOnController.stored = new Bundle(5, OUTFIT, IMPORTED, "final prompt");
        page.render();
        page.tile.finishLoad();
        page.render();
        check(page.step == TryOnStep.START, "replacing only the imported bytes clears Retry");
    }

    public static void main(String[] ignored) {
        for (TryOnStep shown : new TryOnStep[]{TryOnStep.ACTIVE, TryOnStep.CLOSING}) {
            tap(shown, true, 1, "stop");   // New frame or cleanup update before the tap.
            tap(shown, true, 3, "stop");   // Stable preview or pending cleanup.
            tap(shown, false, 1, "");      // Already ended. Refresh without starting a new draft.
        }
        for (TryOnStep shown : new TryOnStep[]{TryOnStep.REPLACE, TryOnStep.KEY, TryOnStep.CAMERA,
                TryOnStep.OVERLAY, TryOnStep.START, TryOnStep.RETRY}) {
            tap(shown, false, 1, "");      // Another editor just made the draft ready.
            tap(shown, true, 1, "");       // Another caller reserved a session.
        }
        for (TryOnStep shown : new TryOnStep[]{TryOnStep.START, TryOnStep.RETRY}) {
            tap(shown, false, 2, "");      // Concurrent change inside the start boundary.
            tap(shown, false, 3, shown == TryOnStep.START ? "start" : "retry");
        }
        importedImageChanges();
        System.out.println("Editor action checks: " + checks);
    }
}
'''

home = os.environ.get('JAVA_HOME')
javac = str(Path(home) / 'bin/javac') if home else 'javac'
java = str(Path(home) / 'bin/java') if home else 'java'
with tempfile.TemporaryDirectory(prefix='taku-editor-actions-') as directory:
    source = Path(directory) / 'TryOnActivity.java'
    source.write_text(fixture, encoding='utf-8')
    subprocess.run([javac, '--release', '17', '-encoding', 'UTF-8', '-d', directory,
                    str(source), str(SRC / 'TryOnStep.java')], check=True, timeout=30)
    subprocess.run([java, '-cp', directory, 'org.taku.tryon.realtime.TryOnActivity'],
                   check=True, timeout=15)
