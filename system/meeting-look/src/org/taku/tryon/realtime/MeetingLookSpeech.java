// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import java.util.ArrayList;
import java.util.Locale;
import org.agentos.assistant.SpeechRecognitionProvider;

/** Bounded thin adapter for the same Android speech provider used by the system composer. */
final class MeetingLookSpeech implements AutoCloseable {
    interface Listener {
        void phase(String phase);
        void partial(String text);
        void level(float rms);
        void completed(String text);
        void failed(String message);
    }
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Context context;
    private final Listener listener;
    private SpeechRecognizer recognizer;
    private boolean closed, ready, finishing;
    private final Runnable readyTimeout = () -> fail("Voice input did not become ready. Try again or type your request.");
    private final Runnable captureTimeout = this::finish;
    private final Runnable finalTimeout = () -> fail("Voice input did not return a result. Try again or type your request.");

    MeetingLookSpeech(Context context, Listener listener) { this.context = context; this.listener = listener; }
    void start() {
        if (closed || recognizer != null) return;
        listener.phase("speech_preparing");
        try {
            recognizer = SpeechRecognitionProvider.create(context);
            recognizer.setRecognitionListener(new RecognitionListener() {
                public void onReadyForSpeech(Bundle ignored) {
                    if (closed || ready) return;
                    ready = true; main.removeCallbacks(readyTimeout); listener.phase("listening");
                    main.postDelayed(captureTimeout, 15_000);
                }
                public void onBeginningOfSpeech() { }
                public void onRmsChanged(float value) {
                    if (!closed && ready && !finishing && Float.isFinite(value)) listener.level(Math.max(0f, Math.min(1f, value / 10f)));
                }
                public void onBufferReceived(byte[] ignored) { }
                public void onPartialResults(Bundle result) {
                    if (closed || !ready || finishing) return;
                    String text = first(result);
                    if (text != null) listener.partial(text);
                }
                public void onEvent(int type, Bundle extras) { }
                public void onEndOfSpeech() { if (!closed && ready) awaitFinal(); }
                public void onError(int error) {
                    if (!closed) fail(error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                            ? "I did not catch that. Try again or type your request." : "Voice input is unavailable. Type your request or try again.");
                }
                public void onResults(Bundle result) {
                    if (closed) return;
                    String text = first(result);
                    if (!ready || text == null) { fail("I did not catch that. Try again or type your request."); return; }
                    close(); listener.completed(text);
                }
            });
            Intent input = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
            recognizer.startListening(input); main.postDelayed(readyTimeout, 8_000);
        } catch (RuntimeException unavailable) { fail("Voice input is unavailable. Type your request or try again."); }
    }
    void finish() {
        if (closed || !ready || finishing || recognizer == null) return;
        awaitFinal();
        try { recognizer.stopListening(); }
        catch (RuntimeException unavailable) { fail("Could not finish voice input. Type your request or try again."); }
    }
    private void awaitFinal() {
        if (closed || finishing) return;
        finishing = true; main.removeCallbacks(captureTimeout); listener.level(0f);
        listener.phase("speech_processing"); main.postDelayed(finalTimeout, 10_000);
    }
    private void fail(String message) { if (!closed) { close(); listener.failed(message); } }
    @Override public void close() {
        if (closed) return; closed = true;
        main.removeCallbacks(readyTimeout); main.removeCallbacks(captureTimeout); main.removeCallbacks(finalTimeout);
        SpeechRecognizer owned = recognizer; recognizer = null;
        if (owned != null) {
            try { owned.cancel(); } catch (RuntimeException ignored) { }
            try { owned.destroy(); } catch (RuntimeException ignored) { }
        }
    }
    private static String first(Bundle result) {
        ArrayList<String> values = result == null ? null : result.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        String value = values == null || values.isEmpty() ? null : values.get(0);
        if (value == null || value.isBlank() || value.length() > 1000 || value.indexOf('\u0000') >= 0) return null;
        StringBuilder clean = new StringBuilder();
        for (int offset = 0; offset < value.length();) {
            int point = value.codePointAt(offset); offset += Character.charCount(point);
            clean.appendCodePoint(Character.isISOControl(point) ? ' ' : point);
        }
        return clean.toString().trim();
    }
}
