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


def handler(name):
    match = re.search(r'^    private void ' + name + r'\(\) \{.*?^    \}', activity, re.M | re.S)
    if not match:
        raise AssertionError(f'Missing TryOnActivity.{name}')
    return match.group()


fixture = r'''package org.taku.tryon.realtime;

public final class TryOnActivity {
    private static final int CAMERA = 1;
    static class Manifest { static class permission { static final String CAMERA = "camera"; } }
    static class Bundle {}
    static class CallTryOnService {
        static boolean busy;
        static boolean busy() { return busy; }
    }
    static class TryOnController {
        static Bundle start(TryOnActivity page, Bundle draft) { return page.begin("start"); }
        static Bundle retry(TryOnActivity page) { return page.begin("retry"); }
        static Bundle stop(TryOnActivity page) { page.actions += "stop"; return new Bundle(); }
    }

    private TryOnStep step;
    private int reads, staleAt, renders;
    private String actions = "";

    // State can change before the tap or between the tap and the locked start check.
    private boolean stale() { return ++reads >= staleAt; }
    private void render() {
        renders++;
        step = CallTryOnService.busy() ? TryOnStep.CLOSING : TryOnStep.START;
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
''' + handler('act') + '\n' + handler('startPreview') + r'''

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
