// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

fun main() {
    var now = 0L
    val removed = mutableListOf<Long>()
    val remove: (Long) -> Unit = { removed += it }
    val handle = CredentialHandle { now }

    // Only the result of the expected lock request, with a lock set, is kept.
    handle.receive(1, lockSet = true, remove = remove)
    check(!handle.available && removed == listOf(1L))
    handle.expect()
    handle.receive(2, lockSet = false, remove = remove)
    check(!handle.available && removed == listOf(1L, 2L))
    handle.expect()
    handle.receive(null, lockSet = true, remove = remove)
    handle.receive(3, lockSet = true, remove = remove)
    check(!handle.available && removed == listOf(1L, 2L, 3L)) { "one request, one result" }

    // A newer lock result replaces and revokes the older handle.
    handle.expect()
    handle.receive(4, lockSet = true, remove = remove)
    handle.expect()
    handle.receive(5, lockSet = true, remove = remove)
    check(handle.available && removed.last() == 4L)

    // take() transfers ownership exactly once and never revokes the handed-over value.
    check(handle.take(remove) == 5L && !handle.available && handle.take(remove) == null)
    check(removed.last() == 4L)

    // peek() lends without transferring; a cancelled request accepts nothing.
    handle.expect()
    handle.cancelRequest()
    handle.receive(8, lockSet = true, remove = remove)
    check(!handle.available && removed.last() == 8L)
    handle.expect()
    handle.receive(9, lockSet = true, remove = remove)
    check(handle.peek(remove) == 9L && handle.peek(remove) == 9L && handle.available)
    handle.release(remove)
    check(removed.last() == 9L && handle.peek(remove) == null)

    // A stale handle is revoked instead of handed out; release() revokes an unused one.
    handle.expect()
    handle.receive(6, lockSet = true, remove = remove)
    now += CredentialHandle.MAX_AGE_MS + 1
    check(!handle.available && handle.take(remove) == null && removed.last() == 6L)
    handle.expect()
    handle.receive(7, lockSet = true, remove = remove)
    handle.release(remove)
    handle.release(remove)
    check(removed.count { it == 7L } == 1 && handle.take(remove) == null)
    println("Credential handle checks passed")
}
