package org.agentos.assistant

import android.content.SharedPreferences
import java.io.IOException
import java.util.function.BooleanSupplier

/**
 * Which task a conversation shows: `task-<thread>` in agent-settings, written by every task
 * publisher. Closing a failed task's card is kept beside it under that task's ID, never by
 * clearing the pointer, so a task published while the close is on its way stays shown: the
 * publishers need no shared lock with the close.
 */
internal object TaskPointers {
    @JvmStatic
    fun shown(prefs: SharedPreferences, thread: String): String {
        val id = prefs.getString("task-$thread", "") ?: ""
        return if (id.isNotEmpty() && id == prefs.getString("dismissed-task-$thread", null)) "" else id
    }

    /**
     * Closes [taskId]'s card when [thread] shows it and [closable] (the task's own record) agrees.
     * @throws IOException TASK_FAILURE_CHANGED when it is not the shown task or may not be closed
     */
    @JvmStatic
    fun dismiss(prefs: SharedPreferences, thread: String, taskId: String, closable: BooleanSupplier) {
        if (taskId.isEmpty() || shown(prefs, thread) != taskId || !closable.asBoolean) throw IOException("TASK_FAILURE_CHANGED")
        if (!prefs.edit().putString("dismissed-task-$thread", taskId).commit()) throw IOException("SAVE_FAILED")
    }
}
