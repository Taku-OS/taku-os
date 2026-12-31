package org.agentos.agent.shared.nsh

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import org.json.JSONObject
import java.util.UUID

/**
 * How far each build got on its way to the screen, for every view of this app that mounts one. All of
 * them share one render host, so its end says little about any single card: a build is held responsible
 * only for a mount during which nothing else was being mounted. The first failure that others could have
 * caused makes it a suspect, which is from then on mounted alone; the second one that is its own refuses
 * it. A refused build is not mounted again, in this process or the next; another build or publication
 * starts afresh.
 *
 * It also knows how that render host is. While the host answers nobody, nothing is mounted, and a mount
 * that is left unanswered says something about its build only if the host was well right before and had
 * nothing else to do.
 *
 * Used on the main thread. An attempt is written down before the render host is asked, because that may
 * be the last thing this process does.
 */
internal class NshMountLedger(private val store: SharedPreferences, private val clock: () -> Long = SystemClock::elapsedRealtime) {
  enum class Phase { SENT, ATTACHED, DRAWN, REFUSED }

  enum class Verdict {
    /** Not this build's doing, or not proven: it is mounted again, alone. */
    AGAIN,
    REFUSED,
    /** It has drawn before, so the build is good; the view rests before it tries again. */
    REST,
    /** This mount was already accounted for. */
    KNOWN,
  }

  private class Flight(val key: String, val alone: Boolean, val hostWasWell: Boolean) {
    /** Another build was being mounted at some moment of this mount. */
    var shared = false
    /** The render host is restarted for another mount's sake. */
    var excused = false
  }

  /** How often a build ended after it had drawn, and when it may be mounted again. */
  private class Rest(var ends: Int, var until: Long)

  private enum class Host {
    /** It has answered since anything last went wrong, or is a new process. */
    WELL,
    /** Nothing says that it is well. */
    UNPROVEN, ENDING, UNRESPONSIVE,
  }

  /** A bundle nobody can compile again: what the render host said of it, and until when that is not asked again. */
  private class Lost(val code: String, val until: Long)

  private val session = UUID.randomUUID().toString()
  private val flights = LinkedHashMap<String, Flight>()
  private val rests = HashMap<String, Rest>()
  private val lost = HashMap<String, Lost>()
  private var host = Host.UNPROVEN
  private var nextHostCheck = 0L
  /** Counts the render host's processes, so that what is said of one is not taken for the next. */
  var hostGeneration = 0
    private set

  fun refused(project: NshProject) = phase(entry(project)) == Phase.REFUSED

  /** Taku Assistant has nothing to compile [project] from, whose bundle the render host refused with [code]. */
  fun lose(project: NshProject, code: String) {
    val now = clock()
    lost.values.removeIf { it.until <= now }
    lost[project.attemptKey] = Lost(code, now + LOST_MS)
  }

  /** Why there is no use in mounting [project], as far as is known. An update of Taku Assistant can change that, so not for good. */
  fun lost(project: NshProject): String? = lost[project.attemptKey]?.takeIf { it.until > clock() }?.code

  /** Whether the render host takes mounts, or may. */
  val hostTakesMounts: Boolean get() = host == Host.WELL || host == Host.UNPROVEN

  val hostUnresponsive: Boolean get() = host == Host.UNRESPONSIVE

  /** Whether it is time to ask how the render host is; true for one view at a time. */
  fun hostCheckDue(): Boolean = (clock() >= nextHostCheck).also { due -> if (due) nextHostCheck = clock() + HOST_CHECK_MS }

  /** The render host's main thread has just answered something. */
  fun hostHeard() {
    if (host != Host.ENDING) host = Host.WELL
  }

  /** What the render host said when it was asked in [generation]. */
  fun hostSaid(health: NshRenderHost.Health, generation: Int) {
    if (generation != hostGeneration) return
    host = when (health) {
      NshRenderHost.Health.WELL -> Host.WELL
      NshRenderHost.Health.ENDING -> Host.ENDING
      NshRenderHost.Health.UNRESPONSIVE -> Host.UNRESPONSIVE
    }
    nextHostCheck = clock() + if (host == Host.ENDING) HOST_END_MS else HOST_CHECK_MS
    // What is being mounted there now fails for that reason alone.
    if (host == Host.ENDING) flights.values.forEach { it.excused = true }
  }

  /** The render host's process has ended, and the next one starts afresh. */
  fun hostGone() {
    hostGeneration++
    host = Host.WELL
  }

  /** How long the view of [project] still rests after builds ended under it. */
  fun rest(project: NshProject): Long = rests[project.attemptKey]?.let { it.until - clock() }?.coerceAtLeast(0L) ?: 0L

  /** Whether [project] may be mounted now. A suspect waits for the others, and the others wait for it. */
  fun admits(project: NshProject): Boolean = flights.values.none { it.alone } && (!suspect(entry(project)) || flights.isEmpty())

  fun sent(project: NshProject, mountId: String) {
    val entry = entry(project)
    val flight = Flight(project.attemptKey, alone = suspect(entry), hostWasWell = host == Host.WELL)
    if (flights.isNotEmpty()) {
      flight.shared = true
      flights.values.forEach { it.shared = true }
    }
    flights[mountId] = flight
    if (phase(entry) != Phase.DRAWN) write(project.attemptKey, entry.put(PHASE, Phase.SENT.name).put(SESSION, session))
  }

