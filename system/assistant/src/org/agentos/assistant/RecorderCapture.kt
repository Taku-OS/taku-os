package org.agentos.assistant

import java.io.File
import java.util.function.Consumer

/** Java-facing adapter; all capture/encoding and SELinux-safe writes stay in the shared recorder. */
internal class RecorderCapture(file: File, maxBytes: Long, failed: Consumer<String>) {
    private val recorder = MicrophoneAacRecorder(file, maxBytes) { failed.accept(it) }
    fun start() = recorder.start()
    fun stop() = recorder.stop()
    fun release() = recorder.release()
}
