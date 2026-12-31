package org.agentos.agent.shared.panels

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class PanelConversationTest {
  private class Panels : ContentProvider() {
    var answer: String? = null
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?) = Bundle().apply { putString("result", answer) }
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(uri: Uri) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = 0
  }

  private val panels = Panels()
  @Before fun register() = ShadowContentResolver.registerProviderInternal("org.agentos.assistant.open-access", panels)

  private fun resolve(answer: String?): PanelTarget {
    panels.answer = answer
    return PanelConversation.resolve(RuntimeEnvironment.getApplication().contentResolver, "p", "launch")
  }
  private fun refusal(answer: String?) = assertThrows(PanelTargetException::class.java) { resolve(answer) }.code

  @Test fun opensTheThreadThePanelCameFrom() {
    val target = resolve("""{"ok":true,"result":{"panel":{"panelId":"p","originThreadId":"t","sourceVersion":4},"capabilities":{"canContinue":true}}}""")
    val intent = PanelConversation.intent("org.agentos.agent", target)
    assertEquals("org.agentos.agent.MainActivity", intent.component?.className)
    assertEquals(mapOf("threadId" to "t", "panelId" to "p", "sourceVersion" to "4", "originThreadId" to "t", "panelLaunchId" to "launch"),
      intent.extras!!.keySet().associateWith(intent::getStringExtra))
  }

  @Test fun aPanelThatCannotContinueSaysWhy() {
    val panel = """"panel":{"panelId":"p","originThreadId":"t","sourceVersion":4}"""
    assertEquals("THREAD_ARCHIVED", refusal("""{"ok":true,"result":{$panel,"capabilities":{"canContinue":false},"sourceState":{"code":"THREAD_ARCHIVED"}}}"""))
    assertEquals("SOURCE_THREAD_NOT_FOUND", refusal("""{"ok":true,"result":{$panel,"capabilities":{"canContinue":false}}}"""))
    assertEquals("PERMISSION_DENIED", refusal("""{"ok":false,"code":"PERMISSION_DENIED"}"""))
    assertEquals("PANEL_NOT_FOUND", refusal("not json"))
    assertEquals("PANEL_NOT_FOUND", refusal(null))
  }
}