  fun attached(project: NshProject, mountId: String) {
    val entry = entry(project)
    if (mountId in flights && phase(entry) == Phase.SENT) write(project.attemptKey, entry.put(PHASE, Phase.ATTACHED.name))
  }

  fun drawn(project: NshProject, mountId: String) {
    lost.remove(project.attemptKey)
    if (flights.remove(mountId) != null) write(project.attemptKey, JSONObject().put(PHASE, Phase.DRAWN.name))
  }

  /** The view let go of the mount: it scrolled away, or shows something else. That is nobody's failure. */
  fun released(project: NshProject, mountId: String) {
    if (flights.remove(mountId) == null) return
    val entry = entry(project)
    if (phase(entry) != Phase.DRAWN) write(project.attemptKey, entry.put(SESSION, ""))
  }

  /** The mount ended without the build saying why: the render host died, or nothing was drawn in time. */
  fun failed(project: NshProject, mountId: String): Verdict {
    val flight = flights.remove(mountId) ?: return Verdict.KNOWN
    if (host == Host.WELL) host = Host.UNPROVEN
    if (phase(entry(project)) == Phase.DRAWN) return rested(project)
    if (flight.excused) return Verdict.AGAIN
    return suspected(project, mountId, strike = !flight.shared)
  }

  /**
   * The mount was not answered, and the render host answers nothing at all. Any build may have done that,
   * also one that drew long ago; it is this one's doing only if it was checked alone in a host that was well.
   */
  fun unanswered(project: NshProject, mountId: String): Verdict {
    val flight = flights.remove(mountId) ?: return Verdict.KNOWN
    if (flight.excused || phase(entry(project)) == Phase.DRAWN) return Verdict.AGAIN
    return suspected(project, mountId, strike = flight.alone && flight.hostWasWell)
  }

  private fun suspected(project: NshProject, mountId: String, strike: Boolean): Verdict {
    val entry = entry(project)
    val strikes = entry.optInt(STRIKES) + if (strike) 1 else 0
    if (strikes >= MAX_STRIKES) return refused(project, mountId)
    write(project.attemptKey, entry.put(STRIKES, strikes).put(SUSPECT, true))
    return Verdict.AGAIN
  }

  /** The build's own script or bundle ended the mount, which needs no second opinion. */
  fun refused(project: NshProject, mountId: String): Verdict {
    flights.remove(mountId)
    if (phase(entry(project)) == Phase.DRAWN) return rested(project)
    write(project.attemptKey, JSONObject().put(PHASE, Phase.REFUSED.name))
    return Verdict.REFUSED
  }

  /** A build that had drawn ended. It is not to blame for good, but must not be mounted in a loop either. */
  fun rested(project: NshProject): Verdict {
    val now = clock()
    val rest = rests[project.attemptKey]?.takeIf { now - it.until < CALM_MS } ?: Rest(0, now)
    rest.until = now + RESTS_MS[rest.ends.coerceAtMost(RESTS_MS.lastIndex)]
    rest.ends++
    rests[project.attemptKey] = rest
    return Verdict.REST
  }

  private fun phase(entry: JSONObject) = entry.optString(PHASE).ifEmpty { null }?.let(Phase::valueOf)

  /** Also one whose mount was under way when an earlier process of this app ended. */
  private fun suspect(entry: JSONObject) = entry.optBoolean(SUSPECT) ||
    phase(entry) in UNDER_WAY && entry.optString(SESSION).let { it.isNotEmpty() && it != session }

  private fun entry(project: NshProject) = JSONObject(store.getString(project.attemptKey, null) ?: "{}")

  private fun write(key: String, entry: JSONObject) {
    val edit = store.edit().putString(key, entry.put(AT, System.currentTimeMillis()).toString())
    val all = store.all
    if (all.size >= MAX_ENTRIES && key !in all) {
      val oldest = all.entries.sortedBy { JSONObject(it.value as String).optLong(AT) }.take(all.size - MAX_ENTRIES + 1)
      for ((old, _) in oldest) edit.remove(old)
    }
    edit.commit()
  }

  companion object {
    private const val PHASE = "phase"
    private const val STRIKES = "strikes"
    private const val SUSPECT = "suspect"
    private const val SESSION = "session"
    private const val AT = "at"
    private const val MAX_STRIKES = 2
    private const val MAX_ENTRIES = 512
    private val UNDER_WAY = setOf(Phase.SENT, Phase.ATTACHED)
    private val RESTS_MS = longArrayOf(1_000L, 10_000L, 60_000L, 300_000L)
    /** A build that stayed up this long after its rest starts over. */
    private const val CALM_MS = 600_000L
    private const val LOST_MS = 600_000L
    private const val HOST_CHECK_MS = 10_000L
    /** Time for a render host that said it would end to do so. */
    private const val HOST_END_MS = 5_000L

    /** The one of the running app, with that app. */
    private var instance: Pair<Context, NshMountLedger>? = null

    fun get(context: Context): NshMountLedger = synchronized(this) {
      val app = context.applicationContext
      instance?.takeIf { it.first === app }?.second
        ?: NshMountLedger(app.getSharedPreferences("nsh-mounts", Context.MODE_PRIVATE)).also { instance = app to it }
    }

    /** Forgets it as the end of the process would, for tests. */
    internal fun reset() = synchronized(this) { instance = null }
  }
}
