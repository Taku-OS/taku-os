package org.agentos.audio

private const val PCM_BYTES_PER_SECOND = 24_000L * 2

private fun expectBacklog(message: String, operation: () -> Unit) {
    val failure = runCatching(operation).exceptionOrNull()
    check(failure is AudioFailure && failure.code == "QUEUE_BACKLOG" &&
        failure.message.orEmpty().contains(message)) { "Expected QUEUE_BACKLOG: $message" }
}

fun main() {
    val queue = CallPlaybackQueue()
    val burstBytes = PCM_BYTES_PER_SECOND * 12
    queue.checkEnqueue(0, burstBytes.toInt())
    for (seconds in 0L..12L) {
        queue.observe(burstBytes - seconds * PCM_BYTES_PER_SECOND, seconds * 24_000, seconds * 1_000)
    }

    val remainingAtLimit = (PCM_BYTES_PER_SECOND * 16 - burstBytes).toInt()
    queue.checkEnqueue(burstBytes, remainingAtLimit)
    expectBacklog("exceeds sixteen seconds") { queue.checkEnqueue(burstBytes, remainingAtLimit + 2) }

    queue.observe(320, 288_000, 30_000)
    queue.observe(320, 288_000, 34_900)
    queue.observe(240, 288_040, 34_950)
    queue.observe(240, 288_040, 39_949)
    expectBacklog("stopped advancing") { queue.observe(240, 288_040, 39_950) }

    queue.reset()
    queue.observe(320, 0, 50_000)
    queue.checkEnqueue(320, 160)
    expectBacklog("stopped advancing") { queue.observe(480, 0, 55_000) }
    println("Call playback burst, limit, progress and reset passed")
}
