package org.agentos.agent.home.feed

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.json.JSONArray
import org.json.JSONObject

/** Thrown for any contract violation; [code] is returned verbatim to Agent callers. */
class FeedException(val code: String, message: String) : Exception(message)

enum class CardSpan { FULL, HALF }
/** card: glass Surface/900, radius 24, padding 12; control: Surface/600 track; media: no glass, no padding (the body draws a photo). */
enum class CardSurface { CARD, CONTROL, MEDIA }

sealed interface PinIcon {
  data class Image(val src: String, val circle: Boolean) : PinIcon
  data class Pixel(val glyph: String) : PinIcon
}

data class PinTrailing(val icon: String, val actionId: String)

data class Pin(
  val label: String,
  val detail: String?,
  val value: String?,
  val icon: PinIcon,
  val trailing: PinTrailing?,
)

sealed interface Intent {
  data class AskTaku(val prompt: String) : Intent
  data class OpenApp(val packageName: String, val uri: String?) : Intent
  data class OpenUrl(val url: String) : Intent
  /** Opens WhatsApp's share UI for the user to choose a recipient and confirm. */
  data class ShareText(val packageName: String, val text: String) : Intent {
    init {
      if (packageName != PACKAGE) FeedCard.fail("INVALID_CARD", "share-text package must be $PACKAGE")
      if (text.isBlank() || text.length > MAX_TEXT) {
        FeedCard.fail("INVALID_CARD", "share-text text must contain 1 to $MAX_TEXT characters and cannot be blank")
      }
    }

    companion object {
      const val PACKAGE = "com.whatsapp"
      const val MAX_TEXT = 16_000
    }
  }
  /**
   * The user's reply to one email thread, from an automatic reminders card (`rec.connector.…`): it
   * opens Taku's reply sheet with [text] (the suggested reply) to edit, and sends only when the
   * user taps Send there. The system assistant takes the thread and the recipient from the card.
   */
  data class ReplyEmail(val app: String, val threadId: String, val to: String, val subject: String, val text: String) : Intent {
    init {
      if (app !in APPS) FeedCard.fail("INVALID_CARD", "reply-email app must be one of $APPS")
      if (!threadId.matches(THREAD)) FeedCard.fail("INVALID_CARD", "reply-email threadId must be the app's thread ID")
      if (!to.matches(EMAIL) || to.length > 254) FeedCard.fail("INVALID_CARD", "reply-email to must be an email address")
      if (subject.isBlank() || subject.length > 200) FeedCard.fail("INVALID_CARD", "reply-email subject must contain 1 to 200 characters")
      if (text.isBlank() || text.length > MAX_TEXT) FeedCard.fail("INVALID_CARD", "reply-email text must contain 1 to $MAX_TEXT characters")
    }

    companion object {
      const val TYPE = "reply-email"
      const val MAX_TEXT = 4000
      val APPS = setOf("gmail")
      private val THREAD = Regex("[A-Za-z0-9_-]{1,128}")
      val EMAIL = Regex("[^\\s@<>\",;]+@[^\\s@<>\",;]+\\.[^\\s@<>\",;]+")
    }
  }
  data object ConfirmDiningShare : Intent {
    const val ID = "confirm-dining-share"
  }
  data object Dismiss : Intent
  data object None : Intent
}

data class CardAction(val id: String, val label: String, val intent: Intent)

/**
 * One feed card (`taku.feed-card/1`, see CONTRACT.md). The validated fields drive the
 * native shell and the body; [json] is the canonical form handed to Agents.
 */
