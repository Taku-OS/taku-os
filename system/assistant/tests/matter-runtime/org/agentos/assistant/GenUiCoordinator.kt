package org.agentos.assistant

import android.content.Context
import org.json.JSONObject

/** Stands in for the coordinator: the panels of this test are matters, and none has an NSH project to read. */
class GenUiCoordinator private constructor() {
    class Caller private constructor(val uid: Int) {
        companion object {
            fun owner(uid: Int) = Caller(uid)
        }
    }

    fun call(method: String, input: JSONObject, caller: Caller): JSONObject = throw AssertionError("$method of ${caller.uid}: $input")

    companion object {
        fun get(context: Context): GenUiCoordinator = GenUiCoordinator()
    }
}
