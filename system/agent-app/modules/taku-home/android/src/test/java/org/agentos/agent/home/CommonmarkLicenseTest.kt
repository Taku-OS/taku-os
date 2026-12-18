package org.agentos.agent.home

import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.assertArrayEquals
import org.junit.Test

/** Taku Agent, Memory and the task broker ship commonmark-java's own license, unchanged, as their only copy of it. */
class CommonmarkLicenseTest {
  private fun above(path: String): File = generateSequence(File("").absoluteFile) { it.parentFile }
    .map { File(it, path) }.firstOrNull { it.isFile } ?: error("$path not found")

  @Test fun everyCopyIsTheParserJarsLicense() {
    val jar = System.getProperty("java.class.path").split(File.pathSeparator).map(::File)
      .single { it.name == "commonmark-0.30.1.jar" }
    val original = ZipFile(jar).use { it.getInputStream(it.getEntry("META-INF/LICENSE.txt")).readBytes() }
    assertArrayEquals(original, above("system/memory/assets/licenses/commonmark.txt").readBytes())
    assertArrayEquals(original, above("system/agent-app/modules/taku-home/android/src/main/assets/licenses/commonmark.txt").readBytes())
    assertArrayEquals(original, above("system/assistant/assets/licenses/commonmark.txt").readBytes())
  }
}
