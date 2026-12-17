// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.io.File
import org.json.JSONObject

object ModelResources {
    /** ROM models are read-only, survive data wipes, and update with the image.
     * Standalone development installs keep using the verified private pack. */
    fun root(context: android.content.Context): File {
        val system = File("/system_ext/etc/taku-audio/models")
        return if (File(system, "manifest.json").isFile) system else File(context.filesDir, "models")
    }
    fun ttsReady(base: File): Boolean = runCatching {
        val required=listOf("tts/model.onnx","tts/voices.bin","tts/tokens.txt","tts/lexicon-us-en.txt","tts/lexicon-zh.txt","tts/date-zh.fst","tts/number-zh.fst","tts/phone-zh.fst")
        val sizes=manifest(base)
        required.all { path -> val file=File(base,path);file.isFile && file.length()==sizes[path] } && File(base,"tts/espeak-ng-data").isDirectory && File(base,"tts/dict").isDirectory
    }.getOrDefault(false)
    /** Silero VAD for "Hey Taku" (`vad/silero_vad.onnx`), present and matching its manifest size. */
    fun vadModel(base: File): File = File(base, "vad/silero_vad.onnx")
    fun vadReady(base: File): Boolean = runCatching {
        val size=manifest(base)["vad/silero_vad.onnx"] ?: return@runCatching false
        vadModel(base).let { it.isFile && it.length()==size }
    }.getOrDefault(false)
    /** The bilingual keyword spotter (`kws/`): encoder, decoder, joiner and tokens, each matching the manifest. */
    fun kwsReady(base: File): Boolean = runCatching {
        val sizes=manifest(base)
        listOf("kws/encoder.onnx","kws/decoder.onnx","kws/joiner.onnx","kws/tokens.txt").all { path ->
            val size=sizes[path];val file=File(base,path);size!=null && file.isFile && file.length()==size
        }
    }.getOrDefault(false)
    fun ready(base: File, language: String): Boolean = runCatching {
        val role=if(language=="zh-CN") "asr-zh" else "asr"
        var count=0
        for((path,size) in manifest(base)) {
            if(path.startsWith("$role/") && (path.endsWith(".onnx") || path.endsWith("tokens.txt"))) {
                val file=File(base,path)
                check(file.isFile && file.length()==size);count++
            }
        }
        count==4
    }.getOrDefault(false)

    private class Manifest(val path: String, val modified: Long, val length: Long, val sizes: Map<String,Long>)
    /**
     * The last parsed manifest. `audio.capabilities` and dictation opens run on the engine's main looper (the
     * Messenger IPC thread) and check readiness several times per request; the file is parsed again only
     * when it changed.
     */
    @Volatile private var cached: Manifest? = null

    private fun manifest(base: File): Map<String,Long> {
        val file=File(base,"manifest.json")
        val modified=file.lastModified();val length=file.length()
        cached?.takeIf { it.path==file.path && it.modified==modified && it.length==length }?.let { return it.sizes }
        val files=JSONObject(file.readText()).getJSONArray("files")
        val sizes=LinkedHashMap<String,Long>()
        for(i in 0 until files.length()){val entry=files.getJSONObject(i);sizes[entry.getString("path")]=entry.getLong("size")}
        cached=Manifest(file.path,modified,length,sizes)
        return sizes
    }
}
