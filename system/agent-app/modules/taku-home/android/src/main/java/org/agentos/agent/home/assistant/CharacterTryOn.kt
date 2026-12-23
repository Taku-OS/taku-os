package org.agentos.agent.home.assistant

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.home.island.SystemIslandBridge
import org.agentos.agent.home.ui.assistant.GarmentDetector
import org.taku.cosplay.api.CosplayContract
import org.taku.tryon.contract.OutfitContract

/** Process-local sequence only. Never log a capability, source app, command, image or provider message. */
internal class OutfitTrace {
  private companion object { val next = AtomicLong() }
  private val number = next.incrementAndGet()
  init { event("created") }

  fun event(name: String, reason: String? = null) {
    Log.i("TakuOutfit", "ref=$number event=$name" + (reason?.let { " reason=$it" } ?: ""))
  }
}

/** Main-thread owner of one screen and one mutually exclusive Outfit or Character confirmation. */
internal class CharacterTryOn(
  private val context: Context,
  private val scope: CoroutineScope,
  private val eligible: (String) -> Boolean,
  private val unlocked: () -> Boolean,
  private val publish: (CharacterTryOnState?) -> Unit,
  private val handedOff: () -> Unit,
) {
  private val characterClient = TryOnClient(context, outfit = false)
  private val outfitClient = TryOnClient(context, outfit = true)
  private var frame: Frame? = null
  private var attempt: Frame? = null
  private var state: CharacterTryOnState? = null
  private var expiry: Job? = null

  /** Worker-only status query. It neither claims the frame nor starts a session. */
  internal fun outfitReadiness(): String {
    val status = outfitClient.status()
    return when {
      status.setupRequired -> "setup_required"
      status.ready -> "ready"
      else -> "unavailable"
    }
  }

  internal data class Reference(val id: String, val source: String, val expiresAtElapsedMs: Long?)
  fun reference(outfit: Boolean = false): Reference? = frame?.takeIf {
    authorized(it) && (outfit || CharacterTryOnPolicy.fresh(it.invoked, it.captured, SystemClock.elapsedRealtime()))
  }?.let {
    Reference(it.gesture, it.source, if (outfit) null else CharacterTryOnPolicy.expiresAt(it.invoked, it.captured))
  }

  private class Frame(val gesture: String, val source: String, val invoked: Long, val captured: Long,
                      val jpeg: ByteArray, val trace: OutfitTrace) {
    val requestId: String = UUID.randomUUID().toString().replace("-", "")
    var attemptDeadline = 0L
    var analysis: Deferred<GarmentDetector.Analysis>? = null
    fun erase(reason: String) {
      analysis?.cancel()
      analysis = null
      jpeg.fill(0)
      trace.event("released", reason)
    }
  }

  fun offer(gesture: String, source: String, invoked: Long, captured: Long, jpeg: ByteArray, trace: OutfitTrace) {
    val now = SystemClock.elapsedRealtime()
    val rejection = when {
      !eligible(gesture) -> "ineligible"
      !unlocked() -> "locked"
      CharacterTryOnPolicy.source(source) == null -> "source_blocked"
      !CharacterTryOnPolicy.fresh(invoked, captured, now) -> "capture_expired"
      !CharacterTryOnPolicy.boundedJpeg(jpeg) -> "invalid_image"
      else -> null
    }
    if (rejection != null) {
      jpeg.fill(0)
      trace.event("rejected", rejection)
      return
    }
    clear("replaced")
    // ScreenTryOnTurn owns the frozen JPEG until a request claims it. Do not replace it
    // with a later screenshot of the IME, another app or a different item in a feed.
    val reference = Frame(gesture, source, invoked, captured, jpeg, trace)
    frame = reference
    trace.event("captured")
    // The worker never races erasure of the original. Even cancellation before
    // dispatch wipes the private copy, and no result is shared across invocations.
    val copy = jpeg.copyOf()
    reference.analysis = scope.async(Dispatchers.Default) {
      GarmentDetector.analyze(context.assets, copy)
    }.also { work ->
      work.invokeOnCompletion { failure ->
        copy.fill(0)
        when (failure) {
          null -> trace.event("analyzed")
          is kotlinx.coroutines.CancellationException -> Unit
          else -> trace.event("analysis_failed")
        }
      }
    }
  }

  private fun expireAttempt(reference: Frame, deadline: Long) {
    expiry?.cancel()
    reference.attemptDeadline = deadline
    expiry = scope.launch {
      delay(deadline - SystemClock.elapsedRealtime())
      if (attempt === reference) fail("The reference expired. Invoke Taku again from the image or video.", "expired")
    }
  }

  internal sealed class RequestResult {
    data class Confirming(val requestId: String, val sourcePackage: String, val label: String?) : RequestResult()
    data class Unavailable(val code: String, val message: String) : RequestResult()
  }

  /** Agent-triggered preview request: validates a fresh system-captured frame and opens user confirmation. */
  suspend fun request(label: String?, outfit: Boolean, target: OutfitTarget): RequestResult {
    if (attempt != null) {
      return RequestResult.Unavailable("BUSY", "A try-on confirmation is already open on screen.")
    }
    val reference = frame ?: return RequestResult.Unavailable(
      "NO_FRESH_REFERENCE",
      "No fresh screen reference is available. Invoke Taku directly from the video or image you want to try.",
    )
    if (!outfit && !CharacterTryOnPolicy.isTikTokSource(reference.source))
      return RequestResult.Unavailable("NO_FRESH_REFERENCE", "Invoke Taku from a TikTok video for a character preview.")
    val now = SystemClock.elapsedRealtime()
    if (!authorized(reference) || (!outfit && !CharacterTryOnPolicy.fresh(reference.invoked, reference.captured, now))) {
      return RequestResult.Unavailable(
        "NO_FRESH_REFERENCE",
        "The screen reference expired. Invoke Taku again from the screen you want to try.",
      )
    }
    val client = if (outfit) outfitClient else characterClient
    val cleanLabel = CharacterTryOnPolicy.sanitizeLabel(label)
    frame = null
    attempt = reference
    reference.trace.event("claimed", if (outfit) "outfit" else "character")
    if (!outfit) reference.analysis?.cancel()
    expireAttempt(reference, if (outfit) now + OutfitContract.CONFIRMATION_TTL_MS
      else CharacterTryOnPolicy.expiresAt(reference.invoked, reference.captured))
    val useSystemIsland = !outfit && withContext(Dispatchers.IO) {
      runCatching { SystemIslandBridge.isCharacterCardAvailable(context) }.getOrDefault(false)
    }
    if (attempt !== reference) return RequestResult.Unavailable("STALE_REQUEST", "The preview request was cancelled.")
    val checking = CharacterTryOnState(reference.requestId, CharacterTryOnPhase.Checking,
      label = cleanLabel, useSystemIsland = useSystemIsland, outfit = outfit, target = target)
    update(checking)
    val status = withContext(Dispatchers.IO) { client.status() }
    if (attempt !== reference) {
      return RequestResult.Unavailable("STALE_REQUEST", "The preview request was cancelled.")
    }
    if (!current(reference)) {
      clear("no_longer_current")
      return RequestResult.Unavailable(
        "NO_FRESH_REFERENCE",
        "The screen reference expired. Invoke Taku again from the screen you want to try.",
      )
    }
    if (!status.ready) {
      fail(status.message, "unavailable")
      return RequestResult.Unavailable(if (outfit) "OUTFIT_UNAVAILABLE" else "CHARACTER_UNAVAILABLE", status.message)
    }
    update(checking.copy(phase = CharacterTryOnPhase.Confirming))
    reference.trace.event("confirming")
    return RequestResult.Confirming(reference.requestId, reference.source, cleanLabel)
  }

  /** Only the local confirmation renders the image. No bitmap, URI or ticket in assistant/get. */
  suspend fun outfitImage(requestId: String): Pair<ByteArray, GarmentDetector.Analysis>? {
    val card = state ?: return null
    if (!card.outfit || card.phase != CharacterTryOnPhase.Confirming || card.requestId != requestId) return null
    val reference = attempt?.takeIf(::current) ?: return null
    val analysis = reference.analysis?.await() ?: GarmentDetector.manual
    if (!current(reference) || state?.phase != CharacterTryOnPhase.Confirming) return null
    return reference.jpeg.copyOf() to analysis
  }

  fun outfitImageFailed(requestId: String) {
    val card = state ?: return
    if (card.requestId == requestId && card.outfit && card.phase == CharacterTryOnPhase.Confirming) {
      fail("I couldn’t read this photo.", "image_unreadable")
    }
  }

  fun select(requestId: String, selection: OutfitSelection, initialize: Boolean = false) {
    val card = state
    if (card?.requestId != requestId || !card.outfit || card.phase != CharacterTryOnPhase.Confirming ||
        attempt?.let(::current) != true) throw AssistantException("STALE_REQUEST", "No matching outfit confirmation")
    if (initialize && card.selection != null) return
    if (!initialize && card.selection == null) throw AssistantException("BUSY", "The image is still opening")
    if (!selection.valid() || card.selection?.let { it.width != selection.width || it.height != selection.height } == true)
      throw AssistantException("INVALID_ARGUMENT", "Select at least 128 × 128 pixels inside this image")
    update(card.copy(selection = selection))
  }

  fun confirm(requestId: String, crop: Rect? = null) {
    if (state?.requestId == requestId && state?.phase == CharacterTryOnPhase.Starting) return
    val reference = attempt
    if (reference == null || state?.requestId != requestId || state?.phase != CharacterTryOnPhase.Confirming ||
        state?.outfit != (crop != null))
      throw AssistantException("STALE_REQUEST", "There is no current character confirmation")
    if (!current(reference)) { fail("The reference expired. Invoke Taku again from the image or video.", "no_longer_current"); return }
    // If the Agent adjusted the selection since this card was rendered, require a fresh tap.
    if (crop != null && (state?.selection?.choice == OutfitChoice.Required ||
        state?.selection?.let { Rect(it.left, it.top, it.right, it.bottom) } != crop))
      throw AssistantException("STALE_REQUEST", "Review the current crop before confirming")
    val client = if (crop == null) characterClient else outfitClient
    val selection = crop?.let { Rect(it) }
    // This timestamp belongs to the user's tap on this exact crop. It is independent
    // of the original system capture and is never supplied by the Agent.
    val confirmedAt = SystemClock.elapsedRealtime()
    reference.trace.event("confirmed")
    if (selection != null) expireAttempt(reference, confirmedAt + OutfitContract.CONFIRMATION_TTL_MS)
    update(state?.copy(phase = CharacterTryOnPhase.Starting))
    scope.launch {
      if (attempt !== reference) return@launch
      // Take a separate copy on the owner thread before cancellation can erase the reference.
      val bytes = reference.jpeg.copyOf()
      val prepared = try {
        withContext(Dispatchers.IO) {
          if (selection == null) client.prepare(reference, bytes)
          else {
            val garment = CharacterReferenceEncoder.crop(bytes, selection)
            try { client.prepare(reference, garment, confirmedAt) } finally { garment.fill(0) }
          }
        }
      } catch (failure: Exception) {
        if (attempt === reference) fail((failure as? CharacterTryOnFailure)?.message
          ?: "Try-on could not open. Invoke Taku again from the image or video.", "prepare_failed")
        return@launch
      } finally {
        bytes.fill(0)
      }
      if (attempt !== reference || !current(reference)) {
        if (attempt === reference) fail("The reference expired. Invoke Taku again from the image or video.", "no_longer_current")
        withContext(Dispatchers.IO) { client.cancel(prepared.ticket) }
        return@launch
      }
      try {
        if (!CharacterTryOnPolicy.ticketValid(prepared.ticket, prepared.expires, SystemClock.elapsedRealtime()))
          throw CharacterTryOnFailure("The preview request expired. Invoke Taku again from the image or video.")
        // Each ticket needs a fresh Activity instance, even if a previous preview task remains.
        context.startActivity(Intent().setComponent(ComponentName(CosplayContract.TRYON_PACKAGE, client.activity))
          .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
          .putExtra(client.ticketExtra, prepared.ticket))
      } catch (_: RuntimeException) {
        fail("Try-on could not open. Invoke Taku again from the image or video.", "launch_failed")
        withContext(Dispatchers.IO) { client.cancel(prepared.ticket) }
        return@launch
      } catch (failure: CharacterTryOnFailure) {
        fail(failure.message.orEmpty(), "ticket_expired")
        withContext(Dispatchers.IO) { client.cancel(prepared.ticket) }
        return@launch
      }
      // The transparent Activity now owns the capability; closing the input must not revoke it.
      clear("handed_off")
      handedOff()
    }
  }

  fun cancel(requestId: String) {
    if (state?.requestId != requestId) throw AssistantException("STALE_REQUEST", "There is no current character confirmation")
    clear("cancelled")
  }

  fun clear(reason: String) {
    expiry?.cancel(); expiry = null
    frame?.erase(reason); frame = null
    attempt?.erase(reason); attempt = null
    update(null)
  }

  private fun authorized(reference: Frame) = eligible(reference.gesture) && unlocked()

  private fun current(reference: Frame): Boolean = attempt === reference && authorized(reference) &&
    SystemClock.elapsedRealtime() < reference.attemptDeadline

  private fun fail(message: String, reason: String) {
    val failed = state?.copy(phase = CharacterTryOnPhase.Failed, message = message.take(256))
    clear(reason)
    if (failed != null) update(failed)
  }

  private fun update(value: CharacterTryOnState?) { state = value; publish(value) }

  /** Fixed capability protocol. No free-form speech or credentials cross this boundary. */
  @Suppress("DEPRECATION") // Bundle.get is intentional: the wire contract requires exact field types.
  private class TryOnClient(private val context: Context, private val outfit: Boolean) {
    private val schema = if (outfit) OutfitContract.SCHEMA else CosplayContract.SCHEMA
    val activity = if (outfit) OutfitContract.ACTIVITY else CosplayContract.ACTIVITY
    val ticketExtra = if (outfit) OutfitContract.EXTRA_TICKET else CosplayContract.EXTRA_TICKET
    data class Status(
      val ready: Boolean = false,
      val message: String = "Character preview is unavailable. Check TryOn settings and invoke Taku again.",
      val setupRequired: Boolean = false,
    )
    data class Prepared(val ticket: String, val expires: Long)
    private val uri = Uri.parse("content://${CosplayContract.AUTHORITY}")

    private fun requireIdentity() {
      val pm = context.packageManager
      val info = pm.getPackageInfo(CosplayContract.TRYON_PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
      val signers = info.signingInfo?.apkContentsSigners
      if (signers == null || signers.size != 1) throw SecurityException("Unexpected TryOn signer")
      val hash = MessageDigest.getInstance("SHA-256").digest(signers.single().toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 255) }
      if (pm.checkSignatures("android", CosplayContract.TRYON_PACKAGE) != PackageManager.SIGNATURE_MATCH && hash != CosplayContract.TRYON_CERT_SHA256)
        throw SecurityException("Unexpected TryOn signer")
      val provider = pm.resolveContentProvider(CosplayContract.AUTHORITY, 0)
      if (provider?.packageName != CosplayContract.TRYON_PACKAGE || provider.applicationInfo.packageName != CosplayContract.TRYON_PACKAGE ||
          provider.applicationInfo.uid != info.applicationInfo?.uid) throw SecurityException("Unexpected TryOn provider")
    }

    fun status(): Status = try {
      requireIdentity()
      if (outfit) outfitStatus() else characterStatus()
    } catch (_: Exception) { unavailable() }

    private fun unavailable() = if (outfit)
      Status(message = "Outfit preview is unavailable. Install or update Taku Try-On and try again.")
    else Status()

    private fun outfitStatus(): Status {
      val reply = context.contentResolver.call(uri, OutfitContract.STATUS, null, null)
      if (reply?.get("schema") != schema || reply.get("ok") != true ||
          reply.get("ready") !is Boolean || reply.get("setupRequired") !is Boolean ||
          reply.get("userMessage") !is String) return unavailable()
      // Missing credentials/permissions are handled by the visible Try-On Activity after consent.
      return Status(reply.getBoolean("ready") || reply.getBoolean("setupRequired"),
        reply.getString("userMessage").orEmpty().take(256), setupRequired = reply.getBoolean("setupRequired"))
    }

    private fun characterStatus(): Status {
      val reply = context.contentResolver.call(uri, CosplayContract.STATUS, null, null)
      val fields = setOf("schema", "ok", "enabled", "ready", "keyConfigured", "permissionsReady", "userMessage", "voiceOnly")
      return if (reply?.keySet() != fields || reply.get("schema") != CosplayContract.SCHEMA || reply.get("ok") != true ||
          listOf("enabled", "ready", "keyConfigured", "permissionsReady", "voiceOnly").any { reply.get(it) !is Boolean } ||
          reply.get("userMessage") !is String) Status()
      else if (!reply.getBoolean("enabled"))
        Status(message = "Character preview is turned off. Enable it in TryOn settings and invoke Taku again.")
      else if (reply.getBoolean("voiceOnly"))
        Status(message = "Enable camera preview for TikTok requests in TryOn settings and invoke Taku again.")
      else Status(reply.getBoolean("ready"), reply.getString("userMessage").orEmpty().take(256))
    }

    fun prepare(reference: Frame, bytes: ByteArray, confirmedAt: Long? = null): Prepared {
      requireIdentity()
      val payload = Bundle().apply {
        putString("schema", schema); putByteArray("jpeg", bytes)
        putLong("capturedAtElapsedMs", reference.captured); putLong("invokedAtElapsedMs", reference.invoked)
        if (outfit) putLong("confirmedAtElapsedMs", requireNotNull(confirmedAt))
        putString("command", if (outfit) OutfitContract.COMMAND else CosplayContract.COMMAND); putString("sourcePackage", reference.source); putString("requestId", reference.requestId)
      }
      val reply = try { context.contentResolver.call(uri, if (outfit) OutfitContract.PREPARE else CosplayContract.PREPARE, null, payload) }
      finally { payload.clear() }
      if (reply?.get("schema") != schema || reply.get("ok") != true) {
        val message = (reply?.get("userMessage") as? String)?.takeIf { it.isNotBlank() && it.length <= 256 }
        throw CharacterTryOnFailure(message ?: "Preview is unavailable. Check Try-On settings.")
      }
      if (reply.keySet() != setOf("schema", "ok", "ticket", "expiresAtElapsedMs", "userMessage") ||
          reply.get("ticket") !is String || reply.get("expiresAtElapsedMs") !is Long || reply.get("userMessage") !is String) {
        (reply.get("ticket") as? String)?.let(::cancel)
        throw CharacterTryOnFailure("Character preview returned an invalid request.")
      }
      val prepared = Prepared(reply.getString("ticket")!!, reply.getLong("expiresAtElapsedMs"))
      if (!CharacterTryOnPolicy.ticketValid(prepared.ticket, prepared.expires, SystemClock.elapsedRealtime())) {
        cancel(prepared.ticket)
        throw CharacterTryOnFailure("The preview request expired. Invoke Taku again from the image or video.")
      }
      return prepared
    }

    fun cancel(value: String) {
      if (!value.matches(Regex("[a-f0-9]{32}"))) return
      runCatching {
        requireIdentity()
        context.contentResolver.call(uri, if (outfit) OutfitContract.CANCEL else CosplayContract.CANCEL, null, Bundle().apply {
          putString("schema", schema); putString("ticket", value)
        })
      }
    }
  }
}

