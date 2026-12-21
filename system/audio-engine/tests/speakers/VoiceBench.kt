// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import com.k2fsa.sherpa.onnx.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

private fun samples(file:File):FloatArray {
    val raw=file.readBytes()
    require(raw.size in 2..(32000*310) && raw.size%2==0)
    val b=ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    return FloatArray(b.remaining()) { b.get()/32768f }
}
private fun norm(a:FloatArray):FloatArray {
    val m=sqrt(a.sumOf { it.toDouble()*it })
    require(m>0 && m.isFinite())
    return FloatArray(a.size) { (a[it]/m).toFloat() }
}
private fun extract(net:SpeakerEmbeddingExtractor, x:FloatArray):FloatArray {
    val s=net.createStream()
    try {
        s.acceptWaveform(x,16000)
        s.inputFinished()
        check(net.isReady(s))
        return norm(net.compute(s))
    } finally { s.release() }
}

fun main(args:Array<String>) {
    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
    val (model,mode,dir)=args
    val root=File(dir)
    val cfg=SpeakerEmbeddingExtractorConfig(model,1,false,"cpu")
    val start=System.nanoTime()
    val meetings=root.listFiles()!!.filter { it.name.endsWith(".pcm") }.sorted()
    require(meetings.isNotEmpty())
    if (mode=="verify" || mode=="cuts") {
        val net=SpeakerEmbeddingExtractor(null,cfg)
        println("init\t${System.nanoTime()-start}\t${net.dim()}")
        try {
            for (meeting in meetings) {
                val name=meeting.nameWithoutExtension
                val x=samples(meeting)
                val refs=mutableListOf<Triple<String,Int,FloatArray>>()
                for (f in root.listFiles()!!.filter { it.name.startsWith("$name-") && it.extension=="enroll" }.sorted()) {
                    val y=samples(f)
                    val before=System.nanoTime()
                    val parts=List(12) { extract(net,y.copyOfRange(80000*it,80000*(it+1))) }
                    println("enroll\t$name\t${System.nanoTime()-before}")
                    for (n in listOf(2,6,12)) {
                        val mean=FloatArray(net.dim()) { i -> parts.take(n).sumOf { it[i].toDouble() }.toFloat() }
                        refs.add(Triple(f.nameWithoutExtension.substringAfter('-'),n*5,norm(mean)))
                    }
                }
                if (mode=="cuts") {
                    val vad=RecordingVad(File("models").takeIf { it.isDirectory } ?: File("/system_ext/etc/taku-audio/models"))
                    val accepted=mutableListOf<Pair<Long,FloatArray>>()
                    val slices=SpeechSlices({_,_->}) { from,to,data ->
                        val before=System.nanoTime()
                        val y=FloatArray(data.size) { data[it]/32768f }
                        if (to-from>=3000) {
                            val v=extract(net,y)
                            val a=extract(net,y.copyOfRange(0,y.size/2))
                            val b=extract(net,y.copyOfRange(y.size/2,y.size))
                            fun cos(a:FloatArray,b:FloatArray)=a.indices.sumOf { (a[it]*b[it]).toDouble() }
                            val consistent=cos(a,b)
                            println("cut\t$name\t$from\t$to\t$consistent")
                            for ((speaker,n,ref) in refs) if (n==30) {
                                println("owner\t$name\t$from\t$speaker\t${cos(v,ref)}\t${minOf(cos(a,ref),cos(b,ref))}")
                            }
                            for ((at,other) in accepted) println("pair\t$name\t$at\t$from\t${cos(v,other)}")
                            accepted.add(from to v)
                        }
                        println("clip\t$name\t${data.size}\t${System.nanoTime()-before}")
                    }
                    try {
                        for (i in x.indices step 512) {
                            val frame=ShortArray(512) { ((x.getOrNull(i+it) ?: 0f)*32768f).toInt().toShort() }
                            slices.accept(frame,vad.active(frame))
                        }
                        slices.flush()
                    } finally { vad.release() }
                    continue
                }
                for (row in root.resolve("$name.test").readLines()) {
                    val (a,b,label,group)=row.split(" ")
                    val clip=x.copyOfRange(a.toInt(),b.toInt())
                    val before=System.nanoTime()
                    val v=extract(net,clip)
                    val cost=System.nanoTime()-before
                    println("clip\t$name\t${clip.size}\t$cost")
                    for ((speaker,n,ref) in refs) {
                        val score=v.indices.sumOf { (v[it]*ref[it]).toDouble() }
                        println("trial\t$name\t$n\t$label\t$speaker\t$group\t${clip.size}\t$score")
                    }
                }
            }
        } finally { net.release() }
    } else {
        val diar=OfflineSpeakerDiarization(null,OfflineSpeakerDiarizationConfig(
            OfflineSpeakerSegmentationModelConfig(OfflineSpeakerSegmentationPyannoteModelConfig("seg.onnx",0.5f),1,false,"cpu"),
            cfg,FastClusteringConfig(-1,mode.removePrefix("s").toFloat(),false),0.2f,0.3f))
        println("init\t${System.nanoTime()-start}")
        try {
            for (f in meetings) {
                val x=samples(f)
                val before=System.nanoTime()
                if (mode.startsWith("s")) {
                    // Reconstruct only whole retained VAD spans, replacing every gap with zeros.
                    val vad=RecordingVad(File("models").takeIf { it.isDirectory } ?: File("/system_ext/etc/taku-audio/models"))
                    val retained=FloatArray(x.size)
                    val slices=SpeechSlices({_,_->}) { from,_,data ->
                        val offset=from.toInt()*16
                        for (j in 0 until minOf(data.size,x.size-offset)) retained[offset+j]=data[j]/32768f
                    }
                    try {
                        for (i in x.indices step 512) {
                            val frame=ShortArray(512) { ((x.getOrNull(i+it) ?: 0f)*32768f).toInt().toShort() }
                            slices.accept(frame,vad.active(frame))
                        }
                        slices.flush()
                    } finally { vad.release() }
                    retained.copyInto(x)
                }
                val rows=diar.process(x)
                println("clip\t${f.nameWithoutExtension}\t${x.size}\t${System.nanoTime()-before}")
                for (r in rows) println("seg\t${f.nameWithoutExtension}\t${r.start}\t${r.end}\t${r.speaker}")
            }
        } finally { diar.release() }
    }
    println(File("/proc/self/status").readLines().first { it.startsWith("VmHWM:") })
}
