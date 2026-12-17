package org.agentos.agent.bridge

import android.content.pm.ApplicationInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebAppLaunchTest {
  private val name = "notes-1"
  private val revision = "3a".repeat(32)
  private val system = WebAppLaunch.Host("org.agentos.webpreview", ApplicationInfo.FLAG_SYSTEM)

  @Test fun rejectsInvalidIdentitiesBeforeResolution() {
    fun invalid(project: String, version: String) {
      assertFalse(WebAppLaunch.accepts(project, version, { throw AssertionError() }, { throw AssertionError() }))
    }
    for (project in listOf("", "A", "../notes", "01", "a_1", "a".repeat(49), "a\n")) invalid(project, revision)
    for (version in listOf("", revision.uppercase(), revision.dropLast(1), revision + "0", revision + "\n")) invalid(name, version)
  }

  @Test fun onlyTheSystemHostCanConfirmThisVersion() {
    for (host in listOf(null, system.copy(flags = 0), system.copy(packageName = "org.agentos.other"))) {
      assertFalse(WebAppLaunch.accepts(name, revision, { host }, { throw AssertionError() }))
    }
    assertFalse(WebAppLaunch.accepts(name, revision, { throw SecurityException() }, { true }))
    assertFalse(WebAppLaunch.accepts(name, revision, { system }, { throw SecurityException() }))
    assertFalse(WebAppLaunch.accepts(name, revision, { system }, { false }))
    assertTrue(WebAppLaunch.accepts(name, revision, { system }, { true }))
  }
}
