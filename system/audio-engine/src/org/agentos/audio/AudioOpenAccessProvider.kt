// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.view.Surface
import java.io.FileNotFoundException
import org.json.JSONObject

class AudioOpenAccessProvider : ContentProvider() {
    override fun onCreate() = true

    private fun isTrustedCaller(ctx: Context, uid: Int): Boolean {
        if (uid == 0 || uid == Process.SYSTEM_UID || uid == Process.SHELL_UID || uid == Process.myUid()) return true
        val pm = ctx.packageManager
        val pkgs = pm.getPackagesForUid(uid) ?: return false
        return pkgs.any { pm.checkSignatures("android", it) == PackageManager.SIGNATURE_MATCH }
    }

    private fun isControlGranted(ctx: Context, uid: Int): Boolean {
        return try {
            val res = ctx.contentResolver.call(
                Uri.parse("content://org.agentos.assistant.permissions"),
                "check",
                JSONObject().put("uid", uid).put("scope", "taku.control").toString(),
                null,
            ) ?: return false
            val raw = res.getString("result") ?: return false
            val verdict = JSONObject(raw)
            verdict.optBoolean("ok", false) && verdict.optBoolean("allowed", false)
        } catch (_: Exception) {
            false
        }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val callerUid = Binder.getCallingUid()
        val appContext = context?.applicationContext
            ?: return envelope(JSONObject().put("ok", false).put("code", "CONFIG_UNAVAILABLE").put("message", "Voice configuration is temporarily unavailable"))
        val identity = Binder.clearCallingIdentity()
        try {
            if (method == "live") {
                // State names and reasons only; no transcript, audio or credential is ever logged.
                if (arg !in setOf("transitions", "ear") || extras != null && !extras.isEmpty) throw AudioSettings.failure("INVALID_ARGUMENT")
                if (!isTrustedCaller(appContext, callerUid) && !isControlGranted(appContext, callerUid))
                    return envelope(JSONObject().put("ok", false).put("code", "PERMISSION_DENIED").put("message", "Voice access denied by App Permission Center"))
                val wake = JSONObject().put("armed", AlwaysOnWake.armed).put("state", AlwaysOnWake.state)
                // `ear`: wake front-end counters of this engine process (counts and timings only).
                val result = if (arg == "ear") JSONObject().put("wake", wake).put("ear", EarDiagnostics.toJson())
                    else LiveTransitionLog.shared(appContext).read().put("wake", wake)
                return envelope(JSONObject().put("ok", true).put("result", result))
            }
            if (method == "preview") return envelope(preview(appContext, callerUid, arg, extras))
            if (method == "robotTrace") {
                if (!isTrustedCaller(appContext, callerUid) && !isControlGranted(appContext, callerUid))
                    return envelope(JSONObject().put("ok", false).put("code", "PERMISSION_DENIED"))
                if (extras != null && !extras.isEmpty) throw AudioSettings.failure("INVALID_ARGUMENT")
                val cursor = when(arg) {
                    "clear" -> { RobotTrace.clear(); 0L }
                    null, "read" -> 0L
                    else -> arg.toLongOrNull()?.takeIf { it >= 0 } ?: throw AudioSettings.failure("INVALID_ARGUMENT")
                }
                return envelope(JSONObject().put("ok", true).put("result", RobotTrace.json(cursor)))
            }
            if (method == "astra") {
                if (!isTrustedCaller(appContext, callerUid) && (arg != "read" || !isControlGranted(appContext, callerUid)))
                    return envelope(JSONObject().put("ok", false).put("code", "PERMISSION_DENIED"))
                if (extras != null && !extras.isEmpty || arg == "save") throw AudioSettings.failure("INVALID_ARGUMENT")
                return envelope(JSONObject().put("ok", true).put("result", AstraSettings.update(appContext, arg)))
            }
            if (method == "robot") {
                // Reading the robot link and stopping the robot: the same caller rule as the other controls.
                if (extras != null && !extras.isEmpty) throw AudioSettings.failure("INVALID_ARGUMENT")
                if (!isTrustedCaller(appContext, callerUid) && !isControlGranted(appContext, callerUid))
                    return envelope(JSONObject().put("ok", false).put("code", "PERMISSION_DENIED").put("message", "Voice access denied by App Permission Center"))
                return envelope(RobotOpenAccess.call(appContext, arg))
            }
            if (method != "settings") throw AudioSettings.failure("UNSUPPORTED_OPERATION")
            if (extras != null && !extras.isEmpty) throw AudioSettings.failure("INVALID_ARGUMENT")
            val command = AudioSettings.decode(arg)
            if (!isTrustedCaller(appContext, callerUid)) {
                // A key replaced by an app would route the user's dictation or Live Talk audio
                // to that app's provider account, so Fal, Gemini and MOSS keys stay with trusted callers.
                // The robot token likewise: whoever sets it decides which gateway the robot obeys.
                if (command.isCredential) {
                    return envelope(JSONObject().put("ok", false).put("code", "PERMISSION_DENIED").put("message", "Voice credential changes require Taku Audio settings"))
                }
                if (!isControlGranted(appContext, callerUid)) {
                    return envelope(JSONObject().put("ok", false).put("code", "PERMISSION_DENIED").put("message", "Voice access denied by App Permission Center"))
                }
                // The robot address decides where the saved pairing token is sent (`robot status` alone would carry it
                // there), so setting, changing or clearing it is a credential change. A granted app may switch robot
                // control on or off and set the frame rate: a patch without `endpoint` never touches the address, and
                // one that names it must name it exactly as it is saved.
                if (command is AudioSettingsCommand.ConfigureLiveRobot && command.endpoint != null &&
                    command.endpoint != AudioSettings.execute(appContext, AudioSettingsCommand.Read).live.robot.endpoint) {
                    return envelope(JSONObject().put("ok", false).put("code", "PERMISSION_DENIED").put("message", "Robot address changes require Taku Audio settings"))
                }
            }
            val result = AudioSettings.execute(appContext, command)
            return envelope(JSONObject().put("ok", true).put("result", result.toJson()))
        } catch (error: AudioSettingsFailure) {
            return envelope(JSONObject().put("ok", false).put("code", error.code).put("message", error.message))
        } catch (_: Exception) {
            val error = AudioSettings.failure("CONFIG_UNAVAILABLE")
            return envelope(JSONObject().put("ok", false).put("code", error.code).put("message", error.message))
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    /**
     * Live Talk viewfinder: `attach` hands over a `Surface` (extras `surface`, `width`, `height`) the
     * engine draws the camera picture on while the camera is the Live video source; `detach` ends it.
     * The picture is live camera content, so an App Permission Center grant is not enough: only the
     * CLI callers of [AudioSocket.isCallerAuthorized] and platform components may attach.
     */
    private fun preview(context: Context, callerUid: Int, arg: String?, extras: Bundle?): JSONObject {
        // The caller is checked before anything in its bundle is unparcelled: a refused caller's extras are never read.
        if (!AudioSocket.isCallerAuthorized(callerUid) && !isTrustedCaller(context, callerUid)) {
            return JSONObject().put("ok", false).put("code", "PERMISSION_DENIED").put("message", "The camera viewfinder is limited to Taku system components")
        }
        val surface = if (arg == "attach") extras?.getParcelable("surface", Surface::class.java) else null
        if (arg == "detach" && (extras == null || extras.isEmpty)) {
            LiveViewfinder.detach()
            return JSONObject().put("ok", true)
        }
        val width = extras?.getInt("width") ?: 0
        val height = extras?.getInt("height") ?: 0
        if (surface == null || width !in 1..MAX_PREVIEW_SIDE || height !in 1..MAX_PREVIEW_SIDE) {
            surface?.release()
            throw AudioSettings.failure("INVALID_ARGUMENT")
        }
        val code = LiveViewfinder.attach(surface, width, height) ?: return JSONObject().put("ok", true)
        return JSONObject().put("ok", false).put("code", code).put("message", "The camera is not the Live Talk video source right now")
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (uri.path == "/astra/key" && mode == "w") {
            val ctx = context?.applicationContext ?: throw FileNotFoundException("Audio service unavailable")
            if (!isTrustedCaller(ctx, Binder.getCallingUid())) throw SecurityException("PERMISSION_DENIED")
            return AstraSettings.importPipe(ctx)
        }
        if (uri.path != "/cli/attach" || mode != "rw") {
            throw FileNotFoundException("Unsupported audio URI")
        }
        val callerUid = Binder.getCallingUid()
        if (!AudioSocket.isCallerAuthorized(callerUid)) {
            throw SecurityException("PERMISSION_DENIED")
        }
        val appContext = context?.applicationContext
            ?: throw FileNotFoundException("Audio service unavailable")
        val identity = Binder.clearCallingIdentity()
        try {
            return AudioCliHost.attachPipe(appContext, callerUid)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun envelope(value: JSONObject) = Bundle().apply { putString("result", value.toString()) }
    private companion object { const val MAX_PREVIEW_SIDE = 8192 }
    override fun getType(uri: Uri) = "application/json"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? =
        throw UnsupportedOperationException("Use the settings method")
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("Use the settings method")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Use the settings method")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Use the settings method")
}
