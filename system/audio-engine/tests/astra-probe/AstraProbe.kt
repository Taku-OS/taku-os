// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Test-only APK. No microphone, camera, speaker or robot gateway. Never execute a proposal. */
class AstraProbe : Instrumentation() {
    private var cloud = false
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        cloud = arguments?.getString("cloud") == "true"
        start()
    }

    override fun onStart() {
        val result = Bundle()
        result.putString("transport", if (cloud) "responses" else "fixture")
        val passed = try {
            run(result)
        } catch (e: Exception) {
            result.putString("failure", e.javaClass.simpleName)
            false
        }
        result.putString("status", if (passed) "PASS" else "FAIL")
        finish(if (passed) Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
    }

    private fun run(result: Bundle): Boolean {
        val client = OkHttpClient.Builder()
        if (!cloud) client.addInterceptor { chain ->
            val req = chain.request()
            val buffer = Buffer()
            req.body!!.writeTo(buffer)
            val parts = JSONObject(buffer.readUtf8()).getJSONArray("input").getJSONObject(0).getJSONArray("content")
            check(parts.length() == 2)
            check(parts.getJSONObject(1).getString("image_url").startsWith("data:image/jpeg;base64,"))
            val reply = """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"YELLOW"}]}]}"""
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(reply.toResponseBody()).build()
        }
        val proposals = LinkedBlockingQueue<SharedRobotBrain.Proposal>()
        val planner = SharedRobotBrain(client.build(), {
            if (cloud) AstraSettings.key(targetContext) else "offline-fixture"
        }) { proposals.offer(it) }
        try {
            val setup = JSONObject().put("systemInstruction", JSONObject().put("parts", JSONArray().put(
                JSONObject().put("text", "This is a static visual observation test. Report the color requested without tools."))))
                .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", JSONArray(GeminiRobotWire.tools()))))
            planner.setup(setup)
            planner.event("user", "For the current observation, what color is the large center disk? Give the English color name only. Do not move.")
            val frame = Bitmap.createBitmap(512, 320, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(frame)
            canvas.drawColor(Color.DKGRAY)
            canvas.drawCircle(256f, 160f, 108f, Paint().apply { color = Color.YELLOW })
            val jpeg = ByteArrayOutputStream()
            check(frame.compress(Bitmap.CompressFormat.JPEG, 90, jpeg))
            frame.recycle()
            planner.frame(jpeg.toByteArray())
            val started = System.nanoTime()
            planner.plan()
            val p = proposals.poll(50, TimeUnit.SECONDS)
            result.putLong("elapsedMs", (System.nanoTime() - started) / 1_000_000)
            if (p == null || !planner.accept(p)) {
                result.putString("failure", "no_observation")
                return false
            }
            if (p.name.isNotEmpty() || !p.note.trim().trimEnd('.').equals("yellow", ignoreCase = true)) {
                val code = Regex("""^Astra unavailable: HTTP ([0-9]{3})""").find(p.note)
                result.putString("failure", when {
                    code != null -> "http_" + code.groupValues[1]
                    p.note.contains("missing credential") -> "credential_not_enabled"
                    p.note.contains("request failed") -> "transport"
                    else -> "unexpected_observation"
                })
                return false
            }
            result.putString("observation", "yellow")
            return true
        } finally {
            planner.close()
        }
    }
}
