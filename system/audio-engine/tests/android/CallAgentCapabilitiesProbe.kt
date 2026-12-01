// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio.tests

import android.app.Instrumentation
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import org.agentos.audio.AudioClient
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Reads Call Agent prerequisites over the real Assistant-to-Engine Binder connection. */
class CallAgentCapabilitiesProbe : Instrumentation() {
    private var expectedReason: String? = null
    private var expectedProfile: String? = null

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        expectedReason = arguments?.getString("expectedReason")
        expectedProfile = arguments?.getString("expectedProfile")
        start()
    }

    override fun onStart() {
        val report = JSONObject().put("passed", false).put("sdk", Build.VERSION.SDK_INT)
        val done = CountDownLatch(1)
        val response = AtomicReference<JSONObject>()
        val failure = AtomicReference<String>()
        var client: AudioClient? = null
        try {
            val audio = targetContext.getSystemService(AudioManager::class.java)
            report.put("callAudioApiVisible", runCatching {
                val methods = AudioManager::class.java
                methods.getMethod("isPstnCallAudioInterceptable")
                methods.getMethod("getCallDownlinkExtractionAudioRecord", AudioFormat::class.java)
                methods.getMethod("getCallUplinkInjectionAudioTrack", AudioFormat::class.java)
            }.isSuccess)
            report.put("pstnDownlinkPort", audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .any { it.type == AudioDeviceInfo.TYPE_TELEPHONY })
            report.put("pstnUplinkPort", audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .any { it.type == AudioDeviceInfo.TYPE_TELEPHONY })
            report.put("enginePermissions", JSONObject().apply {
                for (name in listOf("CALL_AUDIO_INTERCEPTION", "MODIFY_PHONE_STATE", "CAPTURE_AUDIO_OUTPUT", "RECORD_AUDIO")) {
                    val granted = targetContext.packageManager.checkPermission("android.permission.$name",
                        "org.agentos.audio") == PackageManager.PERMISSION_GRANTED
                    put(name, granted)
                }
            })
            runOnMainSync {
                var requestId = ""
                client = AudioClient(targetContext, object : AudioClient.Listener {
                    override fun connected() {
                        requestId = checkNotNull(client).call("audio.capabilities",
                            JSONObject().put("purpose", "CALL_AGENT").put("language", "en-US"))
                    }

                    override fun event(event: String) {
                        val frame = JSONObject(event)
                        if (frame.optString("id") == requestId && requestId.isNotEmpty()) {
                            response.set(frame)
                            done.countDown()
                        }
                    }

                    override fun failed(message: String) {
                        failure.set(message)
                        done.countDown()
                    }
                })
                client?.connect()
            }
            check(done.await(10, TimeUnit.SECONDS)) { "No Call Agent capabilities response" }
            check(failure.get() == null) { failure.get() }
            val frame = checkNotNull(response.get())
            check(frame.optBoolean("ok")) { frame.optJSONObject("error")?.optString("code") ?: "Capabilities request failed" }
            val status = frame.getJSONObject("result").getJSONObject("callAgent")
            val unavailable = status.getJSONArray("unavailableReasons")
            val reasons = (0 until unavailable.length()).map(unavailable::getString)
            report.put("callAgent", status)
            check(status.getBoolean("available") == reasons.isEmpty())
            val profile = if (status.isNull("profileId")) null else status.getString("profileId")
            check(profile in setOf(null, "fal-grok", "gemini-live"))
            check((profile == null) == ("PROVIDER_NOT_CONFIGURED" in reasons))
            expectedProfile?.let { check(profile == it.takeUnless { value -> value == "none" }) }
            check(!reasons.contains("PERMISSION_DENIED")) { "Assistant did not pass the audio caller check" }
            expectedReason?.let { check(it in reasons) { "Expected capability reason $it" } }
            report.put("passed", true)
        } catch (error: Throwable) {
            report.put("error", error.javaClass.simpleName).put("message", error.message?.take(200))
        } finally {
            runOnMainSync { client?.close() }
        }
        finish(if (report.optBoolean("passed")) -1 else 0, Bundle().apply { putString("report", report.toString()) })
    }
}
