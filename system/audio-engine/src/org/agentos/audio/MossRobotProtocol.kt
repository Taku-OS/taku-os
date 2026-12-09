// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONArray
import org.json.JSONObject

/**
 * MOSS-Live robot mode: the five `robot_*` tools, the instruction block that goes with them, and the
 * text rules around them (stop words, a reply that only talks about moving, what the model should do
 * after a result). Declared only while robot mode is on; the tools run inside this process
 * ([RobotFastPath]) and never reach Taku Agent. Free of Android types so host tests cover it.
 */
internal object MossRobotProtocol {
    const val EXECUTE_MOTION = "robot_execute_motion"
    const val RECOVER = "robot_recover"
    const val PLAY_MOTION = "robot_play_motion"
    const val GESTURE = "robot_gesture"
    const val STOP = "robot_stop"
    val TOOLS = listOf(EXECUTE_MOTION, RECOVER, PLAY_MOTION, GESTURE, STOP)
    /** Tools that start a gateway task; a newer one replaces the task still running. */
    val TASK_TOOLS = setOf(EXECUTE_MOTION, RECOVER, PLAY_MOTION)
    /** Tools that move MOZI across the floor or through a routine: refused while no picture leaves the phone. */
    val SIGHTED_TOOLS = setOf(EXECUTE_MOTION, PLAY_MOTION)
    val INTENTS = listOf("custom", "drive", "turn", "side_step")
    val GESTURES = listOf("raise_left_hand", "raise_right_hand", "raise_both_hands", "lower_hands", "wave", "wave_left", "nod",
        "shake_head", "bow", "cheer", "point_left", "point_right", "point_forward", "crouch", "stand")
    val MOTIONS = listOf("hiphop_dance", "jazz_dance", "popping_dance", "freestyle_dance", "waacking_dance", "tiktok", "shanshenbu",
        "tieshankao", "langzi_tiqiu", "gouxiong_duosuomao", "yaotouhuangnao")
    /** The video source robot mode starts with: the phone's rear camera looking at the robot. */
    const val VIDEO_SOURCE = "camera"

    fun isRobotTool(name: String): Boolean = name.startsWith("robot_")

    private fun string(description: String, values: List<String>? = null) = JSONObject().put("type", "string")
        .apply { values?.let { put("enum", JSONArray(it)) } }.put("description", description)
    private fun tool(name: String, mode: String, description: String, properties: JSONObject, required: List<String> = emptyList()) =
        JSONObject().put("type", "function").put("name", name).put("execution_mode", mode).put("read_only", false)
            .put("description", description)
            .put("parameters", JSONObject().put("type", "object").put("properties", properties)
                .apply { if(required.isNotEmpty()) put("required", JSONArray(required)) })

