package org.agentos.agent.home.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.os.SystemClock
import android.text.InputType
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.yield

/**
 * Types into the focused field through the accessibility input connection, next to the user's own keyboard. Nothing
 * here reads what a field contains, and a password field gets nothing. Main thread. [started] hears that another field
 * of an app takes the input, and [ended] that none has it any more.
 */
@RequiresApi(33)
internal class ScreenKeyboard(service: AccessibilityService, private val started: (pkg: String?) -> Unit, private val ended: () -> Unit) : InputMethod(service) {
  /** What tells one field from another when an app only says that its input starts over. */
  private var known: List<Any?>? = null

  override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
    super.onStartInput(attribute, restarting)
    // Android also says that input starts where nothing takes any: no field to type into, nor the one a tap is for.
    if (currentInputConnection == null) return
    val field = listOf(attribute.packageName, attribute.fieldId, attribute.inputType)
    if (restarting && field == known) return
    known = field
    started(attribute.packageName)
  }

  override fun onFinishInput() {
    super.onFinishInput()
    known = null
    ended()
  }

  /** Waits for the field that a tap opens, whose input starts a moment later: as long as [coming] says that it may. */
  suspend fun awaitField(coming: () -> Boolean) {
    val from = SystemClock.elapsedRealtime()
    while ((coming() || !currentInputStarted || currentInputConnection == null) && SystemClock.elapsedRealtime() - from <= FOCUS_MS) delay(50)
  }

  /**
   * Returns why [move] was not done, or not to its end, or null. [barred] is asked again right before anything reaches
   * the field: a long text goes to some fields in many steps.
   */
  suspend fun perform(move: LiveScreenMove.Keyboard, barred: () -> String?): String? {
    barred()?.let { return it }
    val field = currentInputEditorInfo?.takeIf { currentInputStarted } ?: return LiveScreenGuard.NO_FIELD
    val connection = currentInputConnection ?: return LiveScreenGuard.NO_FIELD
    if (isPassword(field.inputType)) return LiveScreenGuard.CREDENTIALS
    when (move) {
      is LiveScreenMove.Type ->
        // Terminals and games only understand keys, and Android turns no more than one character at a time into them.
        if (field.inputType == InputType.TYPE_NULL) return typeEach(move.text, barred) { currentInputConnection?.commitText(it, 1, null) }
        else connection.commitText(move.text, 1, null)
      is LiveScreenMove.Edit -> when (move.name) {
        "select_all" -> connection.performContextMenuAction(android.R.id.selectAll)
        "copy" -> connection.performContextMenuAction(android.R.id.copy)
        "cut" -> connection.performContextMenuAction(android.R.id.cut)
        "paste" -> connection.performContextMenuAction(android.R.id.paste)
        // Web pages only know these as keys.
        "undo" -> press(connection, KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON)
        "redo" -> press(connection, KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON)
      }
      is LiveScreenMove.Key -> {
        val submit = if (move.name == "enter" && !move.ctrl && !move.shift) enterAction(field.imeOptions) else null
        if (submit != null) connection.performEditorAction(submit)
        else press(connection, keyCode(move.name), (if (move.ctrl) KeyEvent.META_CTRL_ON else 0) or (if (move.shift) KeyEvent.META_SHIFT_ON else 0))
      }
    }
    return null
  }

  private fun press(connection: AccessibilityInputConnection, code: Int, meta: Int) {
    val now = SystemClock.uptimeMillis()
    fun send(action: Int, key: Int, state: Int) = connection.sendKeyEvent(KeyEvent(now, now, action, key, 0, KeyEvent.normalizeMetaState(state),
      KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE))
    // Android text fields extend a selection only while they have seen Shift itself go down.
    val held = MODIFIER_KEYS.filterKeys { meta and it != 0 }.values
    for (key in held) send(KeyEvent.ACTION_DOWN, key, meta)
    send(KeyEvent.ACTION_DOWN, code, meta)
    send(KeyEvent.ACTION_UP, code, meta)
    for (key in held) send(KeyEvent.ACTION_UP, key, 0)
  }

  companion object {
    /** Opening a search page can take this long before its field has the focus. */
    private const val FOCUS_MS = 2_500L
    private val MODIFIER_KEYS = mapOf(KeyEvent.META_SHIFT_ON to KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.META_CTRL_ON to KeyEvent.KEYCODE_CTRL_LEFT)
    private val NAMED_KEYS = mapOf("enter" to KeyEvent.KEYCODE_ENTER, "backspace" to KeyEvent.KEYCODE_DEL, "forward_delete" to KeyEvent.KEYCODE_FORWARD_DEL,
      "tab" to KeyEvent.KEYCODE_TAB, "up" to KeyEvent.KEYCODE_DPAD_UP, "down" to KeyEvent.KEYCODE_DPAD_DOWN, "left" to KeyEvent.KEYCODE_DPAD_LEFT,
      "right" to KeyEvent.KEYCODE_DPAD_RIGHT, "home" to KeyEvent.KEYCODE_MOVE_HOME, "end" to KeyEvent.KEYCODE_MOVE_END)

    /** [name] is one [LiveScreenMove.parse] accepts: a named key, or a letter or digit. */
    fun keyCode(name: String): Int = NAMED_KEYS[name]
      ?: if (name[0].isDigit()) KeyEvent.KEYCODE_0 + (name[0] - '0') else KeyEvent.KEYCODE_A + (name[0] - 'a')

    /**
     * Commits [text] one character at a time, each only while nothing is [barred]. In between it lets the thread go, so
     * that the user's hand, another field or a withdrawal is heard of in the middle of the text.
     */
    suspend fun typeEach(text: String, barred: () -> String?, commit: (String) -> Unit): String? {
      for (character in text.codePoints().toArray()) {
        yield()
        barred()?.let { return it }
        commit(String(Character.toChars(character)))
      }
      return null
    }

    fun isPassword(inputType: Int): Boolean {
      val variation = inputType and InputType.TYPE_MASK_VARIATION
      return when (inputType and InputType.TYPE_MASK_CLASS) {
        InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
          variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        else -> false
      }
    }

    /** What Enter means on the on-screen keyboard: the field's own action, or null for the plain key. */
    fun enterAction(imeOptions: Int): Int? {
      if (imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0) return null
      return (imeOptions and EditorInfo.IME_MASK_ACTION)
        .takeUnless { it == EditorInfo.IME_ACTION_UNSPECIFIED || it == EditorInfo.IME_ACTION_NONE }
    }
  }
}
