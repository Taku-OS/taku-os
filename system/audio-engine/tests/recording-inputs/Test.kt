// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.media.*
import android.os.SystemClock
import java.nio.file.Files

internal class RecordingDecoder(service:RecordingService,model:String) {
    init { check(model == RecordingConfig.DEFAULT_ASR) }
    fun utterance(pcm:ShortArray) = when (pcm.first().toInt()) {
        1 -> ""
        2 -> error("decode failed")
        else -> "本地测试，OK？"
    }
    fun close() {}
}
class RecordingService {
    var playing=false
    fun mediaPlaying() = playing
    val mainExecutor=Any()
    val packageManager=android.content.pm.PackageManager()
    var grant=0
    fun checkSelfPermission(name:String)=grant
    data class Battery(val percent:Int,val charging:Boolean)
    var battery=Battery(80,false)
    fun <T> getSystemService(type:Class<T>)=type.getConstructor().newInstance()
}

class PlatformCallCapture(s:RecordingService,uid:Int,mic:Boolean) {
    companion object {
        const val COPY_PERMISSION="copy"
        fun clientUid(c: AudioRecordingConfiguration)=c.uid
        fun playingUids(audio:AudioManager)=audio.players
        fun telephony(source:Int)=AudioRecord(source)
    }
    private val copy=AudioRecord(10)
    fun playbackCopy()=copy
    fun close()=copy.release()
}

