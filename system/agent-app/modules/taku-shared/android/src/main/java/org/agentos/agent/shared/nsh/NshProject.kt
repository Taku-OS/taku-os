package org.agentos.agent.shared.nsh

import org.json.JSONObject

/** The compiled NSH project one presentation shows (`taku.nsh-genui/1`). */
data class NshProject(
  val presentationRef: String,
  val artifactKey: String,
  val projectId: String,
  val projectRevision: Long,
  /** The project's own data, as JSON text so an unchanged update compares equal. */
  val paramsJson: String = "{}",
  /** The build that made the bundle. Empty on a reference from before builds were named, which can be shown but not settled. */
  val buildId: String = "",
  /**
   * Which publication of the presentation this is, where Home tells them apart. Publishing again can
   * keep the compiled project and change only [paramsJson], which a card may read just once.
   */
  val publication: String = "",
  /** What the build was designed for, on a Home card whose body the Agent designs. */
  val design: String = "",
) {
  /** This build as this publication, whatever data it is shown with: what a mount succeeds or fails for. */
  internal val attemptKey: String get() = "$presentationRef|${buildId.ifEmpty { artifactKey }}|$publication"

  internal fun toJson(): JSONObject = JSONObject().put("presentationRef", presentationRef).put("projectId", projectId)
    .put("projectRevision", projectRevision).put("artifactKey", artifactKey).put("buildId", buildId).put("publication", publication).put("design", design)

  companion object {
    /** Null unless [raw] names a compiled project completely. */
    fun parse(raw: JSONObject?): NshProject? {
      if (raw == null) return null
      val project = NshProject(
        presentationRef = raw.optString("presentationRef").trim(),
        artifactKey = raw.optString("artifactKey").trim(),
        projectId = raw.optString("projectId").trim(),
        projectRevision = raw.optLong("projectRevision", 0L),
        paramsJson = (raw.optJSONObject("params") ?: JSONObject()).toString(),
        buildId = raw.optString("buildId").trim(),
        publication = raw.optString("publication").trim(),
        design = raw.optString("design").trim(),
      )
      return project.takeIf {
        it.presentationRef.isNotEmpty() && it.artifactKey.isNotEmpty() && it.projectId.isNotEmpty() && it.projectRevision > 0
      }
    }
  }
}

/** Where a project is shown; [wire] is its `host.params.surface`. */
enum class NshSurface(val wire: String) {
  CHAT("chat"), PANELS("panels"), FEED("feed"), INLINE("inline");

  companion object {
    fun of(wire: String): NshSurface = entries.firstOrNull { it.wire == wire } ?: INLINE
  }
}
