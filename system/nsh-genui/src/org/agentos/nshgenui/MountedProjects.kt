package org.agentos.nshgenui

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.agentos.genui.RenderTarget

/** A project that a view shows. */
internal interface MountedProject {
    val target: RenderTarget
    /** Whether it has drawn and was not taken down since. */
    val isMounted: Boolean

    fun destroy()
}

/** What became of something that was to be sent to a view. */
internal enum class Delivery(val code: String) {
    SENT(""),
    /** The view did not take it. */
    REFUSED("DELIVERY_REFUSED"),
    NOT_MOUNTED("VIEW_NOT_MOUNTED"),
    /** Something else is shown there than the version it was meant for. */
    OTHER_VERSION("VERSION_CONFLICT"),
    /** The render thread did not get to it. It was withdrawn and will not be sent any more. */
    BUSY("BUSY"),
}

/**
 * The project each presentation shows. Mounting, taking down and sending all happen on the [renderThread],
 * so what [sendIfCurrent] finds is still there when it sends.
 */
internal class MountedProjects<M : MountedProject>(private val renderThread: RenderThread) {
    private val mounted = ConcurrentHashMap<String, M>()

    fun register(project: M) {
        renderThread.run {
            mounted.put(project.target.presentationRef, project)?.destroy()
            Unit
        }
    }

    fun unregister(project: M) {
        renderThread.run { mounted.remove(project.target.presentationRef, project) }
    }

    fun close(presentationRef: String): Boolean = renderThread.run { mounted.remove(presentationRef)?.also { it.destroy() } != null } == true

    fun get(presentationRef: String): M? = mounted[presentationRef]

    fun all(): Collection<M> = mounted.values

    /** Has [send] give something to the view that shows [target], and to no other; [send] says whether the view took it. */
    fun sendIfCurrent(target: RenderTarget, send: (M) -> Boolean): Delivery = renderThread.run {
        val project = mounted[target.presentationRef]
        when {
            project == null || !project.isMounted -> Delivery.NOT_MOUNTED
            !target.isShownBy(project.target) -> Delivery.OTHER_VERSION
            send(project) -> Delivery.SENT
            else -> Delivery.REFUSED
        }
    } ?: Delivery.BUSY
}

/** The one thread that views live on, for callers on any other. */
internal class RenderThread(
    private val isCurrent: () -> Boolean,
    private val post: (Runnable) -> Unit,
    private val patienceMs: Long = PATIENCE_MS,
) {
    /** What [work] gives, or null when the thread did not begin it in time; then it never will. */
    fun <T : Any> run(work: () -> T): T? {
        if (isCurrent()) return work()
        val claimed = AtomicBoolean()
        val done = CountDownLatch(1)
        var result: Result<T>? = null
        post(Runnable {
            if (!claimed.compareAndSet(false, true)) return@Runnable
            result = runCatching(work)
            done.countDown()
        })
        if (!done.await(patienceMs, TimeUnit.MILLISECONDS)) {
            if (claimed.compareAndSet(false, true)) return null
            done.await()
        }
        return result!!.getOrThrow()
    }

    private companion object {
        const val PATIENCE_MS = 3_000L
    }
}
