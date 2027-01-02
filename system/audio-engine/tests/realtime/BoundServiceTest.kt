// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio.realtime

import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread

private class Android(val accepts: Boolean = true, val dead: Boolean = false) : BoundService.Platform<String> {
    val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
    override fun bind(): Boolean { calls += "bind"; return accepts }
    override fun unbind() { calls += "unbind" }
    override fun watch(service: String) { if(dead) throw IllegalStateException("dead"); calls += "watch" }
    override fun unwatch(service: String) { calls += "unwatch" }
}

private fun requestsWaitForTheService() {
    val android = Android(); val service = BoundService(android)
    service.request { android.calls += "a:$it" }
    check(service.open() && android.calls == listOf("bind"))
    service.request { android.calls += "b:$it" }; service.connected("s"); service.request { android.calls += "c:$it" }
    service.close { android.calls += "bye:$it" }
    service.request { android.calls += "late" }; service.close { android.calls += "again" }
    check(android.calls == listOf("bind", "watch", "a:s", "b:s", "c:s", "bye:s", "unwatch", "unbind")) { "${android.calls}" }
}

private fun aClosedOneNeverBinds() {
    val android = Android(); val service = BoundService(android)
    service.close { android.calls += "bye" }
    check(service.open()) { "not a refusal: nobody wants it any more" }
    service.connected("s"); service.request { android.calls += "late" }
    check(android.calls.isEmpty()) { "${android.calls}" }
}

private fun aServiceThatArrivesTooLateIsNotKept() {
    val android = Android(); val service = BoundService(android)
    service.open(); service.request { android.calls += "a" }
    service.close { android.calls += "bye" }; service.connected("s")
    check(android.calls == listOf("bind", "unbind")) { "neither watched nor spoken to: ${android.calls}" }
}

private fun aRefusalIsUndoneToo() {
    val refused = Android(accepts = false); BoundService(refused).run { check(!open()); close {} }
    check(refused.calls == listOf("bind", "unbind"))
    val dead = Android(dead = true); BoundService(dead).run { open(); check(runCatching { connected("s") }.isFailure); close { dead.calls += "bye" } }
    check(dead.calls == listOf("bind", "unbind")) { "${dead.calls}" }
}

/** Setting up, the arrival and the hang-up come from three threads. */
private fun theyMayCrossInAnyOrder() {
    repeat(3_000) {
        val android = Android(); val service = BoundService(android); val start = CyclicBarrier(3)
        val threads = listOf({ service.request { android.calls += "prepare" }; service.open(); Unit }, { service.connected("s") }, { service.close { android.calls += "bye" } })
            .map { action -> thread { start.await(); action() } }
        threads.forEach(Thread::join)
        fun count(call: String) = android.calls.count { it == call }
        check(count("bind") == count("unbind") && count("bind") <= 1 && count("watch") == count("unwatch") && count("watch") <= count("bind")) { "${android.calls}" }
        check(count("bind") == 0 || android.calls.last() == "unbind") { "nothing after the end: ${android.calls}" }
    }
}

fun main() {
    requestsWaitForTheService()
    aClosedOneNeverBinds()
    aServiceThatArrivesTooLateIsNotKept()
    aRefusalIsUndoneToo()
    theyMayCrossInAnyOrder()
    println("BoundServiceTest: 5 passed")
}
