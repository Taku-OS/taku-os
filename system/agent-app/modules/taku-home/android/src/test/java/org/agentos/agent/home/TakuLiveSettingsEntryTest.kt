package org.agentos.agent.home

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** Dashboard registration belongs on the launcher alias. The panel must stay private. */
class TakuLiveSettingsEntryTest {
  private fun Element.elements(tag: String): List<Element> {
    val nodes = getElementsByTagName(tag)
    return List(nodes.length) { nodes.item(it) as Element }
  }

  @Test fun settingsAndLauncherOpenTheSamePrivatePanel() {
    val app = DocumentBuilderFactory.newInstance().newDocumentBuilder()
      .parse(File("src/main/AndroidManifest.xml")).documentElement.elements("application").single()
    val panel = "org.agentos.live.TakuLivePanelActivity"
    assertEquals("false", app.elements("activity").single {
      it.getAttribute("android:name") == panel
    }.getAttribute("android:exported"))
    val entry = app.elements("activity-alias").single { it.getAttribute("android:targetActivity") == panel }
    assertEquals("@bool/taku_live_supported", entry.getAttribute("android:enabled"))
    val filters = entry.elements("intent-filter")
    assertTrue(filters.any { filter ->
      filter.elements("action").any { it.getAttribute("android:name") == "android.intent.action.MAIN" } &&
        filter.elements("category").any { it.getAttribute("android:name") == "android.intent.category.LAUNCHER" }
    })
    assertTrue(filters.any { filter ->
      filter.elements("action").any { it.getAttribute("android:name") == "com.android.settings.action.IA_SETTINGS" }
    })
    val metadata = entry.elements("meta-data").associateBy { it.getAttribute("android:name") }
    assertEquals("com.android.settings.category.ia.homepage", metadata.getValue("com.android.settings.category").getAttribute("android:value"))
    assertTrue(metadata.getValue("com.android.settings.summary").getAttribute("android:resource").startsWith("@string/"))
  }
}