fun main() {
    val dir=Files.createTempDirectory("inputs").toFile()
    try {
        val log=RecordingEvents(dir)
        val service=RecordingService()
        val monitor=RecordingMonitor(service)
        monitor.start()
        val inputs=RecordingInputs(service,monitor,log)
        val audio=monitor.audio
        fun clients(vararg c:AudioRecordingConfiguration) = audio.recordings.onRecordingConfigChanged(c.toMutableList())
        fun read():RecordingInputs.Frame {
            SystemClock.now+=1100
            monitor.drain(log,SystemClock.now)
            return inputs.read()!!
        }
        val mic=AudioRecordingConfiguration(106,10290,"org.agentos.audio",6)
        val second=AudioRecordingConfiguration(200,12345,"org.example",1)
        val live=AudioRecordingConfiguration(201,10291,"org.agentos.agent",7)
        check(read().state.source=="ambient")
        service.battery=RecordingService.Battery(8,false)
        monitor.power.isPowerSaveMode=true
        monitor.power.isDeviceIdleMode=true
        clients(mic,second)
        check(read().state.source=="ambient" && AudioRecord.open==1)
        clients(mic.copy(isClientSilenced=true),second)
        check(read().state.reason=="ANDROID_SILENCED" && read().pcm==null)
        clients(mic)
        check(read().state.source=="ambient")
        clients(mic,live)
        audio.players=listOf(10291)
        service.grant=-1
        check(read().state.let { it.context=="live" && it.route=="mic" })
        service.grant=0
        check(read().let { it.state.route=="mic+playback" && it.pcm!!.all { v -> v.toInt()==800 } })
        clients(mic.copy(isClientSilenced=true),live)
        check(read().state.route=="playback")
        clients(mic)
        audio.modes.onModeChanged(2)
        check(read().state.route=="mic+voiceCall")
        audio.modes.onModeChanged(0)
        check(read().state.source=="ambient")
        AudioRecord.failures=setOf(4)
        audio.modes.onModeChanged(2)
        check(read().state.route=="mic+downlink")
        inputs.close()
        check(AudioRecord.open==0)
        monitor.close()
        val index=RecordingIndex(dir)
        var quiet=0L
        val jobs=mutableListOf<Long>()
        val slices=SpeechSlices({ a,b -> quiet+=b-a },{ a,b,pcm ->
            check(pcm.size.toLong()==(b-a)*16)
            jobs.add(b-a)
        })
        val block=ShortArray(512)
        repeat(500){ slices.accept(block,false) }
        check(jobs.isEmpty())
        repeat(10){ slices.accept(block,true) }
        repeat(15){ slices.accept(block,false) }
        check(jobs.single()==(8+10+15)*32L)
        repeat(260){ slices.accept(block,true) }
        slices.flush()
        check(jobs[1]==8000L && jobs[2]==320L)
        check(quiet+jobs.sum()==785*32L)
        val meter=RecordingMetrics()
        repeat(32) { meter.add(ShortArray(512){ 5 }) }
        val stats=meter.snapshot()
        check(stats.getInt("tailSamples")==384)
        check(stats.getJSONArray("levels").getJSONObject(0).getDouble("rms")==5.0)
        val timeline=RecordingTimeline(service,index,log) {}
        fun write(context:String,route:String?) {
            val state=RecordingState.select(false,true,context,route,"ANDROID_SILENCED")
            timeline.write(RecordingInputs.Frame(state,if(route==null) null else ShortArray(512){100}))
        }
        repeat(160) { write("ambient","mic") }
        write("communication","mic+playback")
        repeat(4) { write("communication",null) }
        write("ambient","mic")
        timeline.finish("USER")
        val rows=log.snapshot()
        check(rows.count { it.getString("type")=="gap" }==1)
        check(rows.count { it.getString("type")=="recovered" }==1)
        check(rows.filter { it.getString("type")=="segmentClosed" }.map { it.getString("source") }==
            listOf("ambient","call","ambient"))
        check(rows.first { it.getString("type")=="level" }.getInt("rms")==100)
        check(index.list().sumOf { it.durationMs }==162*32L)
        check(index.list().single { it.source=="call" }.route=="mic+playback")
        val types=log.snapshot().map { it.getString("type") }
        check(types.containsAll(listOf("clientJoined","clientLeft","silenced","unsilenced","mode","battery","powerSave","doze","thermal")))
        val query=org.json.JSONObject().put("sinceMinutes",1)
        check(index.transcript(query).getJSONObject("coverage").getLong("silenceMs")>0)
        val pending=index.begin(System.currentTimeMillis()-10000)
        index.progress(pending.id,1000)
        val asr=RecordingAsr(service,index)
        asr.submit(pending.id,0,200,ShortArray(3200) { 1 })
        asr.submit(pending.id,200,400,ShortArray(3200) { 2 })
        asr.submit(pending.id,400,1000,ShortArray(9600))
        asr.finish()
        val deadline=System.nanoTime()+3000000000
        while (asr.status().getInt("recognized")==0) {
            check(System.nanoTime()<deadline)
            Thread.sleep(10)
        }
        val report = asr.status()
        check(report.getString("model") == RecordingConfig.DEFAULT_ASR)
        check(report.getInt("failures") == 1 && report.getInt("empty") == 1)
        check(report.getInt("recognized") == 1 && report.getInt("dropped") == 0)
        check(!report.toString().contains("本地测试"))
        check(index.transcript(query).getJSONArray("utterances").getJSONObject(0).getString("text") == "本地测试，OK？")
        index.abandon(pending)
        check(index.transcript(query).getJSONArray("utterances").length()==0)
        RecordingCapture.speechOnly=true
        service.playing=true
        val recorder=RecordingTimeline(service,index,log) {}
        val ambient=RecordingState.select(false,true,"ambient","mic","ANDROID_SILENCED")
        for (i in 0 until 100) recorder.write(RecordingInputs.Frame(ambient,ShortArray(512){ if (i in 40..59) 8000 else 0 }))
        recorder.finish("USER")
        val span=index.list().single { it.speech }
        check(span.media && span.durationMs==(8+20+15)*32L)
        service.playing=false
        for ((i,expected) in listOf("local","remote",null).withIndex()) {
            val split=RecordingTimeline(service,index,log) {}
            val state=RecordingState("call","mic+downlink")
            for (j in 0 until 50) {
                val high=if(j in 10..29) 8000 else 0
                split.write(RecordingInputs.Frame(state,ShortArray(512){high.toShort()},
                    if(i==0) 0 else high,if(i==1) 0 else high))
            }
            split.finish("USER")
            check(index.list().count { it.route=="mic+downlink" && it.side==expected }==1)
        }
        println("RecordingInputsTest passed: low battery, saver, idle, clients, silence, Live mix, partial and cellular fallback")
    } finally { dir.deleteRecursively() }
}

object ModelResources {
    fun root(s: RecordingService)=java.io.File(".")
    fun vadModel(f: java.io.File)=f
}
internal object RecordingCapture {
    var speechOnly=false
    fun settings()=RecordingConfig(vad=true,speechOnly=speechOnly)
    fun level(rms:Int,peak:Int) {}
}
class RecordingCodec(val file:java.io.File) {
    var samples=0L
    fun append(bytes:ByteArray) { file.appendBytes(bytes); samples+=bytes.size/2 }
    fun finish()=samples/16
    fun close() {}
}