    /** Tool declarations for `session.update`, in the order of [TOOLS]. Parameters are the gateway's HTTP fields. */
    fun tools(): List<JSONObject> = listOf(
        tool(EXECUTE_MOTION, "async_effect",
            "Walk the MOZI robot. Every angle and distance is in MOZI's OWN body frame, not the phone picture. " +
                "There is no rangefinder and no automatic obstacle avoidance: intent=drive walks dead straight along MOZI's current heading and WILL hit anything in front of it. " +
                "When the camera shows an obstacle between MOZI and the goal, use intent=custom with one explicit multi-step detour in instruction " +
                "(for example '先向右转35度，然后往前走85厘米，再向左转35度'). Use drive only for a clear straight lane (negative distance_cm backs up). " +
                "Runs while you keep talking; the result arrives when MOZI has stopped and already carries its state.",
            JSONObject()
                .put("intent", string("custom for a multi-step sequence written in instruction; drive, turn or side_step for one single step.", INTENTS))
                .put("instruction", string("For custom (required, at most 256 characters): short relative steps with explicit angles and distances, " +
                    "e.g. '先向右转35度，然后往前走85厘米，再向左转35度' or '先后退25厘米，再向左转40度，然后往前走75厘米'."))
                .put("distance_cm", JSONObject().put("type", "number").put("description",
                    "For drive: centimetres, positive forward and negative backward, -120 to 120. For side_step: 5 to 40."))
                .put("angle_deg", JSONObject().put("type", "number").put("description",
                    "For turn: degrees from -180 to 180; negative turns to MOZI's own left, positive to MOZI's own right."))
                .put("direction", string("For side_step: the side MOZI steps to, in its own body frame.", listOf("left", "right")))
                .put("speed", JSONObject().put("type", "integer").put("description", "Walking speed percentage, 30 to 100. Default 70.")),
            listOf("intent")),
        tool(RECOVER, "async_effect",
            "Stand MOZI back up after a fall. The result arrives only once MOZI is really standing again and carries its state.", JSONObject()),
        tool(PLAY_MOTION, "async_effect",
            "Perform one of MOZI's full-body dance or action routines. Runs while you keep talking.",
            JSONObject().put("motion_name", string("The routine to perform.", MOTIONS))
                .put("loop", JSONObject().put("type", "boolean").put("description", "Repeat until $STOP is called. Default false.")),
            listOf("motion_name")),
        tool(GESTURE, "sync",
            "Perform an upper-body gesture or posture right away. Raised or pointing hands stay held until lower_hands or stand.",
            JSONObject().put("gesture", string("The gesture or posture.", GESTURES))
                .put("duration_s", JSONObject().put("type", "number").put("description", "Seconds for animated gestures such as wave, nod, bow or cheer. Default 2.6.")),
            listOf("gesture")),
        tool(STOP, "sync",
            "Stop MOZI at once: cancels walking and any routine. Call it the moment the user says stop.", JSONObject()))

    /** Appended to the base instructions in robot mode (see [MossWireProtocol.instructions]). */
    val INSTRUCTIONS: String =
        "\n\nRobot mode is on. You run on the user's phone and watch a small bipedal humanoid robot, MOZI, from the outside through the phone's rear camera; " +
        "you control it with the robot_* tools. The camera is your only sensor: there is no rangefinder, no map and no obstacle coordinates, so judge position, " +
        "facing, obstacles and distance from the live picture only (MOZI is about 32 cm tall and 20 cm wide; it walks about 10-15 cm per second).\n" +
        "Robot body frame (critical): every motion runs in MOZI's OWN body frame, never in phone-picture directions. " +
        "drive with a positive distance walks the way MOZI's chest and toes point; a negative distance walks backward. " +
        "turn with a negative angle rotates to MOZI's own left (counter-clockwise seen from above); a positive angle rotates to MOZI's own right. " +
        "side_step left or right is MOZI's own left or right. Look at which way MOZI's body faces in the picture before you choose left, right or forward.\n" +
        "Moving: before sending MOZI anywhere, trace the straight floor line from its feet along its facing direction. If something stands on that line, " +
        "never use intent=drive into it: detour with one robot_execute_motion intent=custom call. Prefer turn, drive, turn " +
        "(for example '先向右转35度，然后往前走85厘米，再向左转35度', or left first when the left lane is wider); keep side_step for small 15-25 cm adjustments. " +
        "If MOZI already stands right against an obstacle, back up first ('先后退25厘米，再向左转40度，然后往前走70厘米'). " +
        "Merge connected clear segments into ONE intent=custom call instead of many short stops, with explicit angles and distances.\n" +
        "After a result: a robot_execute_motion, robot_recover or robot_play_motion result means MOZI has completely stopped and already carries its state; " +
        "never ask for status again. Look at the newest camera picture at once. If the user's goal is not reached, call robot_execute_motion for the next segment " +
        "immediately. Never only say that you will continue, move or adjust: a sentence moves nothing, only the tool call does. " +
        "Announce arrival only when the picture clearly shows MOZI at the goal. Follow the result's next field.\n" +
        "Falls: if a result says fallen, or you see MOZI lying on the floor, say so in a few words and call robot_recover right away. " +
        "When it returns, check MOZI's new facing in the picture (standing up may turn it) and continue toward the goal with robot_execute_motion.\n" +
        "Stopping: when the user says stop, halt or don't move (停, 停下, 别动, 站住), call robot_stop at once, before saying anything; " +
        "robot_stop is only for the robot, taku_agent action=stop still ends this conversation. After a stop, move again only when the user asks.\n" +
        "Gestures and routines: robot_gesture for the upper body (wave, nod, bow, raise or lower hands, crouch, stand; let MOZI stand still for big gestures) " +
        "and robot_play_motion for full-body routines.\n" +
        "Honesty: report only what a tool result or the picture shows. If a result carries an error code such as ROBOT_UNREACHABLE, ROBOT_UNAUTHORIZED, " +
        "ROBOT_STOPPED or ROBOT_NOT_READY, tell the user plainly and do not pretend the robot moved. " +
        "Robot commands never go through taku_agent or taku_agent_submit, and phone tasks never go through robot_* tools."

