// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * `audio.capabilities` on an engine that has no settings yet (the cold `taku call audio.capabilities`
 * report): the request waits for the configuration service's first snapshot, bounded, and is refused
 * with the real reason when none comes. The engine is modelled as the few lines AudioEngineService
 * adds around [ConfigurationGate]; the service itself needs Android and is not run here.
 */
private class Engine {
    var now = 0L
    /** The settings as last pushed, or null: no snapshot yet. */
    var config: Map<String, Any>? = null
    val gate = ConfigurationGate<String>(now = { now })
    val answers = LinkedHashMap<String, String>()
    private val timers = ArrayList<Long>()

    /** What the service answers from: the Live provider saved, and whether the caller is known. */
    private fun capabilities(id: String) {
        val c = config
        if(c == null) {
            val wait = gate.hold(id)
            if(wait == null) answers[id] = "error ${ConfigurationGate.CODE}: ${gate.reason()}" else timers.add(now + wait)
            return
        }
        answers[id] = "live.profileId=${c["profileId"]} consumerAuthorized=${c["authorized"]}"
    }
    fun call(id: String) = capabilities(id)
    fun snapshot(profileId: String) { config = mapOf("profileId" to profileId, "authorized" to true); for(id in gate.available()) capabilities(id) }
    fun unavailable(cause: String?) { config = null; gate.unreadable(cause) }
    fun advance(ms: Long) {
        now += ms
        if(timers.removeAll { it <= now }) for(id in gate.expire()) answers[id] = "error ${ConfigurationGate.CODE}: ${gate.reason()}"
    }
}

fun main() {
    // No snapshot yet: the process started for this very call.
    val cold = Engine()
    cold.call("c-1"); cold.advance(40); cold.call("c-2")
    check(cold.answers.isEmpty() && cold.gate.waiting == 2) { "a cold engine does not answer from no settings: ${cold.answers}" }
    cold.advance(60); cold.snapshot("moss-live")
    check(cold.answers == mapOf("c-1" to "live.profileId=moss-live consumerAuthorized=true", "c-2" to "live.profileId=moss-live consumerAuthorized=true")) {
        "the saved provider and the real authorisation, in order: ${cold.answers}" }
    check("fal-grok" !in cold.answers.toString() && cold.gate.waiting == 0) { "never the default provider" }
    cold.advance(ConfigurationGate.WAIT_MS + 10)
    check(cold.answers.size == 2) { "an answered request is not refused later" }
    cold.call("c-3")
    check(cold.answers["c-3"] == "live.profileId=moss-live consumerAuthorized=true") { "warm: answered at once" }

    // The configuration service cannot be read.
    val down = Engine()
    down.call("d-1")
    down.unavailable("IOException: Connection refused")
    down.advance(ConfigurationGate.WAIT_MS - 1)
    check(down.answers.isEmpty()) { "still inside the wait: a retry may yet succeed" }
    down.advance(2)
    check(down.answers["d-1"] == "error CONFIG_UNAVAILABLE: Audio settings are not available yet: IOException: Connection refused") { "refused with the real cause: ${down.answers}" }
    check("profileId" !in down.answers.toString()) { "no provider is reported when the settings are unknown" }
    // No cause known (nothing failed, nothing arrived): said as such.
    val silent = Engine()
    silent.call("s-1"); silent.advance(ConfigurationGate.WAIT_MS + 1)
    check(silent.answers["s-1"] == "error CONFIG_UNAVAILABLE: Audio settings are not available yet: the configuration service has not answered") { "${silent.answers}" }
    // The service comes back inside the wait: the request is answered, and the old cause is forgotten.
    val flaky = Engine()
    flaky.call("f-1"); flaky.unavailable("IOException: Connection refused"); flaky.advance(1_600); flaky.snapshot("gemini-live")
    check(flaky.answers["f-1"] == "live.profileId=gemini-live consumerAuthorized=true" && flaky.gate.error == null) { "${flaky.answers}" }
    flaky.advance(ConfigurationGate.WAIT_MS)
    check(flaky.answers.size == 1) { "its timer finds nothing left to refuse" }
    // Lost later: a warm engine that loses the service waits again instead of reporting defaults.
    flaky.unavailable("the configuration service closed the stream"); flaky.call("f-2")
    check("f-2" !in flaky.answers) { "held" }
    flaky.advance(ConfigurationGate.WAIT_MS + 1)
    check(flaky.answers["f-2"]!!.endsWith("the configuration service closed the stream")) { "${flaky.answers}" }
    // Each request waits its own time, and the number held is bounded.
    val many = Engine()
    many.call("m-0"); many.advance(2_000)
    repeat(ConfigurationGate.CAPACITY - 1) { many.call("m-${it + 1}") }
    many.call("m-over")
    check(many.answers.keys == setOf("m-over") && many.answers["m-over"]!!.startsWith("error CONFIG_UNAVAILABLE")) { "beyond capacity: refused at once" }
    many.advance(1_001)
    check(many.answers.keys == setOf("m-over", "m-0")) { "only the request whose wait is over: ${many.answers.keys}" }
    many.snapshot("moss-live")
    check(many.answers.size == ConfigurationGate.CAPACITY + 1 && many.answers["m-1"]!!.startsWith("live.profileId=moss-live")) { "the rest are answered from the snapshot" }
    check(ConfigurationGate<String>(now = { 0L }).apply { unreadable("x".repeat(500)) }.error!!.length == 160) { "a cause is kept short" }
    println("PASS cold capabilities: a request before the first settings snapshot waits up to ${ConfigurationGate.WAIT_MS} ms, is answered from the saved settings, or refused CONFIG_UNAVAILABLE with the cause")
}
