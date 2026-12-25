package org.agentos.assistant;

import android.content.Context;

/** A phone without the audio engine. */
final class AudioEngine {
    static boolean available(Context context) { return false; }
}
