// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.os.PowerManager
import android.os.Process
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.sqrt
import org.json.JSONArray
import org.json.JSONObject

/** One explicitly named profile. No embeddings, PCM or candidate lists on IPC. */
internal object RecordingVoices {
    private const val KEY="taku.owner.cam.e6af4d4c"
    private const val MODEL="CAM++/e6af4d4c/gate1"
    private const val AES="AES/GCM/NoPadding"
    private fun checked(ok:Boolean) {
        if (!ok) throw AudioFailure("INVALID_ARGUMENT","Select distinct retained solo speech spans")
    }

    fun execute(ctx:Context,args:JSONObject):JSONObject {
        if (args.optString("action","status")=="status") return process(ctx,args)
        return synchronized(this) { process(ctx,args) }
    }

    private fun process(ctx:Context,args:JSONObject):JSONObject {
        fun unlocked() {
            if (!RecordingArchive.unlocked(ctx)) throw AudioFailure("UNLOCK_REQUIRED","Unlock first")
        }
        unlocked()
        val prefs=ctx.getSharedPreferences(KEY,0)
        fun status()=JSONObject().put("model",MODEL).put("enabled",prefs.contains("owner"))
            .put("since",prefs.getLong("since",0)).put("crossConversationOthers",false)
        val action=args.optString("action","status")
        if (action=="status") return status()
        val ks=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (action=="remove") {
            ks.deleteEntry(KEY)
            check(prefs.edit().clear().commit())
            return status()
        }
        val enrol=action=="enrol"
        val cluster=action=="cluster"
        checked(enrol || action=="analyse" || cluster && args.opt("confirm")==true)
        if (enrol) checked(args.opt("confirmSoloOwner")==true && !prefs.contains("owner"))
        else checked(prefs.contains("owner"))
        val ids=args.optJSONArray("ids") ?: throw AudioFailure("INVALID_ARGUMENT","Missing ids")
        checked(ids.length() in 1..(if (cluster) 128 else 16))
        val keys=List(ids.length()){ ids.getString(it) }
        checked(keys.distinct().size==keys.size)
        val old=Process.getThreadPriority(Process.myTid())
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        var net:SpeakerEmbeddingExtractor?=null
        try {
            val power=ctx.getSystemService(PowerManager::class.java)
            fun cool()=power.currentThermalStatus<PowerManager.THERMAL_STATUS_MODERATE
            fun vector(x:FloatArray):FloatArray {
                unlocked()
                if (!cool()) throw AudioFailure("RESOURCE_BUSY","Wait for cooling")
                val model=net ?: SpeakerEmbeddingExtractor(ctx.assets,
                    SpeakerEmbeddingExtractorConfig("speaker/cam.onnx",1,false,"cpu")).also { net=it }
                val stream=model.createStream()
                try {
                    stream.acceptWaveform(x,16000)
                    stream.inputFinished()
                    check(model.isReady(stream))
                    return norm(model.compute(stream))
                } finally { stream.release() }
            }
            val cipher=Cipher.getInstance(AES)
            val owner=if (enrol) FloatArray(192) else {
                val blob=Base64.decode(prefs.getString("owner",""),Base64.NO_WRAP)
                cipher.init(Cipher.DECRYPT_MODE,ks.getKey(KEY,null) as SecretKey,GCMParameterSpec(128,blob,0,12))
                val buffer=ByteBuffer.wrap(cipher.doFinal(blob,12,blob.size-12))
                FloatArray(192){buffer.float}
            }
            val index=RecordingAccess.index(ctx)
            val training=if (enrol) FloatArray(480000) else FloatArray(0)
            var used=0
            val labels=JSONArray()
            val turns=if (cluster) RecordingTurns() else null
            for (id in keys) {
                unlocked()
                val entry=index.read(id)
                val file=index.sealedAudio(id)
                if (entry==null || file==null || !entry.speech) {
                    checked(!enrol && !cluster)
                    continue
                }
                val row=JSONObject().put("id",id).put("start",entry.startedAt).put("duration",entry.durationMs)
                if (entry.source=="call") {
                    checked(!enrol && !cluster)
                    val side=when(entry.route) {
                        "uplink" -> "local"
                        "downlink","playback" -> "remote"
                        "mic+downlink","mic+playback" -> entry.side ?: continue
                        else -> continue
                    }
                    labels.put(row.put("label",side).put("model","route/1").put("confidence",1))
                    continue
                }
                if (entry.media || entry.source!="ambient" || entry.durationMs !in (if (cluster) 96L..8000L else 3000L..7999L)) {
                    checked(!enrol && !cluster)
                    continue
                }
                val x=FloatArray(entry.durationMs.toInt()*16)
                var count=0
                if (!cool()) throw AudioFailure("RESOURCE_BUSY","Wait for cooling")
                RecordingArchive.decode(file,{ RecordingArchive.unlocked(ctx) && cool() }) { chunk ->
                    for (v in chunk) if (count<x.size) x[count++]=v/32768f
                }
                checked(count==x.size && index.sealedAudio(id)!=null)
                if (enrol) {
                    val n=minOf(x.size,training.size-used)
                    checked(n>0)
                    x.copyInto(training,used,0,n)
                    used+=n
                    continue
                }
                turns?.add(row,x)
                if (entry.durationMs<3000L) continue
                val a=vector(x.copyOfRange(0,x.size/2))
                val b=vector(x.copyOfRange(x.size/2,x.size))
                val agreement=cos(a,b)
                if (agreement<.65) continue
                turns?.candidate(row,agreement)
                if (entry.durationMs==8000L || minOf(cos(owner,a),cos(owner,b))<.65) continue
                val score=cos(owner,vector(x))
                if (score>=.75) labels.put(row.put("label","owner").put("confidence",score).put("model",MODEL))
            }
            unlocked()
            if (turns!=null) {
                net?.release()
                net=null
                if (!cool()) throw AudioFailure("RESOURCE_BUSY","Wait for cooling")
                turns.assign(ctx,labels)
                unlocked()
                checked(keys.all { index.sealedAudio(it)!=null })
            }
            if (!enrol) return status().put("labels",labels)
            checked(used==training.size)
            repeat(6) { n ->
                val part=vector(training.copyOfRange(n*80000,(n+1)*80000))
                if (n>0) checked(cos(norm(owner),part)>=.45)
                for (i in owner.indices) owner[i]+=part[i]
            }
            unlocked()
            val key=KeyGenerator.getInstance("AES","AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(KEY,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes("GCM").setEncryptionPaddings("NoPadding").setUnlockedDeviceRequired(true).build())
            }.generateKey()
            cipher.init(Cipher.ENCRYPT_MODE,key)
            val bytes=ByteBuffer.allocate(192*4)
            norm(owner).forEach { bytes.putFloat(it) }
            val sealed=Base64.encodeToString(cipher.iv+cipher.doFinal(bytes.array()),Base64.NO_WRAP)
            unlocked()
            check(prefs.edit().putString("owner",sealed).putLong("since",System.currentTimeMillis()).commit())
            return status()
        } finally {
            net?.release()
            Process.setThreadPriority(old)
        }
    }

    private fun norm(a:FloatArray):FloatArray {
        val m=sqrt(a.sumOf { it.toDouble()*it })
        checked(m>0 && m.isFinite())
        return FloatArray(a.size){(a[it]/m).toFloat()}
    }
    private fun cos(a:FloatArray,b:FloatArray)=a.indices.sumOf { (a[it]*b[it]).toDouble() }.coerceIn(-1.0,1.0)
}
