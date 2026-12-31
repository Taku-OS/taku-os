// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio.realtime

/**
 * The one life of a bound service. Binding, connecting and closing run on different threads and may cross
 * in any order; one lock decides: after [close] nothing is bound, a service that still arrives is not
 * kept, and whatever was asked of the platform is undone once.
 */
internal class BoundService<S : Any>(private val platform: Platform<S>) {
    interface Platform<S> {
        /** False when the platform refused. It keeps a record of the connection even then, so [unbind] follows either way. */
        fun bind(): Boolean
        fun unbind()
        /** Starts watching for the death of [service]; throws when it is dead already. */
        fun watch(service: S)
        fun unwatch(service: S)
    }

    private enum class State { NEW, BOUND, CLOSED }

    private val lock = Any()
    private var state = State.NEW
    private var service: S? = null
    /** Requests made before the service arrived, in order. */
    private val waiting = mutableListOf<(S) -> Unit>()

    /** Binds unless this was closed first. False only when the platform refused. */
    fun open(): Boolean = synchronized(lock) {
        if(state == State.CLOSED) return true
        check(state == State.NEW) { "A service is bound once" }
        state = State.BOUND
        platform.bind()
    }

    fun connected(arrived: S): Unit = synchronized(lock) {
        if(state != State.BOUND) return
        platform.watch(arrived)
        service = arrived
        waiting.forEach { it(arrived) }
        waiting.clear()
    }

    /** Runs [action] now, once the service is there, or never when this is closed. */
    fun request(action: (S) -> Unit): Unit = synchronized(lock) {
        val current = service
        when {
            state == State.CLOSED -> Unit
            current == null -> waiting += action
            else -> action(current)
        }
    }

    /** [farewell] is the last thing a connected service hears. */
    fun close(farewell: (S) -> Unit) = synchronized(lock) {
        val bound = state == State.BOUND
        state = State.CLOSED
        waiting.clear()
        service.also { service = null }?.let { farewell(it); platform.unwatch(it) }
        if(bound) platform.unbind()
    }
}