    // --- Local voice emergency stop (port of cerebellum_planner._is_active_stop_command) ---

    private val ZH_ACTIVE_STOP = listOf("停下", "停止", "暂停", "停一下", "停一停", "停停", "马上停", "立刻停", "立即停", "赶紧停", "快停", "停住", "站住", "刹车",
        "别动", "不要动", "不许动", "不准动")
    /** A whole utterance that is just "stop": 停, 停啊, 停吧. */
    private val ZH_BARE_STOP = Regex("停(?:啊|呀|吧|了)?")
    /** Spoken to a moving robot, any plain "stop" counts; a wrong stop is the safe mistake. */
    private val EN_ACTIVE_STOP = Regex("\\b(?:stop|halt|freeze|brake|(?:don'?t|do\\s+not)\\s+move|hold\\s+still|stay\\s+still)\\b")
    private val EN_NEGATED_STOP = Regex("\\b(?:never|do\\s+not|don'?t|cannot|can'?t|won'?t)\\b.{0,14}\\b(?:stop|halt|freeze|brake)\\b")
    private val ZH_NEGATED_STOP = Regex("(?:别|不要|不用|不必|千万别|千万不要|不许|不准|不能)[\\u4e00-\\u9fff]{0,3}(?:停|刹车)|不停(?:地|的)")
    private val EDGE_PUNCTUATION = Regex("^[\\s\\p{P}]+|[\\s\\p{P}]+$")

    private fun normalize(text: String): String {
        var value = text.trim().lowercase()
        for(quote in listOf("’", "‘", "`", "＇", "ʼ")) value = value.replace(quote, "'")
        return value
    }

    /** The text forbids stopping ("don't stop", "不要停下"). */
    fun isNegatedStop(text: String): Boolean = normalize(text).let { it.isNotEmpty() && (EN_NEGATED_STOP.containsMatchIn(it) || ZH_NEGATED_STOP.containsMatchIn(it)) }

    /** What the user said is a command to stop now ("停", "停下", "别动", "stop", "halt"), and not its negation. */
    fun isActiveStopCommand(text: String): Boolean {
        val value = normalize(text)
        if(value.isEmpty() || isNegatedStop(value)) return false
        if(ZH_ACTIVE_STOP.any { it in value } || ZH_BARE_STOP.matches(EDGE_PUNCTUATION.replace(value, ""))) return true
        return EN_ACTIVE_STOP.containsMatchIn(value)
    }

    // --- A reply that talks about moving without calling the tool (port of moss_live.detect_unexecuted_*_intent) ---

