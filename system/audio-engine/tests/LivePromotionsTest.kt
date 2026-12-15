// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/** Live foreground promotions are owned per client: a refused open releases only the promotion it names. */
fun main() {
    val scheduled = LinkedHashMap<Runnable, Long>()
    var anonymous = 0
    val promotions = LivePromotions({ task, delay -> scheduled[task] = delay }, { scheduled.remove(it) }, { "anonymous-${++anonymous}" })
    val expired = mutableListOf<String>()
    fun fire() = scheduled.keys.toList().forEach { it.run() }

    // Client A promoted; client B's open is refused (with its own token, or none): A's promotion stays.
    promotions.promoted("a", 30_000L) { expired += it; promotions.release(it) }
    check(scheduled.values.single() == 30_000L) { "one timeout per promotion: $scheduled" }
    check(!promotions.release("b") && !promotions.release(null)) { "another client's failure releases nothing" }
    check(!promotions.isEmpty && scheduled.size == 1) { "A still pending" }
    // B promoted too; A's own refusal releases only A.
    promotions.promoted("b", 30_000L) { expired += it; promotions.release(it) }
    check(promotions.release("a") && !promotions.isEmpty && scheduled.size == 1) { "A released, B pending" }
    check(!promotions.release("a")) { "a token is released once" }
    // B's session opened: claimed, nothing left to time out.
    promotions.claim("b")
    check(promotions.isEmpty && scheduled.isEmpty()) { "claimed promotion cancels its timeout" }

    // A promotion without a usable token (older client, malformed extra) is released only by its timeout.
    promotions.promoted(null, 30_000L) { expired += it; promotions.release(it) }
    promotions.promoted("bad token!", 30_000L) { expired += it; promotions.release(it) }
    check(!promotions.release(null) && !promotions.release("bad token!") && scheduled.size == 2) { "only timeouts release them" }
    fire()
    check(promotions.isEmpty && expired == listOf("anonymous-1", "anonymous-2")) { "timeouts released both: $expired" }

    // Promoting again with the same token restarts its single timeout; the pending set stays bounded.
    promotions.promoted("c", 30_000L) { promotions.release(it) }
    promotions.promoted("c", 30_000L) { promotions.release(it) }
    check(scheduled.size == 1) { "one timeout for a repeated token" }
    for (i in 0 until LivePromotions.MAX_PENDING + 4) promotions.promoted("t$i", 30_000L) { promotions.release(it) }
    check(scheduled.size == LivePromotions.MAX_PENDING) { "bounded: ${scheduled.size}" }
    promotions.clear()
    check(promotions.isEmpty && scheduled.isEmpty()) { "clear cancels every timeout" }
    check(LivePromotions.valid(java.util.UUID.randomUUID().toString()) && !LivePromotions.valid("") && !LivePromotions.valid("x".repeat(65)))
    println("PASS LivePromotionsTest: a refused open releases only its own promotion; others wait for their claim or timeout")
}
