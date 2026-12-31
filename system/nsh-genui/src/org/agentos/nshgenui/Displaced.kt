package org.agentos.nshgenui

import org.agentos.genui.MountIdentity

/**
 * The views a presentation was taken from, each with the mount it lost and [V], the way to tell it. A presentation has
 * one session; a second view that asks for it gets it, and the first is told when it is free again. Used on one thread.
 */
internal class Displaced<V : Any> {
    private val waiting = HashMap<String, ArrayList<Pair<MountIdentity, V>>>()

    /**
     * [by] takes the session of [previous], which [view] is told of. False when both are mounts of the same view,
     * which mounts again and waits for nothing.
     */
    fun take(previous: MountIdentity, view: V, by: MountIdentity): Boolean {
        if (previous.instanceId == by.instanceId) return false
        val views = waiting.getOrPut(previous.presentationRef) { ArrayList() }
        views.removeAll { it.first.instanceId == previous.instanceId }
        views += previous to view
        // A view that never comes back is forgotten for the ones that asked after it.
        while (views.size > MAX_WAITING) views.removeAt(0)
        return true
    }

    /** [mount]'s view has the presentation now, and waits for it no longer. */
    fun has(mount: MountIdentity) = leaves(mount)

    /** The view of [mount] wants the presentation no more. */
    fun leaves(mount: MountIdentity) {
        val views = waiting[mount.presentationRef] ?: return
        views.removeAll { it.first.instanceId == mount.instanceId }
        if (views.isEmpty()) waiting.remove(mount.presentationRef)
    }

    /** Whom to tell that nobody shows [presentationRef] any more, with the mount each lost. They wait no longer. */
    fun free(presentationRef: String): List<Pair<MountIdentity, V>> = waiting.remove(presentationRef).orEmpty()

    private companion object {
        const val MAX_WAITING = 8
    }
}