    private val STALE_RUNNING = Regex("上一步还在走|这一步还没走完|还没走完|还在走着|等它走完|等它落地|等上一步(?:走完|完成)|" +
        "still\\s+moving|not\\s+finished\\s+yet|once\\s+it\\s+finishes|wait\\s+for\\s+it\\s+to\\s+finish", RegexOption.IGNORE_CASE)
    private val QUESTION = Regex("[?？]$|[吗呢]$|好吗|可以吗|需要我|要我|要不要|想让我|是否需要|should\\s+i|would\\s+you\\s+like\\s+me\\s+to|want\\s+me\\s+to", RegexOption.IGNORE_CASE)
    private val PAST_DONE = Regex("^已经|^刚刚|^刚才|刚走完|走完了|绕过来了|绕开.{0,8}了$|绕过.{0,8}了$|到了|到啦|到位了|站定了|站稳了|停好了|停下来了|" +
        "\\balready\\b|\\bfinished\\b|\\bcompleted\\b|\\barrived\\b|\\breached\\b", RegexOption.IGNORE_CASE)
    private val ZH_FUTURE_MOVE = Regex("(?:我|先|再|接着|继续|马上|现在|这就|下一步|下面|接下来|还得|需要|打算|准备)[^，,。！？!?;；\\n]{0,10}" +
        "(?:往前|向前|前进|直走|后退|退后|退一点|退开|往左|向左|往右|向右|绕过去|绕开|绕过|绕行|绕一下|绕一绕|绕出来|让开|" +
        "左转|右转|转一下|转过去|微调|挪过去|挪一小段|挪一段|挪两步|挪一下|走过去|走一段|走一小段|走两步|走一下|迈几步|靠过去|靠近|横移|侧移)")
    private val EN_FUTURE_MOVE = Regex("\\b(?:i'll|i\\s+will|let\\s+me|i'm\\s+going\\s+to|next\\s+i'll|now\\s+i'll|i\\s+am\\s+going\\s+to)\\b[^.!?\\n]{0,30}" +
        "\\b(?:move|walk|step|drive|turn|go\\s+around|detour|back\\s+up|advance|approach|shift|side\\s*step|continue|keep\\s+going)\\b", RegexOption.IGNORE_CASE)
    private val ZH_RECOVER = Regex("倒了|摔倒|侧躺|躺在地|趴在地|扶起来|扶它|把它扶|站起来|爬起来|起立恢复")
    private val EN_RECOVER = Regex("\\b(?:fallen|fell\\s+over|lying\\s+on\\s+the\\s+floor|recover|stand\\s+back\\s+up|pick\\s+it\\s+up)\\b", RegexOption.IGNORE_CASE)
    private val SENTENCE_END = Regex("[。！？!?;\\n]+")
    private val CLAUSE_END = Regex("[，,；;—–\\-]+")

    /**
     * The reply narrates more movement ("我继续往前走", "I'll walk forward") or believes the last step is
     * still running, although no tool was called. Null for an arrival report, an observation or a
     * question to the user.
     */
    fun unexecutedMotion(reply: String): String? {
        val raw = normalize(reply)
        if(raw.isEmpty()) return null
        if(STALE_RUNNING.containsMatchIn(raw)) return "stale_in_progress"
        for(sentence in sentences(raw)) {
            if(QUESTION.containsMatchIn(sentence)) continue
            for(clause in sentence.split(CLAUSE_END).map { it.trim() }.filter { it.isNotEmpty() }) {
                if(QUESTION.containsMatchIn(clause) || PAST_DONE.containsMatchIn(clause)) continue
                if(ZH_FUTURE_MOVE.containsMatchIn(clause) || EN_FUTURE_MOVE.containsMatchIn(clause)) return "move_narration"
            }
        }
        return null
    }

    /** The reply talks about the fall or about standing up, although `robot_recover` was not called. */
    fun unexecutedRecovery(reply: String): String? {
        val raw = normalize(reply)
        for(sentence in sentences(raw)) {
            if(QUESTION.containsMatchIn(sentence)) continue
            if(ZH_RECOVER.containsMatchIn(sentence) || EN_RECOVER.containsMatchIn(sentence)) return "recover_narration"
        }
        return null
    }