private class CharacterTryOnFailure(message: String) : Exception(message)

/** Worker-only bounded encoding; the system's borrowed screenshot is never recycled. */
internal object CharacterReferenceEncoder {
  /** Crop exactly what the user confirmed; never fall back to sending the full screen on failure. */
  fun crop(jpeg: ByteArray, selection: Rect): ByteArray {
    val source = requireNotNull(BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size))
    try {
      require(selection.width() >= 128 && selection.height() >= 128 &&
        Rect(0, 0, source.width, source.height).contains(selection))
      val selected = Bitmap.createBitmap(source, selection.left, selection.top, selection.width(), selection.height())
      try { return encode(selected) } finally { if (selected !== source) selected.recycle() }
    } finally { source.recycle() }
  }

  fun encode(source: Bitmap): ByteArray {
    require(!source.isRecycled && source.width > 0 && source.height > 0 && source.width.toLong() * source.height <= 64_000_000)
    val scale = minOf(1.0, CosplayContract.MAX_IMAGE_EDGE.toDouble() / maxOf(source.width, source.height))
    var owned = Bitmap.createScaledBitmap(source, maxOf(1, (source.width * scale).toInt()), maxOf(1, (source.height * scale).toInt()), true)
      .let { scaled -> try { requireNotNull(scaled.copy(Bitmap.Config.ARGB_8888, false)) } finally { if (scaled !== source) scaled.recycle() } }
    try {
      repeat(8) {
        for (quality in intArrayOf(90, 80, 70, 60, 50)) {
          val output = WipingBytes()
          try {
            check(owned.compress(Bitmap.CompressFormat.JPEG, quality, output))
            val jpeg = output.toByteArray()
            if (CharacterTryOnPolicy.boundedJpeg(jpeg)) return jpeg
            jpeg.fill(0)
          } finally { output.close() }
        }
        val smaller = Bitmap.createScaledBitmap(owned, maxOf(1, (owned.width * .8).toInt()), maxOf(1, (owned.height * .8).toInt()), true)
        if (smaller === owned) error("Reference is too large")
        owned.recycle(); owned = smaller
      }
      error("Reference is too large")
    } finally { owned.recycle() }
  }

  private class WipingBytes : ByteArrayOutputStream() {
    override fun close() { buf.fill(0); reset() }
  }
}
