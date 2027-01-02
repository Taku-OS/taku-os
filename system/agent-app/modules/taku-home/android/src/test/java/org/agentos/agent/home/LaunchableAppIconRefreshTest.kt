package org.agentos.agent.home

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.agentos.agent.home.apps.LaunchableApp
import org.agentos.agent.home.apps.PackageIconVersions
import org.agentos.agent.home.apps.iconCacheKey
import org.junit.Assert.*
import org.junit.Test

/**
 * Issue #410: an in-place update that only changes an app's icon must still change its
 * [LaunchableApp] entry, or the apps StateFlow does not emit and Home keeps the old icon.
 * The signal is the per-package [PackageIconVersions] counter bumped from
 * `LauncherApps.Callback`, not a PackageManager lookup in refresh.
 */
class LaunchableAppIconRefreshTest {
  private fun app(pkg: String = "example.social", iconVersion: Int) = LaunchableApp(
    "$pkg/.Main", pkg, "Social", false, false, -1,
    iconVersion = iconVersion,
  )

  @Test fun iconVersionOnlyChangeMakesEntryUnequalAndFlowEmit() = runBlocking {
    assertNotEquals(app(iconVersion = 0), app(iconVersion = 1))
    val flow = MutableStateFlow(listOf(app(iconVersion = 0)))
    val seen = mutableListOf<List<LaunchableApp>>()
    val job = launch { flow.collect { seen.add(it) } }
    yield()
    // A refresh with no package change rebuilds an equal list and must not emit again.
    flow.value = listOf(app(iconVersion = 0))
    yield()
    assertEquals(1, seen.size)
    // The icon-only update bumps the counter, so the new list emits.
    flow.value = listOf(app(iconVersion = 1))
    yield()
    job.cancel()
    assertEquals(2, seen.size)
    assertEquals(1, seen.last().single().iconVersion)
  }

  @Test fun iconCacheKeyChangesOnlyWhenVersionBumps() {
    val before = iconCacheKey("example.social/.Main", 180, app(iconVersion = 0))
    // No bump: the key is stable, so the cached bitmap is reused.
    assertEquals(before, iconCacheKey("example.social/.Main", 180, app(iconVersion = 0)))
    // Bump: a new key, so the pre-update bitmap is never served again.
    assertNotEquals(before, iconCacheKey("example.social/.Main", 180, app(iconVersion = 1)))
    assertNotEquals(before, iconCacheKey("example.social/.Main", 76, app(iconVersion = 0)))
    // No entry yet counts as version 0; once the package bumps, its key moves on.
    assertEquals(before, iconCacheKey("example.social/.Main", 180, null))
    assertNotEquals(iconCacheKey("example.social/.Main", 180, null),
      iconCacheKey("example.social/.Main", 180, app(iconVersion = 1)))
  }

  @Test fun bumpAffectsOnlyThatPackage() {
    // The onPackageChanged / onPackageAdded path: one package bumps, the rest keep
    // their version, entry equality and cached icons.
    val versions = PackageIconVersions()
    assertEquals(0, versions.version("example.social"))
    assertEquals(0, versions.version("example.other"))
    versions.bump("example.social")
    assertEquals(1, versions.version("example.social"))
    assertEquals(0, versions.version("example.other"))
    // A second update bumps again, so consecutive icon changes each invalidate.
    versions.bump("example.social")
    assertEquals(2, versions.version("example.social"))
    val updated = app(iconVersion = versions.version("example.social"))
    val untouched = app("example.other", versions.version("example.other"))
    assertNotEquals(app(iconVersion = 0), updated)
    assertEquals(app("example.other", 0), untouched)
  }

  @Test fun bumpArrayCoversPackagesAvailable() {
    // The onPackagesAvailable path (reinstalls): every listed package bumps once,
    // unlisted packages are untouched.
    val versions = PackageIconVersions()
    versions.bump(arrayOf("example.social", "example.other"))
    assertEquals(1, versions.version("example.social"))
    assertEquals(1, versions.version("example.other"))
    assertEquals(0, versions.version("example.third"))
    versions.bump(emptyArray())
    assertEquals(1, versions.version("example.social"))
  }

  @Test fun snapshotIsUnaffectedByLaterBumps() {
    // refresh() snapshots before getActivityList: an update landing mid-refresh
    // must not pair the pre-update activity info with the new version.
    val versions = PackageIconVersions()
    versions.bump("example.social")
    val snapshot = versions.snapshot()
    versions.bump("example.social")
    versions.bump("example.other")
    assertEquals(1, snapshot["example.social"])
    assertEquals(null, snapshot["example.other"])
    assertEquals(2, versions.version("example.social"))
  }

  @Test fun iconVersionDefaultsToZeroWhenNotSupplied() {
    val app = LaunchableApp("example.social/.Main", "example.social", "Social", false, false, -1)
    assertEquals(0, app.iconVersion)
  }
}