    /** A sentence keeps its closing question mark, so a question is still recognised as one. */
    private fun sentences(text: String): List<String> {
        val out = ArrayList<String>()
        var start = 0
        for(match in SENTENCE_END.findAll(text)) {
            val question = match.value.any { it == '?' || it == '？' }
            text.substring(start, match.range.first).trim().takeIf { it.isNotEmpty() }?.let { out.add(if(question) "$it?" else it) }
            start = match.range.last + 1
        }
        text.substring(start).trim().takeIf { it.isNotEmpty() }?.let(out::add)
        return out
    }

    // --- Tool results ---

    /** What the model should do after a result; [Move] and [Recover] expect another tool call. */
    enum class Follow { None, Move, Recover }

    /** A tool's answer for the model: [output] is the `function_call_output`, [follow] arms the stall guard. */
    class Result(val output: JSONObject, val follow: Follow = Follow.None)

    private val STATE_KEYS = listOf("mozi_mode", "is_moving", "fallen", "active_motion", "active_gesture", "vision_only", "nav_status")
    private val OK_OUTCOMES = setOf("arrived", "idle", "recovered", "finished")
    private val STOP_OUTCOMES = setOf("stopped", "superseded_by_stop", "watchdog_stopped")

    /** The state fields the model can use; counters and anything not listed stay on the phone. */
    fun state(state: JSONObject?): JSONObject? = state?.let { source -> JSONObject().apply { for(key in STATE_KEYS) if(source.has(key)) put(key, source.get(key)) } }

    fun fallen(state: JSONObject?): Boolean = state != null && (state.optBoolean("fallen") || state.optString("mozi_mode") == "FALLEN")

    /** The phone error code for a finished task's `outcome`, or "" when it has none. */
    fun outcomeCode(outcome: String): String = when(outcome) {
        in STOP_OUTCOMES -> RobotCodes.STOPPED
        "fallen", "estop", "disarm" -> RobotCodes.NOT_READY
        else -> ""
    }

    private const val LOOK = "MOZI has completely stopped and is standing still. Do not ask for status. Look at the newest camera picture now: where MOZI stands and which way " +
        "it faces relative to obstacles and the goal (turn negative = MOZI's own left, positive = its own right, drive positive = its forward). "
    const val NEXT_MOVE = LOOK + "If the user's goal is not reached, call $EXECUTE_MOTION for the next segment right now; do not just say you will continue. " +
        "If it is reached, tell the user in one short sentence."
    const val NEXT_RECOVER = "MOZI fell over. Do not ask for status: call $RECOVER right now to stand it back up."
    const val NEXT_RECOVERED = "MOZI is standing again; standing up may have changed its facing. Look at the newest camera picture and, if the user's goal is not reached, " +
        "call $EXECUTE_MOTION right now."
    const val NEXT_STOPPED = "MOZI was stopped. Tell the user briefly and do not move it again until the user asks."

