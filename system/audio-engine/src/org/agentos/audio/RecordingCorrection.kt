// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Base64
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Private IPC for the platform journal. No general locked read/list endpoint.
 * Only independently sealed, VAD-positive speech files can cross this boundary. */
internal object RecordingCorrection {
    fun execute(ctx: Context, args: JSONObject): JSONObject {
        val power=ctx.getSystemService(PowerManager::class.java)
        fun idle() = !power.isInteractive && power.currentThermalStatus < PowerManager.THERMAL_STATUS_MODERATE &&
            ctx.getSystemService(BatteryManager::class.java).isCharging
        val index=RecordingAccess.index(ctx)
        val id=args.optString("segmentId")
        val entry=index.read(id) ?: throw AudioFailure("NOT_FOUND","Audio unavailable")
        if (!entry.speech || entry.durationMs !in 96L..8000L || entry.startedAt!=args.optLong("start",-1) ||
            entry.source!=args.optString("source") || entry.durationMs!=args.optLong("durationMs",-1))
            throw AudioFailure("INVALID_ARGUMENT","Expected an exact speech span")
        if (args.optString("action")=="delete") {
            if (!index.delete(id)) throw AudioFailure("STORAGE_UNAVAILABLE","Removal failed")
            return JSONObject().put("deleted",true)
        }
        if (args.optString("action")!="sample") throw AudioFailure("INVALID_ARGUMENT","Unknown operation")
        if (!idle()) throw AudioFailure("RESOURCE_BUSY","Wait for idle")
        val file=index.sealedAudio(id) ?: throw AudioFailure("NOT_FOUND","Audio unavailable")
        val limit=entry.durationMs.toInt()*32
        val wav=ByteBuffer.allocate(limit+44).order(ByteOrder.LITTLE_ENDIAN)
        wav.putInt(0x46464952).putInt(limit+36).putInt(0x45564157).putInt(0x20746d66)
            .putInt(16).putInt(65537).putInt(16000).putInt(32000).putShort(2).putShort(16)
            .putInt(0x61746164).putInt(limit)
        var peak=0
        RecordingArchive.decode(file, { idle() }) { samples ->
            for (x in samples) {
                if (!wav.hasRemaining()) break
                peak=maxOf(peak,kotlin.math.abs(x.toInt()))
                wav.putShort(x)
            }
        }
        if (!idle() || wav.hasRemaining() || peak<32 || index.sealedAudio(id)==null)
            throw AudioFailure("UNAVAILABLE","No complete speech sample")
        return JSONObject().put("wav",Base64.encodeToString(wav.array(),Base64.NO_WRAP))
    }
}
