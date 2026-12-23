#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Exercise the real in-memory reference and private review activity with a fake clock and no Android, model or camera."""
import os
from pathlib import Path
import re
import subprocess
import tempfile

SRC = Path(__file__).resolve().parents[2] / 'app/src/org/taku/tryon/realtime'


def with_host_types(name):
    text = (SRC / (name + '.java')).read_text(encoding='utf-8')
    return re.sub(r'^import android\..*;\n', '', text, flags=re.M)


fixture = r'''package org.taku.tryon.realtime;
import java.util.Arrays;

record Uri(String getScheme, String id) {
    static Uri fromParts(String scheme, String id, String ignored) { return new Uri(scheme, id); }
}
class SystemClock { static long now; static long elapsedRealtime() { return now; } }
class Looper { static Looper getMainLooper() { return new Looper(); } }
class Handler {
    Handler(Looper ignored) {}
    void postDelayed(Runnable action, long delay) {}
    void removeCallbacksAndMessages(Object ignored) {}
}
class RealtimeImage {
    static RealtimeImage fromJpeg(byte[] bytes) { throw new AssertionError("unexpected video path"); }
}
record Intent(String token) { String getStringExtra(String key) { return token; } }
class WindowManager { static class LayoutParams { static int FLAG_SECURE = 1; } }
class Bitmap { void recycle() {} }
class BitmapFactory {
    static class Options { int inSampleSize; }
    static Bitmap decodeByteArray(byte[] bytes, int from, int count, Options options) { return new Bitmap(); }
}
class CallTryOnService { static boolean busy; static boolean busy() { return busy; } }
class ScreenOutfitFeedback {
    static Uri handle;
    static ScreenOutfitReference.Selection takeReview(String token) {
        return "one-use".equals(token) ? ScreenOutfitReference.takeForReview(handle) : null;
    }
}
class DirectOutfitTryOnActivity {
    String mode;
    boolean closed;
    int starts;
    byte[] image;
    long deadline;
    ScreenOutfitCard card;
    void receive(Intent launch) {}
    void onPause() {}
    void onDestroy() {}
    void finish() { closed = true; }
    boolean isFinishing() { return closed; }
    boolean hasWindowFocus() { return true; }
    DirectOutfitTryOnActivity getWindow() { return this; }
    void addFlags(int flags) {}
    void card(ScreenOutfitCard next) { card = next; }
    void bridge() { card = null; }
    void confirmed(byte[] jpeg, long expires) { image = jpeg; deadline = expires; }
    void startConfirmed() { starts++; }
}
class ScreenOutfitCard {
    Runnable tryOn;
    boolean ready;
    void setReady(boolean ready) { this.ready = ready; }
    void clearThumbnail() {}
    static ScreenOutfitCard expired(Object owner, Runnable close) { return new ScreenOutfitCard(); }
    static ScreenOutfitCard review(Object owner, Bitmap photo, Runnable cancel, Runnable tap) {
        ScreenOutfitCard card = new ScreenOutfitCard(); card.tryOn = tap; return card;
    }
}
public class ReviewTest {
    static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    static ScreenOutfitReviewActivity open(long expires) {
        ScreenOutfitFeedback.handle = ScreenOutfitReference.hold(new byte[]{7}, expires, "character");
        ScreenOutfitReviewActivity page = new ScreenOutfitReviewActivity();
        page.receive(new Intent("one-use"));
        check(page.starts == 0 && page.image == null, "review alone never authorizes a model call");
        return page;
    }
    public static void main(String[] args) {
        Uri stale = ScreenOutfitReference.hold(new byte[]{8}, 200, "outfit");
        var page = open(100);
        check(ScreenOutfitReference.takeForReview(stale) == null, "superseded reference");
        check(ScreenOutfitReference.takeForReview(ScreenOutfitFeedback.handle) == null, "single-use review");
        Runnable tap = page.card.tryOn;
        CallTryOnService.busy = true;
        tap.run();
        check(page.starts == 0 && !page.card.ready, "no session while cleanup holds resources");
        CallTryOnService.busy = false;
        SystemClock.now = 99;
        tap.run();
        tap.run();
        check("character".equals(page.mode) && page.starts == 1 && page.deadline == 100 && Arrays.equals(page.image, new byte[]{7}),
                "one new session, original crop and deadline");

        page = open(120);
        tap = page.card.tryOn;
        SystemClock.now = 120;
        tap.run();
        check(page.starts == 0 && page.card.tryOn == null, "expired while reviewing");
        page = open(120);
        check(page.card.tryOn == null, "expired before opening");
        page = open(160);
        tap = page.card.tryOn;
        page.onPause();
        tap.run();
        check(page.starts == 0, "backgrounded review cannot authorize");
        page = open(160);
        tap = page.card.tryOn;
        ScreenOutfitReviewActivity.dismissCurrent();
        tap.run();
        check(page.starts == 0 && page.closed, "Stop clears the pending review");
        System.out.println("Screen outfit review: explicit consent, expiry, cleanup and cancellation passed");
    }
}
'''

jdk = Path(os.environ['JAVA_HOME']) / 'bin' if os.environ.get('JAVA_HOME') else Path()
with tempfile.TemporaryDirectory(prefix='taku-outfit-review-') as directory:
    root = Path(directory)
    (root / 'ReviewTest.java').write_text(fixture, encoding='utf-8')
    for name in ('ScreenOutfitReference', 'ScreenOutfitReviewActivity'):
        (root / (name + '.java')).write_text(with_host_types(name), encoding='utf-8')
    subprocess.run([str(jdk / 'javac'), '--release', '17', '-encoding', 'UTF-8', '-d', directory,
                    *map(str, root.glob('*.java'))], check=True, timeout=30)
    subprocess.run([str(jdk / 'java'), '-cp', directory, 'org.taku.tryon.realtime.ReviewTest'],
                   check=True, timeout=15)