    /** The answer for a finished gateway task of [tool]; [task] is the gateway's `Task` object. */
    fun taskResult(tool: String, task: JSONObject): Result {
        val outcome = task.optString("outcome")
        val state = task.optJSONObject("state")
        val ok = task.optBoolean("ok") && outcome in OK_OUTCOMES
        val fell = outcome == "fallen" || fallen(state)
        val out = JSONObject().put("ok", ok && !fell).put("tool", tool).put("outcome", outcome).put("motion_finished", true)
        for(key in listOf("steps_completed", "steps_total", "plan_summary")) if(task.has(key) && !task.isNull(key)) out.put(key, task.get(key))
        state(state)?.let { out.put("state", it) }
        val code = if(fell) RobotCodes.NOT_READY else outcomeCode(outcome)
        if(code.isNotEmpty()) out.put("code", code)
        val (next, follow) = when {
            fell -> NEXT_RECOVER to Follow.Recover
            outcome == "recovered" -> NEXT_RECOVERED to Follow.Move
            ok && tool == EXECUTE_MOTION -> NEXT_MOVE to Follow.Move
            ok -> "Done. Tell the user in one short sentence." to Follow.None
            outcome in STOP_OUTCOMES -> NEXT_STOPPED to Follow.None
            outcome == "blocked" -> (LOOK + "The path was blocked: plan a detour and call $EXECUTE_MOTION with intent=custom, or tell the user if there is no way round.") to Follow.Move
            outcome == "recover_failed" -> "MOZI could not stand up. Tell the user; call $RECOVER again only if they ask." to Follow.None
            outcome == "estop" || outcome == "disarm" -> "MOZI's motors are switched off ($outcome). Tell the user it has to be re-enabled at the robot." to Follow.None
            outcome == "noop" -> "Nothing was executed. If the user's goal still needs movement, call $EXECUTE_MOTION with explicit angles and distances." to Follow.None
            else -> "The motion did not complete ($outcome). Tell the user what happened; do not claim MOZI arrived." to Follow.None
        }
        return Result(out.put("next", next), follow)
    }

    /** The answer for a call that failed before or without a task outcome. [error] is the gateway's own code, never the token. */
    fun failure(tool: String, code: String, error: String = "", state: JSONObject? = null): Result {
        val out = JSONObject().put("ok", false).put("tool", tool).put("code", code)
        if(error.isNotEmpty()) out.put("error", error.take(120))
        state(state)?.let { out.put("state", it) }
        val fell = fallen(state) || error == "robot_not_ready:fallen"
        val next = when {
            code == RobotCodes.NOT_READY && fell && tool != RECOVER -> NEXT_RECOVER
            code == RobotCodes.NOT_READY -> "MOZI is not ready to move${if(error.isNotEmpty()) " ($error)" else ""}. Tell the user; do not claim it moved."
            code == RobotCodes.STOPPED -> NEXT_STOPPED
            code == RobotCodes.UNREACHABLE -> "The robot cannot be reached from the phone. Tell the user; do not retry until they ask."
            code == RobotCodes.UNAUTHORIZED -> "The robot refused the phone's pairing token. Tell the user to check the robot token in Taku Audio settings."
            code == "CAMERA_UNAVAILABLE" -> "The phone is not sending a picture${if(error == "device_locked") " because it is locked" else ""}, so MOZI must not move. " +
                "Tell the user to unlock the phone and turn the camera on in Live Talk."
            code == RobotCodes.DISABLED || code == RobotCodes.NOT_CONFIGURED -> "Robot control is not set up on this phone. Tell the user to turn it on in Taku Audio settings."
            else -> "The robot rejected this command${if(error.isNotEmpty()) " ($error)" else ""}. Correct the arguments and call again, or tell the user."
        }
        return Result(out.put("next", next), if(next == NEXT_RECOVER) Follow.Recover else Follow.None)
    }

    /** The answer for `robot_stop` and `robot_gesture`, which finish inside one request. */
    fun done(tool: String, state: JSONObject?, extra: JSONObject? = null): Result {
        val out = JSONObject().put("ok", true).put("tool", tool)
        extra?.let { for(key in it.keys()) out.put(key, it.get(key)) }
        state(state)?.let { out.put("state", it) }
        return Result(out.put("next", if(tool == STOP) NEXT_STOPPED else "Done."))
    }

    // --- Stall guard prompts (sent as commentary; MOSS-Live has no text input) ---

    const val NUDGE_MOVE = "Robot control note, not said by the user: MOZI has stopped and is standing still, and you did not call a tool. " +
        "Look at the newest camera picture. If the user's goal is not reached, call $EXECUTE_MOTION now instead of talking; if it is reached, say so in one short sentence."
    const val NUDGE_RECOVER = "Robot control note, not said by the user: MOZI is still lying on the floor. Call $RECOVER now to stand it back up; do not just talk about it."
}
