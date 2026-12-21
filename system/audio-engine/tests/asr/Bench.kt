// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import com.k2fsa.sherpa.onnx.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

private fun offline(kind: String, dir: File): OfflineRecognizer {
    fun file(prefix: String) = dir.listFiles()!!.single {
        it.name.startsWith(prefix) && it.name.endsWith(".onnx")
    }.path
    val model = OfflineModelConfig(numThreads=1, tokens="$dir/tokens.txt")
    val config = OfflineRecognizerConfig(modelConfig=model)
    when (kind) {
        "sense" -> model.senseVoice=OfflineSenseVoiceModelConfig(model=file("model"), language="auto", useInverseTextNormalization=true)
        "para" -> model.paraformer=OfflineParaformerModelConfig(model=file("model"))
        "aed" -> model.fireRedAsr=OfflineFireRedAsrModelConfig(encoder=file("encoder"), decoder=file("decoder"))
        "ctc" -> model.fireRedAsrCtc=OfflineFireRedAsrCtcModelConfig(model=file("model"))
        "qwen" -> {
            model.tokens=""
            model.qwen3Asr=OfflineQwen3AsrModelConfig(convFrontend=file("conv"), encoder=file("encoder"),
                decoder=file("decoder"), tokenizer="$dir/tokenizer", maxNewTokens=128)
        }
        "x", "hot" -> {
            model.transducer=OfflineTransducerModelConfig(encoder=file("encoder"),decoder=file("decoder"),joiner=file("joiner"))
            config.decodingMethod="modified_beam_search"
            if (kind=="hot") {
                model.modelingUnit="bpe"
                model.bpeVocab="$dir/bpe.vocab"
                config.hotwordsFile="$dir/hotwords.txt"
            }
        }
        else -> error(kind)
    }
    return OfflineRecognizer(config=config)
}

private fun pcm(file: File): ShortArray {
    val b=ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
    require(b.getInt(0)==0x46464952 && b.getInt(8)==0x45564157 && b.getInt(16)==16 &&
        b.getInt(20)==65537 && b.getInt(24)==16000 && b.getShort(34).toInt()==16 &&
        b.getInt(36)==0x61746164 && b.getInt(40)==b.limit()-44)
    b.position(44)
    return ShortArray(b.remaining()/2).also { b.asShortBuffer().get(it) }
}

fun main(args: Array<String>) {
    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
    val (kind, path, data)=args
    val base=File("/system_ext/etc/taku-audio/models").takeIf { it.isDirectory } ?: File("models")
    val before=System.nanoTime()
    val vad=RecordingVad(base)
    if (kind=="vad") {
        try {
            for (file in File(data).listFiles()!!.filter { it.extension=="wav" }.sorted()) {
                val samples=pcm(file)
                vad.reset()
                val scores = samples.indices.step(512).map { i ->
                    vad.score(samples.copyOfRange(i,minOf(samples.size,i+512)).copyOf(512))
                }
                for (threshold in listOf(.5f,.3f,.2f,.1f)) {
                    var retained=0L
                    val slices=SpeechSlices({_,_->}) { a,b,_ ->
                        retained+=minOf(samples.size.toLong(),b*16)-a*16
                    }
                    scores.forEach { slices.accept(ShortArray(512),it>=threshold) }
                    slices.flush()
                    println(listOf(file.nameWithoutExtension,threshold,samples.size,retained).joinToString("\t"))
                }
            }
        } finally { vad.release() }
        return
    }
    val online=if (kind=="base") StreamingRecognizer(base,"zh-CN",1) { _,_ -> } else null
    val decoder=if (online==null) offline(kind,File(path)) else null
    println("init\t${System.nanoTime()-before}")
    try {
        for (file in File(data).listFiles()!!.filter { it.extension=="wav" }.sorted()) {
            val samples=pcm(file)
            val texts=mutableListOf<String>()
            val start=System.nanoTime()
            vad.reset()
            val slices=SpeechSlices({_,_->}) { _,_,clip ->
                texts += online?.utterance(clip) ?: decoder!!.let {
                    val stream=it.createStream()
                    try {
                        stream.acceptWaveform(FloatArray(clip.size) { i -> clip[i]/32768f },16000)
                        it.decode(stream)
                        it.getResult(stream).text.trim()
                    } finally { stream.release() }
                }
            }
            for (i in samples.indices step 512) {
                val frame=samples.copyOfRange(i,minOf(samples.size,i+512)).copyOf(512)
                slices.accept(frame,vad.score(frame) >= (System.getenv("VAD_THRESHOLD")?.toFloat() ?: 0.5f))
            }
            slices.flush()
            val elapsed=System.nanoTime()-start
            println(listOf("clip",file.nameWithoutExtension,samples.size,elapsed,texts.size,
                texts.count { it.isBlank() },texts.joinToString(" ").replace(Regex("\\s+")," ")).joinToString("\t"))
        }
        println(File("/proc/self/status").readLines().first { it.startsWith("VmHWM:") })
    } finally { online?.close(); decoder?.release(); vad.release() }
}
