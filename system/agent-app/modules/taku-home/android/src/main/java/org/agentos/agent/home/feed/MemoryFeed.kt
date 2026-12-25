package org.agentos.agent.home.feed

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent as AndroidIntent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ResultReceiver
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Times are live data. A failed read hides them without discarding the user's placement choices. */
internal class MemoryFeed(
  private val context: Context,
  private val replace: (Long, List<FeedCard>, Set<String>?, Boolean) -> Unit,
  private val read: (suspend () -> JSONObject)?,
  private val register: (ContentObserver) -> Unit = { context.contentResolver.registerContentObserver(URI, false, it) },
) {
  private val main = Handler(Looper.getMainLooper())
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val generation = AtomicLong()
  private var registered = false
  private var retryMillis = 1_000L
  private val refresh = Runnable { invalidate() }
  private val observer = object : ContentObserver(main) {
    override fun onChange(selfChange: Boolean) = invalidate()
  }
  private val broadcasts = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: AndroidIntent) {
      if (intent.data != null && intent.data?.schemeSpecificPart != PACKAGE) return
      if (intent.data != null && registered) {
        context.contentResolver.unregisterContentObserver(observer)
        registered = false
      }
      invalidate()
    }
  }

  fun start() {
    main.post {
      context.registerReceiver(broadcasts, IntentFilter().apply {
        addAction(AndroidIntent.ACTION_USER_PRESENT)
        addAction(AndroidIntent.ACTION_TIME_CHANGED)
        addAction(AndroidIntent.ACTION_TIMEZONE_CHANGED)
      }, Context.RECEIVER_NOT_EXPORTED)
      context.registerReceiver(broadcasts, IntentFilter().apply {
        addDataScheme("package")
        addAction(AndroidIntent.ACTION_PACKAGE_ADDED)
        addAction(AndroidIntent.ACTION_PACKAGE_REMOVED)
        addAction(AndroidIntent.ACTION_PACKAGE_CHANGED)
        addAction(AndroidIntent.ACTION_PACKAGE_DATA_CLEARED)
        addAction(AndroidIntent.ACTION_PACKAGE_RESTARTED)
      }, Context.RECEIVER_NOT_EXPORTED)
      invalidate()
    }
  }

  internal fun current(request: Long) = generation.get() == request

  // Called under the repository lock. A pending pre-reset read cannot refill the cleared feed.
  fun reset() {
    generation.incrementAndGet()
    main.post(refresh)
  }

  private var owner: IBinder? = null
  private val death = IBinder.DeathRecipient { main.post(refresh) }
  private fun observeProcess(next: IBinder?): Boolean {
    if (next === owner) return next == null || next.isBinderAlive
    owner?.let { if (it.isBinderAlive) it.unlinkToDeath(death, 0) }
    owner = null
    try {
      next?.linkToDeath(death, 0)
      owner = next
      return true
    } catch (_: android.os.RemoteException) {
      return false
    }
  }

  private fun retry(request: Long) {
    if (!current(request)) return
    replace(request, emptyList(), null, false)
    main.postDelayed(refresh, retryMillis)
    retryMillis = (2 * retryMillis).coerceAtMost(30_000)
  }

  fun invalidate() {
    val request = generation.incrementAndGet()
    main.removeCallbacks(refresh)
    // Older or absent Memory versions do not provide this optional source.
    // Keep ordinary Home reads independent of the broadcast response timeout.
    if (read == null && context.checkSelfPermission(PERMISSION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
      observeProcess(null)
      replace(request, emptyList(), emptySet(), false)
      return
    }
    replace(request, emptyList(), null, true)
    if (!registered) {
      try {
        register(observer)
        registered = true
      } catch (_: SecurityException) {
        retry(request)
        return
      }
    }
    scope.launch {
      val result = snapshot()
      main.post {
        if (!current(request)) return@post
        if (result == null || !observeProcess(result.owner)) {
          retry(request)
          return@post
        }
        retryMillis = 1_000
        val now = System.currentTimeMillis()
        replace(request, result.cards.filterNot { it.expired(now) }, result.retained, false)
        result.cards.minOfOrNull { it.expiresAt!! }?.let {
          main.postDelayed(refresh, (it - now).coerceAtLeast(1))
        }
      }
    }
  }

  private data class Snapshot(val cards: List<FeedCard>, val retained: Set<String>, val owner: IBinder?)

  // Waiting for a one-way ResultReceiver reply suspends, without keeping a Binder worker occupied.
  private suspend fun request(): Bundle? = suspendCancellableCoroutine { waiting ->
    val reply = object : ResultReceiver(null) {
      override fun onReceiveResult(code: Int, data: Bundle?) {
        if (waiting.isActive) waiting.resume(if (code == 1) data else null)
      }
    }
    // Marshal the framework type. The receiver process cannot load Home's anonymous subclass.
    val parcel = Parcel.obtain()
    val remote = try {
      reply.writeToParcel(parcel, 0)
      parcel.setDataPosition(0)
      ResultReceiver.CREATOR.createFromParcel(parcel)
    } finally {
      parcel.recycle()
    }
    context.sendBroadcast(AndroidIntent().setClassName(PACKAGE, "$PACKAGE.InvitationFeedReceiver")
      .addFlags(AndroidIntent.FLAG_RECEIVER_FOREGROUND).putExtra("reply", remote), PERMISSION)
  }

  private suspend fun snapshot(): Snapshot? = withContext(Dispatchers.IO) {
    withTimeoutOrNull(4_000) {
      try {
        val response = if (read == null) request() ?: return@withTimeoutOrNull null else null
        val result = if (read == null) JSONObject(requireNotNull(response?.getString("snapshot"))) else read.invoke()
        val ids = result.getJSONArray("retained")
        val retained = (0 until ids.length()).mapTo(mutableSetOf()) { ids.getString(it) }
        val cards = result.getJSONArray("cards")
        val parsed = (0 until cards.length()).mapNotNull { index ->
          try {
            FeedCard.parse(cards.getJSONObject(index), "agent").also { card ->
              require(card.id.startsWith(PREFIX) && card.id in retained && card.expiresAt != null)
              require(card.json.getJSONObject("source").getString("package") == PACKAGE)
              require(references(card).isNotEmpty())
            }
          } catch (_: Exception) {
            android.util.Log.w("TakuHome", "Invalid invitation at index $index")
            null
          }
        }
        Snapshot(parsed, retained, response?.getBinder("owner"))
      } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        null
      }
    }
  }

  /** Ask Taku must re-read all decision versions, even if the observer callback is queued. */
  suspend fun checkCurrent(card: FeedCard) {
    val latest = snapshot()
    val fresh = latest?.cards?.firstOrNull { it.id == card.id }
    if (latest?.owner?.isBinderAlive == false || !matches(card, fresh)) {
      throw FeedException("CARD_CHANGED", "This invitation is no longer current")
    }
  }

  // A refresh parses new objects for every card, even when only an unrelated
  // invitation changed. Compare what enters the draft and all its citations.
  fun matches(expected: FeedCard, current: FeedCard?): Boolean {
    val now = System.currentTimeMillis()
    return current != null && current.id == expected.id && current.summary == expected.summary &&
      !current.expired(now) && !expected.expired(now) && references(current) == references(expected)
  }

  private fun references(card: FeedCard): List<Pair<String, Long>> {
    val state = card.json.getJSONObject("ui").getJSONObject("state")
    val refs = state.getJSONArray("decisions")
    return List(refs.length()) { index ->
      val ref = refs.getJSONObject(index)
      ref.getString("decisionId") to ref.getLong("decisionRevision")
    } + if (state.has("groupRevision")) {
      listOf(state.getString("groupRevision").also { require(it.isNotBlank()) } to state.getLong("decisionCount"))
    } else emptyList()
  }

  companion object {
    const val PACKAGE = "org.agentos.memory"
    const val PREFIX = "memory.invite."
    private const val PERMISSION = "$PACKAGE.READ_INVITATION_FEED"
    private val URI = Uri.parse("content://org.agentos.memory.open-access/invitation-home")
  }
}
