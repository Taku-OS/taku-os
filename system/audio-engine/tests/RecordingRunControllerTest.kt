// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

fun main() {
    val session=RecordingSession()
    val token=session.start().generation
    fun step(cell: Boolean=false, comm: Boolean=false, live: Boolean=false, voice: Boolean=false,
             route: String?="mic", policy: Boolean=true) =
        RecordingState.select(session.snapshot().manuallyPaused,policy,
            RecordingState.context(cell,comm,live,voice),route,"ANDROID_SILENCED")
    val ambient=step()
    check(ambient.source=="ambient")
    val cell=step(cell=true,route="voiceCall")
    check(cell.source=="call" && ambient.transition(cell)=="CALL_STARTED")
    check(cell.transition(ambient)=="CALL_ENDED")
    val voip=step(comm=true,route="mic+playback")
    check(voip.source=="call" && voip.transition(ambient)=="CALL_ENDED")
    val live=step(live=true,voice=true)
    check(ambient.transition(live)=="LIVE_STARTED" && live.transition(ambient)=="LIVE_ENDED")
    check(step(cell=true,live=true).context=="cellular")
    check(step(voice=true).context=="communication")
    val gap=step(route=null)
    check(gap.source=="gap" && ambient.transition(gap)=="ANDROID_SILENCED")
    check(gap.transition(ambient)=="RECOVERED" && session.current(token))
    check(step(comm=true,route="playback").source=="call")
    check(step(policy=false).source=="gap")
    session.pause()
    check(step(cell=true,route=null).source=="paused" && !session.current(token))
    session.resume()
    check(step()==ambient && session.current(token))
    session.stop()
    check(!session.current(token))
    println("RecordingRunControllerTest passed: ambient, calls, Live, partial inputs, gaps and explicit pause")
}
