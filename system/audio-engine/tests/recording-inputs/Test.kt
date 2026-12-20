// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.media.*
import android.os.SystemClock
import java.nio.file.Files

class RecordingService {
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
        println("RecordingInputsTest passed: low battery, saver, idle, clients, silence, Live mix, partial and cellular fallback")
    } finally { dir.deleteRecursively() }
}

object ModelResources {
    fun root(s: RecordingService)=java.io.File(".")
    fun vadModel(f: java.io.File)=f
}
internal object RecordingCapture {
    fun settings()=RecordingConfig(vad=true)
    fun level(rms:Int,peak:Int) {}
}
class RecordingCodec(val file:java.io.File) {
    var samples=0L
    fun append(bytes:ByteArray) { file.appendBytes(bytes); samples+=bytes.size/2 }
    fun finish()=samples/16
    fun close() {}
}
