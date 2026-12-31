package org.agentos.agent.shared.nsh

import android.content.ContentResolver
import android.net.Uri
import android.util.Log
import org.json.JSONObject

/**
 * What a surface tells Taku Assistant, which keeps the source of every project and what each
 * presentation shows, about the [NshProject] it was asked to draw. Call off the main thread.
 */
internal class NshProjectReports(private val resolver: ContentResolver) {
  /** Taku Assistant's word on a report. No [Reply] at all means it did not take the report, which has to be made again. */
  sealed interface Reply {
    class Taken(val result: JSONObject) : Reply
    /** It will never take this report. */
    class Rejected(val code: String) : Reply
  }

  /** What a surface can expect of a bundle it was refused. */
  enum class Recompilation {
    /** Taku Assistant did not take the request, as when its gateway is busy: it has to be made again. */
    UNASKED,
    /** The bundle is there by now or will be shortly. */
    COMING,
    /** Nobody can compile the project: its source is gone, or this version refused it. */
    IMPOSSIBLE,
  }

  /** The bundle is outdated, or [missing] from the render host; Taku Assistant decides whether there is anything to compile. */
  fun outdated(project: NshProject, missing: Boolean): Recompilation {
    val input = JSONObject().put("projectId", project.projectId).put("projectRevision", project.projectRevision).put("artifactKey", project.artifactKey)
    if (missing) input.put("missing", true)
    return when (val reply = ask("genui/projects/recompile", input)) {
      null -> Recompilation.UNASKED
      is Reply.Rejected -> Recompilation.IMPOSSIBLE
      is Reply.Taken -> if (reply.result.optBoolean("recompiling") || reply.result.optBoolean("compiled")) Recompilation.COMING else Recompilation.IMPOSSIBLE
    }
  }

  fun settle(receipt: JSONObject): Reply? = ask("genui/views/settle", receipt)

  private fun ask(method: String, input: JSONObject): Reply? {
    val project = input.optString("projectId")
    return try {
      val envelope = JSONObject(resolver.call(AGENT_GATEWAY, method, input.toString(), null)?.getString("result") ?: "{}")
      if (envelope.optBoolean("ok", false)) return Reply.Taken(envelope.optJSONObject("result") ?: JSONObject())
      val code = envelope.optString("code", "GATEWAY_UNAVAILABLE")
      Log.w(TAG, "$method of $project was not taken: $code")
      if (code in FINAL) Reply.Rejected(code) else null
    } catch (failure: Exception) {
      Log.w(TAG, "$method of $project was not taken", failure)
      null
    }
  }

  private companion object {
    const val TAG = "NshProjectReports"
    val FINAL = setOf("INVALID_ARGUMENT", "PERMISSION_DENIED")
    val AGENT_GATEWAY: Uri = Uri.parse("content://org.agentos.assistant.agent-gateway")
  }
}