data class FeedCard(
  val id: String,
  val sourceId: String,
  val app: String,
  val packageName: String?,
  val span: CardSpan,
  val surface: CardSurface,
  val rank: Double,
  val createdAt: Long,
  val expiresAt: Long?,
  val pinnedByDefault: Boolean,
  val summary: String,
  val pin: Pin,
  val actions: Map<String, CardAction>,
  val json: JSONObject,
) {
  /**
   * A reminder's TSX and pin can both contain arbitrary wall-clock text. Until a new publication
   * arrives, show the actual local start and qualify the original summary with its source zone.
   * Project a copy only: changing back must restore the original project and placement.
   */
  internal fun forDeviceZone(zone: ZoneId): FeedCard {
    if (!id.startsWith("rec.connector.google-calendar.")) return this
    val from = json.optString("displayTimeZone")
    if (from.isBlank() || from == zone.id) return this
    val start = json.optLong("eventStartMillis").takeIf { it in 1..253402300799999L }
    val local = start?.let { Instant.ofEpochMilli(it).atZone(zone).format(DateTimeFormatter.ofPattern("MMM d HH:mm")) }
    val text = listOfNotNull(local?.let { "$it · ${zone.id}" }, "[$from] $summary").joinToString("\n")
    val display = JSONObject(json.toString())
      .put("summary", text)
      .put("ui", JSONObject().put("catalog", NSH_CATALOG).put("body", SUMMARY_BODY))
      .put("layout", JSONObject().put("span", "full").put("surface", "card"))
    display.getJSONObject("pin").apply {
      put("label", app.take(24))
      put("detail", local ?: from.take(32))
      remove("value")
    }
    return copy(summary = text, span = CardSpan.FULL, surface = CardSurface.CARD,
      pin = pin.copy(label = app.take(24), detail = local ?: from.take(32), value = null), json = display)
  }

  fun expired(now: Long) = expiresAt != null && expiresAt <= now

  /**
   * Which publication this is. Home names every one of a card, whoever publishes it, and never uses a name
   * twice; two of them are the same or not, and say nothing about their order.
   */
  val publication: String? get() = json.optString("publication").ifEmpty { null }

  /**
   * The publication this one was published in place of, "" for none; null when its publisher named none. With
   * the build it tells a publisher whose answer got lost that this is what it sent, and not the same build
   * published by somebody else since.
   */
  val inPlaceOf: String? get() = json.opt("inPlaceOf") as? String

  /** The publisher's own number for this publication, where it has one (automatic reminders). */
  val revision: Long? get() = (json.opt("revision") as? Number)?.toLong()

  /**
   * The publisher's own data on the card, which the body also receives: `ui.project.params.state`, or
   * `ui.params.state` on a card whose body the Agent designs. Cards stored before bodies were NSH
   * projects, and publishers that never moved it, have `ui.state`.
   */
  val state: JSONObject
    get() {
      val ui = json.getJSONObject("ui")
      return ui.optJSONObject("project")?.optJSONObject("params")?.optJSONObject("state")
        ?: ui.optJSONObject("params")?.optJSONObject("state") ?: ui.optJSONObject("state") ?: JSONObject()
    }

  companion object {
    const val SCHEMA = "taku.feed-card/1"
    const val NSH_CATALOG = "taku-nsh-1"
    private const val RETIRED_CATALOG = "taku-feed-1"
    private val ID = Regex("^[A-Za-z0-9._:-]{1,96}$")
    private val DINING_RESERVATION = Regex("dining\\.reservation\\.(?:[0-9a-f]{24}|[0-9a-f]{40})")
    private val SOURCES = setOf("sample", "agent", "recommendation", "system")
    private const val SUMMARY_BODY = "summary"
    private const val MAX_BYTES = 256 * 1024
    private const val MAX_BRIEF = 1_000
    private val GENERATION_NUMBERS = arrayOf("rank", "createdAt", "expiresAt")

    fun isValidId(id: String) = ID.matches(id)

    fun checkSize(json: JSONObject) {
      if (json.toString().length > MAX_BYTES) fail("CARD_TOO_LARGE", "card exceeds $MAX_BYTES bytes")
    }

    /** Parses and validates; the returned card's [json] is a defensive copy. */
    fun parse(input: JSONObject, forcedSource: String? = null, allowLegacyRead: Boolean = false): FeedCard {
      val raw = JSONObject(input.toString())
      checkSize(raw)
      if (raw.optString("schema") != SCHEMA) fail("INVALID_CARD", "schema must be $SCHEMA")
      val id = raw.optString("id")
      if (!ID.matches(id)) fail("INVALID_CARD", "id must match ${ID.pattern}")
      val source = raw.optJSONObject("source") ?: fail("INVALID_CARD", "source is required")
      if (forcedSource != null) source.put("id", forcedSource)
      val sourceId = source.optString("id")
      if (sourceId !in SOURCES) fail("INVALID_CARD", "source.id must be one of $SOURCES")
      val app = source.optString("app").ifBlank { fail("INVALID_CARD", "source.app is required") }
      source.optString("icon").takeIf { it.isNotEmpty() }?.let(::checkAsset)
      val layout = raw.optJSONObject("layout") ?: JSONObject().also { raw.put("layout", it) }
      val span = when (layout.optString("span", "full")) {
        "full" -> CardSpan.FULL; "half" -> CardSpan.HALF
        else -> fail("INVALID_CARD", "layout.span must be full or half")
      }
      val surface = when (layout.optString("surface", "card")) {
        "card" -> CardSurface.CARD; "control" -> CardSurface.CONTROL; "media" -> CardSurface.MEDIA
        else -> fail("INVALID_CARD", "layout.surface must be card, control or media")
      }
      val ui = raw.optJSONObject("ui") ?: fail("INVALID_CARD", "ui is required")
      // Cards the Feed stored before NSH stay readable until they expire; nothing new comes in.
      if (!allowLegacyRead) refuseRetired(ui)
      if (ui.optString("catalog") != RETIRED_CATALOG) {
        if (ui.optString("catalog") != NSH_CATALOG) fail("INVALID_CARD", "ui.catalog must be $NSH_CATALOG")
        if (ui.has("brief")) {
          val brief = ui.opt("brief") as? String
          if (brief.isNullOrBlank() || brief.length > MAX_BRIEF) fail("INVALID_CARD", "ui.brief must be 1 to $MAX_BRIEF characters")
          if (ui.has("params") && ui.opt("params") !is JSONObject) fail("INVALID_CARD", "ui.params must be an object")
        }
        if (ui.has("body") && (ui.opt("body") != SUMMARY_BODY || ui.has("brief") || ui.has("project"))) {
          fail("INVALID_CARD", "ui.body can only be \"$SUMMARY_BODY\", in place of ui.brief and ui.project")
        }
        val project = ui.optJSONObject("project")
        if (project == null) {
          if (ui.has("project") || !ui.has("brief") && !ui.has("body")) {
            fail("INVALID_CARD", "ui.project, a ui.brief to design one from, or ui.body=\"$SUMMARY_BODY\" is required for $NSH_CATALOG")
          }
        } else {
          if (project.optString("projectId").isBlank()) fail("INVALID_CARD", "ui.project.projectId is required")
          if (project.optLong("projectRevision", 0L) <= 0L) fail("INVALID_CARD", "ui.project.projectRevision must be >= 1")
          if (project.optString("artifactKey").isBlank()) fail("INVALID_CARD", "ui.project.artifactKey is required")
          if (project.optString("presentationRef").isBlank()) project.put("presentationRef", "feed:$id")
        }
      }
      val actionJson = raw.optJSONObject("actions") ?: JSONObject()
      val nativeDining = sourceId == "agent" && source.optString("package") == "com.opentable" &&
        DINING_RESERVATION.matches(id) &&
        actionJson.optJSONObject("share")?.optJSONObject("intent")?.optString("type") == "share-text"
      if (nativeDining) {
        val confirmId = Intent.ConfirmDiningShare.ID
        if (!actionJson.has(confirmId)) {
          actionJson.put(confirmId, JSONObject().put("label", "I sent it to the original group")
            .put("intent", JSONObject().put("type", confirmId)))
        }
      }
      // Only automatic reminders cards, which the system assistant publishes, may offer a reply.
      val connector = sourceId == "agent" && id.startsWith("rec.connector.")
      val actions = parseActions(actionJson, nativeDining, connector)
      // Home draws these buttons itself, and only a full card has room for them. Ones stored before stay readable.
      if (!allowLegacyRead && (ui.has("brief") || ui.has("body")) && actions.isNotEmpty() && (span != CardSpan.FULL || surface != CardSurface.CARD)) {
        fail("INVALID_CARD", "a card with ui.brief or ui.body and actions must have layout.span=full and layout.surface=card")
      }
      val pin = parsePin(raw.optJSONObject("pin") ?: fail("INVALID_CARD", "pin is required"), actions)
      val expires = if (raw.isNull("expiresAt") || !raw.has("expiresAt")) null else raw.getLong("expiresAt")
      return FeedCard(
        id = id, sourceId = sourceId, app = app, packageName = source.optString("package").ifBlank { null },
        span = span, surface = surface, rank = raw.optDouble("rank", 0.0),
        createdAt = raw.optLong("createdAt", 0L), expiresAt = expires,
        pinnedByDefault = raw.optBoolean("pinned", false),
        summary = raw.optString("summary").ifBlank { fail("INVALID_CARD", "summary is required") },
        pin = pin, actions = actions, json = raw,
      )
    }

    fun parseGenerated(input: JSONObject): FeedCard {
      fun objectAt(parent: JSONObject, key: String, required: Boolean = true): JSONObject? {
        if (!required && (!parent.has(key) || parent.isNull(key))) return null
        return parent.opt(key) as? JSONObject ?: fail("INVALID_CARD", "$key must be an object")
      }
      fun stringAt(parent: JSONObject, key: String, required: Boolean = false) {
        if (!required && parent.isNull(key)) return
        if ((required || parent.has(key)) && parent.opt(key) !is String) fail("INVALID_CARD", "$key must be a string")
      }
      stringAt(input, "schema", true); stringAt(input, "id", true); stringAt(input, "summary", true)
      val source = objectAt(input, "source")!!
      stringAt(source, "id", true); stringAt(source, "app", true)
      stringAt(source, "package"); stringAt(source, "icon")
      objectAt(input, "layout", false)?.let { stringAt(it, "span"); stringAt(it, "surface") }
      if (input.has("pinned") && input.opt("pinned") !is Boolean) fail("INVALID_CARD", "pinned must be a boolean")
      for (key in GENERATION_NUMBERS) {
        if (!input.has(key) || key == "expiresAt" && input.isNull(key)) continue
        val value = input.opt(key) as? Number ?: fail("INVALID_CARD", "$key must be a number")
        val number = value.toDouble()
        if (!number.isFinite() || key != "rank" && (number % 1.0 != 0.0 || number < 0 || number >= Long.MAX_VALUE.toDouble())) {
          fail("INVALID_CARD", "$key is outside its numeric range")
        }
      }
      val ui = objectAt(input, "ui")!!
      stringAt(ui, "catalog", true)
      refuseRetired(ui)
      objectAt(ui, "project"); objectAt(ui, "state", false)
      val pin = objectAt(input, "pin")!!
      stringAt(pin, "label"); stringAt(pin, "detail"); stringAt(pin, "value")
      val icon = objectAt(pin, "icon")!!
      stringAt(icon, "kind", true)
      stringAt(icon, "glyph"); stringAt(icon, "src"); stringAt(icon, "shape")
      objectAt(pin, "trailing", false)?.let { stringAt(it, "actionId", true); stringAt(it, "icon") }
      objectAt(input, "actions", false)?.let { actions ->
        for (key in actions.keys()) {
          val action = objectAt(actions, key)!!
          stringAt(action, "label")
          val intent = objectAt(action, "intent")!!
          stringAt(intent, "type", true)
          stringAt(intent, "prompt"); stringAt(intent, "package"); stringAt(intent, "uri"); stringAt(intent, "url")
        }
      }
      if (DINING_RESERVATION.matches(input.optString("id"))) fail("INVALID_CARD", "reserved dining receipt id")
      return parse(input, forcedSource = "agent")
    }

    private fun refuseRetired(ui: JSONObject) {
      if (ui.optString("catalog") == RETIRED_CATALOG) {
        fail("LEGACY_FORMAT_RETIRED", "Legacy $RETIRED_CATALOG publication is retired; publish ui.catalog=$NSH_CATALOG with an NSH project reference")
      }
    }

    private fun parsePin(o: JSONObject, actions: Map<String, CardAction>): Pin {
      val value = if (o.isNull("value")) null else o.optString("value").ifBlank { null }
      if (value != null && value.length > 12) fail("INVALID_CARD", "pin.value must be at most 12 characters")
      val label = o.optString("label")
      if (label.isBlank() && value == null) fail("INVALID_CARD", "pin.label is required unless pin.value is set")
      if (label.length > 24) fail("INVALID_CARD", "pin.label must be at most 24 characters")
      val detail = if (o.isNull("detail")) null else o.optString("detail").ifBlank { null }
      if (detail != null && detail.length > 32) fail("INVALID_CARD", "pin.detail must be at most 32 characters")
      val iconJson = o.optJSONObject("icon") ?: fail("INVALID_CARD", "pin.icon is required")
      val icon = when (iconJson.optString("kind")) {
        "image" -> PinIcon.Image(checkAsset(iconJson.optString("src")), iconJson.optString("shape", "circle") == "circle")
        "pixel" -> PinIcon.Pixel(iconJson.optString("glyph").ifBlank { fail("INVALID_CARD", "pin.icon.glyph is required") })
        else -> fail("INVALID_CARD", "pin.icon.kind must be image or pixel")
      }
      val trailing = o.optJSONObject("trailing")?.let {
        val actionId = it.optString("actionId")
        if (actionId !in actions) fail("INVALID_CARD", "pin.trailing.actionId must name an action")
        PinTrailing(it.optString("icon", "play"), actionId)
      }
      return Pin(label, detail, value, icon, trailing)
    }

    private fun parseActions(o: JSONObject, nativeDining: Boolean, connector: Boolean): Map<String, CardAction> = buildMap {
      for (key in o.keys()) {
        val a = o.optJSONObject(key) ?: fail("INVALID_CARD", "actions.$key must be an object")
        val i = a.optJSONObject("intent") ?: fail("INVALID_CARD", "actions.$key.intent is required")
        val intent = when (i.optString("type")) {
          "ask-taku" -> Intent.AskTaku(i.optString("prompt").ifBlank { fail("INVALID_CARD", "actions.$key.intent.prompt is required") })
          "open-app" -> Intent.OpenApp(i.optString("package").ifBlank { fail("INVALID_CARD", "actions.$key.intent.package is required") }, i.optString("uri").ifBlank { null })
          "open-url" -> Intent.OpenUrl(i.optString("url").also { if (!it.startsWith("https://")) fail("INVALID_CARD", "actions.$key.intent.url must be https") })
          "share-text" -> Intent.ShareText(
            i.opt("package") as? String ?: fail("INVALID_CARD", "actions.$key.intent.package must be a string"),
            i.opt("text") as? String ?: fail("INVALID_CARD", "actions.$key.intent.text must be a string"),
          )
          Intent.ConfirmDiningShare.ID -> {
            if (!nativeDining || key != Intent.ConfirmDiningShare.ID || i.length() != 1) {
              fail("INVALID_CARD", "confirm-dining-share requires a native dining reservation card")
            }
            Intent.ConfirmDiningShare
          }
          Intent.ReplyEmail.TYPE -> {
            if (!connector) fail("INVALID_CARD", "reply-email belongs to automatic reminders cards")
            for (field in i.keys()) if (field !in setOf("type", "app", "threadId", "to", "subject", "text")) fail("INVALID_CARD", "reply-email has no field $field")
            fun text(field: String) = i.opt(field) as? String ?: fail("INVALID_CARD", "actions.$key.intent.$field must be a string")
            Intent.ReplyEmail(text("app"), text("threadId"), text("to"), text("subject"), text("text"))
          }
          "dismiss" -> Intent.Dismiss
          "none" -> Intent.None
          else -> fail("INVALID_CARD", "actions.$key.intent.type is not supported")
        }
        put(key, CardAction(key, a.optString("label", key), intent))
      }
    }

    fun checkAsset(ref: String): String {
      val ok = (ref.startsWith("asset:feed/") && !ref.contains("..")) || ref.startsWith("https://")
      if (!ok) fail("INVALID_CARD", "asset reference must be asset:feed/… or https://…")
      return ref
    }

    fun fail(code: String, message: String): Nothing = throw FeedException(code, message)
  }
}

internal fun JSONArray.strings(): List<String> = (0 until length()).map { getString(it) }
