package org.agentos.lab

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.agentos.assistant.SidekickDelivery
import org.taku.actionrecorder.SidekickFeedback
import org.json.JSONArray
import org.json.JSONObject

/** Exercises the same JSON dispatch, persistent store, delivery plan and file writer as the phone. */
internal class SidekickTest(private val env: ShortcutEngine.Environment, private val now: AtomicLong, private val focus: Focus) {
    class Focus {
        lateinit var emit: (JSONObject) -> Unit
        var check: (String) -> Boolean = { false }
    }

    private val dir = Files.createTempDirectory("sidekick-contract").toFile()
    private fun engine() = ShortcutEngine(ShortcutStore(dir) { now.get() }, env)
    private var engine = engine()
    private fun call(name: String, args: JSONObject = JSONObject()) = engine.dispatch("shortcuts/sidekick/$name", args)
    private fun context() = call("status").getJSONObject("selection")
    private fun id() = context().getString("selectionId")
    private fun actions() = context().getJSONArray("actions").toString()
    private fun set(json: String) = call("config/set", JSONObject(json))
    private fun dismiss(key: String) = call("dismiss", JSONObject().put("selectionId", key)).getBoolean("dismissed")
    private fun run(action: String, key: String = id()) =
        call("quickAction", JSONObject().put("action", action).put("selectionId", key))

    private fun rejects(code: String, block: () -> Unit) {
        try { block(); error("Expected $code") } catch (e: IOException) { check(e.message == code) { e.toString() } }
    }

    private fun select(text: String = "Read this passage", pkg: String = "org.taku.surf", flag: String? = null) {
        val data = JSONObject().put("type", "text_selected").put("packageName", pkg)
            .put("appLabel", "Surf").put("text", text).put("sourceUrl", "https://example.org/notes")
        if (flag != null) data.put(flag, true)
        call("context", data)
    }

    private fun capture(n: Int, pkg: String = "com.discord") {
        call("capture", JSONObject().put("packageName", pkg).put("order", n).put("capturedAt", now.get())
            .put("uri", "content://media/external/images/media/$n"))
    }

    fun verify() {
        try {
            call("setEnabled", JSONObject().put("enabled", true))
            android.view.testSidekickCapture()
            check(SidekickFeedback.from("AI_TIMEOUT", null) == SidekickFeedback.TIMEOUT)
            check(SidekickFeedback.from("AI_UNAVAILABLE", "timeout") == SidekickFeedback.TIMEOUT)
            check(SidekickFeedback.from("AI_DISABLED", null) == SidekickFeedback.AI_OFF)
            check(SidekickFeedback.from("AI_UNAVAILABLE", "paused") == SidekickFeedback.AI_OFF)
            check(SidekickFeedback.from("AI_UNAVAILABLE", "assistant_off") == SidekickFeedback.AI_OFF)
            check(SidekickFeedback.from("PERMISSION_DENIED", null) == SidekickFeedback.DENIED)
            check(SidekickFeedback.from("NO_TEXT", null) == SidekickFeedback.NO_TEXT)
            check(SidekickFeedback.from("SOURCE_UNAVAILABLE", null) == SidekickFeedback.UNAVAILABLE)
            delayedSelection()
            cooldowns()
            configuration()
            actionsAndIsolation()
            social()
            manualFocus()
            sensitive()
        } finally {
            engine.shutdown()
            dir.deleteRecursively()
        }
    }

    private fun delayedSelection() {
        val pkg = "org.example.reader"
        for (change in listOf("capture", "pause", "block", "switch", "owner", "replace")) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val auto = change in setOf("capture", "switch", "block")
            val def = ShortcutDefinition.fromJson(JSONObject("""
                {"schema":"taku.shortcut/1","title":"Lookup",
                 "inputs":{"passage":{"type":"string","label":"Text"}},
                 "steps":[{"op":"deviceEnv","id":"read","output":"device"}],
                 "sidekick":{"enabled":true,"packages":["$pkg"],"contextInputs":{"passage":"selection"},
                   "triggers":[{"event":"click","prompt":"Start?","autoRun":$auto}]}}
            """))
            val record = ShortcutStore.ShortcutRecord(UUID.randomUUID().toString(), 1, false, def, 0, 0)
            var dispatched = false
            val sidekick = ShortcutSidekick(File(dir, "race"), { listOf(record) }, { error("No watcher") },
                { "" }, { it }, { _, _, _, _ -> dispatched = true; JSONObject() },
                clockMs = { now.get() }, resolveAppContext = { _, _, _, _ ->
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                    JSONObject().put("selection", "obsolete text")
                })
            sidekick.setEnabled(true)
            val event = FutureTask { sidekick.onEvent(JSONObject().put("type", "click").put("packageName", pkg)) }
            Thread(event).start()
            try {
                check(entered.await(3, TimeUnit.SECONDS))
                when (change) {
                    "capture" -> sidekick.capture(JSONObject().put("packageName", pkg).put("order", 1)
                        .put("capturedAt", now.get()).put("uri", "content://media/external/images/media/42"))
                    "pause" -> { sidekick.pauseForLiveRecording(); sidekick.resumeAfterLiveRecording() }
                    "block" -> { sidekick.onPackagesBlocked(setOf(pkg)); sidekick.onPackagesBlocked(emptySet()) }
                    "switch" -> sidekick.onEvent(JSONObject().put("type", "window").put("packageName", "other.app"))
                    "owner" -> sidekick.onOwnerUnavailable()
                    "replace" -> sidekick.onEvent(JSONObject().put("type", "text_selected").put("packageName", pkg).put("text", "new"))
                }
            } finally {
                release.countDown()
            }
            val status = event.get(3, TimeUnit.SECONDS)
            check(!dispatched && status.isNull("pendingSuggestion") && !status.toString().contains("obsolete text"))
            if (change == "capture") check(status.getString("scene") == "screenshot")
            if (change == "replace") check(status.getJSONObject("selection").getString("text") == "new")
            sidekick.shutdown()
        }
    }

    private fun cooldowns() {
        val cache = ShortcutSidekick.Cooldowns()
        val key = cache.key("private highlight", "private element")
        check("private" !in key && key == cache.key("private highlight", "private element"))
        repeat(3) {
            cache.add(key, now.get())
            check(cache.contains(key, now.addAndGet(19_999)))
            check(!cache.contains(key, now.incrementAndGet()) && cache.size == 0)
        }
        repeat(300) { cache.add(cache.key("selection $it"), now.get()) }
        check(cache.size == 128 && !cache.contains(cache.key("selection 0"), now.get()))
        cache.expire(now.addAndGet(20_001))
        check(cache.size == 0)
    }

    private fun configuration() {
        select()
        check(actions() == """["save","translate"]""")
        check(call("status").getString("position") == "right")
        set("""{"position":"left","actions":["translate","save","send_to_agent"]}""")
        check(actions() == """["translate","save","send_to_agent"]""")
        check(call("status").getJSONArray("actions").getJSONObject(2).getString("labelZh") == "发给 Taku")
        set("""{"scene":"selection","actions":["send_to_agent"]}""")
        check(actions() == """["send_to_agent"]""")
        val stored = call("config/get").getJSONObject("overrides").toString()
        for (json in listOf("""{"position":"bottom"}""", """{"actions":[]}""", """{"actions":[false]}""",
            """{"actions":["save","save"]}""", """{"scene":"selection","actions":["edit"]}""",
            """{"scene":"invalid","actions":["save"]}""", """{"actions":["unknown"]}""", """{"extra":42}""",
            """{"actions":["translate","save","send_to_agent","share","edit","extract_text"]}""")) {
            rejects("INVALID_ARGUMENT") { set(json) }
        }
        check(call("config/get").getJSONObject("overrides").toString() == stored)
        engine.shutdown()
        engine = engine()
        engine.recoverOnStartup()
        select()
        check(actions() == """["send_to_agent"]""" && call("status").getString("position") == "left")
        check(call("show").getString("scene") == "selection")
        set("""{"scene":"selection","reset":true}""")
        set("""{"reset":true}""")
        call("context", JSONObject().put("type", "text_deselected").put("packageName", "org.taku.surf"))
        check(call("status").isNull("selection"))
        check(call("show").getString("scene") == "manual")
        check(actions() == """["save","translate"]""")
        check(run("send_to_agent").getJSONObject("delivery").getString("text") == "Visible article")
        check(run("save").has("note") && run("translate").has("translation"))
        val manual = id()
        val closed = call("show")
        check(closed.isNull("selection") && closed.getJSONArray("matchedShortcuts").length() == 0)
        check(!dismiss(manual))
        rejects("SIDEKICK_SELECTION_EXPIRED") { call("quickAction", JSONObject().put("action", "save")) }
        check(run("translate", manual).has("translation"))
        call("show")
        val next = id()
        check(next != manual && !dismiss(manual) && id() == next)
        check(dismiss(next) && call("status").isNull("selection"))
        rejects("INVALID_ARGUMENT") { call("dismiss") }
        rejects("INVALID_ARGUMENT") { dismiss("bogus") }
        rejects("INVALID_ARGUMENT") { call("dismiss", JSONObject().put("selectionId", next).put("extra", true)) }
    }

    private fun actionsAndIsolation() {
        select()
        val imageRoot = File(dir, "runtime")
        val sent = mutableListOf<String>()
        var opened = ""
        val received = mutableListOf<String>()
        var navigate = true
        var expectedImage = 2
        val dismissed = mutableListOf<String>()
        fun execute(result: JSONObject): JSONObject = SidekickDelivery.execute(result, image = { uri ->
            check(uri == "content://media/external/images/media/2")
            SidekickDelivery.attachment(imageRoot, "image/png", byteArrayOf(2, 3, 5).inputStream())
        }, notebook = { plan ->
            check(plan.getString("imageUri") == "content://media/external/images/media/$expectedImage")
            val handler = plan.getString("handler")
            received.add(handler)
            when (handler) {
                "EXTRACT" -> JSONObject().put("extractedText", "words")
                "TRANSLATE" -> JSONObject().put("translation", "文本")
                "SAVE" -> JSONObject().put("note", JSONObject().put("id", "second"))
                else -> JSONObject().put("opened", navigate)
            }
        }, create = { JSONObject().put("threadId", UUID.randomUUID().toString()) },
        submit = { prompt, _, thread, options ->
            check(!options.getBoolean("includeScreenshot"))
            if (options.has("attachments")) {
                val attachment = options.getJSONArray("attachments").getJSONObject(0)
                val file = File(attachment.getString("path"))
                check(file.readBytes().contentEquals(byteArrayOf(2, 3, 5)))
                check(file.parentFile == File(imageRoot, "composer-attachments"))
                check(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE !in Files.getPosixFilePermissions(file.toPath()))
                check(!prompt.contains("content://"))
            } else check(prompt.contains("Read this passage") && prompt.contains("Surf") && prompt.contains("https://example.org/notes"))
            check(thread !in sent)
            sent.add(thread)
            "task"
        }, open = { opened = it; navigate }, dismiss = { key ->
            dismissed.add(key)
            dismiss(key)
        })
        rejects("INVALID_ARGUMENT") { run("extract_text") }
        val selected = id()
        navigate = false
        check(!execute(run("send_to_agent")).getBoolean("opened") && id() == selected && dismissed.isEmpty())
        navigate = true
        val slow = run("send_to_agent")
        select("New selection")
        val newer = id()
        check(execute(slow).getBoolean("opened") && id() == newer && dismissed.single() == selected)
        select()
        val current = id()
        check(execute(run("send_to_agent")).getString("threadId") == opened)
        check(dismissed.last() == current && call("status").isNull("selection"))
        check(run("save", current).has("note"))
        capture(1, "com.example.reader")
        val first = id()
        check(actions() == """["save","send_to_agent"]""")
        rejects("INVALID_ARGUMENT") { run("share") }
        rejects("INVALID_ARGUMENT") { run("edit") }
        val begin = JSONObject().put("order", 2).put("capturedAt", now.get()).put("packageName", "com.discord")
        check(call("capture", begin).getBoolean("pending"))
        check(call("status").getBoolean("capturePending"))
        check(call("status").isNull("selection"))
        rejects("SIDEKICK_SELECTION_EXPIRED") { run("save", first) }
        // Real SystemUI exports use an owner-qualified authority. Only canonical URIs reach delivery.
        for (raw in listOf("content://10@media/external/images/media/2", "content://00@media/external/images/media/2",
            "content://0@media.example/external/images/media/2", "content://0@media/external/images/media/2?x=1",
            "content://0@media/external/images/media/2/..", "content://0@media/internal/images/media/2",
            "content://0@media/external/images/media/0", "content://0@media/external/images/media/2#frag")) {
            rejects("INVALID_ARGUMENT") { call("capture", JSONObject(begin.toString()).put("uri", raw)) }
            check(call("status").getBoolean("capturePending"))
        }
        call("capture", JSONObject(begin.toString()).put("uri", "content://0@media/external/images/media/2"))
        check(!call("status").getBoolean("capturePending"))
        rejects("SIDEKICK_SELECTION_EXPIRED") { call("capture", begin) }
        rejects("SIDEKICK_SELECTION_EXPIRED") { capture(2) }
        check(id() != first && call("show").getString("scene") == "screenshot")
        rejects("SIDEKICK_SELECTION_EXPIRED") { capture(1) }
        rejects("SIDEKICK_SELECTION_EXPIRED") { run("save", first) }
        set("""{"scene":"screenshot","position":"left","actions":["edit","extract_text","share","translate","save"]}""")
        check(actions() == """["edit","extract_text","share","translate","save"]""")
        val second = id()
        check(execute(run("save")).getJSONObject("note").getString("id") == "second")
        check(execute(run("translate")).getString("translation") == "文本")
        check(execute(run("extract_text")).getString("extractedText") == "words")
        check(run("translate").getJSONObject("delivery").getString("targetLanguage").isNotBlank())
        val targeted = call("quickAction", JSONObject().put("action", "translate").put("selectionId", second)
            .put("targetLanguage", "zh-CN")).getJSONObject("delivery")
        check(targeted.getString("targetLanguage") == "zh-CN" &&
            targeted.getString("imageUri") == "content://media/external/images/media/2")
        checkAttachmentLifetime(imageRoot)
        check(id() == second)
        check(execute(run("send_to_agent")).getString("threadId") == opened && sent.size == 4)
        check(call("status").isNull("selection") && dismissed.last() == second)
        for (action in listOf("share", "edit")) {
            capture(++expectedImage)
            val imageId = id()
            navigate = false
            check(!execute(run(action)).getBoolean("opened") && id() == imageId)
            navigate = true
            check(execute(run(action)).getBoolean("opened"))
            check(call("status").isNull("selection") && dismissed.last() == imageId)
        }
        check(received == listOf("SAVE", "TRANSLATE", "EXTRACT", "SHARE", "SHARE", "EDIT", "EDIT"))
        capture(++expectedImage)
        val late = run("share")
        capture(6)
        val latest = id()
        check(execute(late).getBoolean("opened") && id() == latest)
        rejects("ATTACHMENT_UNAVAILABLE") { SidekickDelivery.attachment(imageRoot, "text/html", byteArrayOf(1).inputStream()) }
        rejects("ATTACHMENT_UNAVAILABLE") { SidekickDelivery.attachment(imageRoot, "image/png", byteArrayOf().inputStream()) }
        capture(7, "com.example.reader")
        check(actions() == """["extract_text","translate","save"]""")
        val stale = id()
        check(dismiss(stale))
        now.addAndGet(60_001L)
        rejects("SIDEKICK_SELECTION_EXPIRED") { run("extract_text", stale) }
        call("capture", JSONObject().put("packageName", "org.lineageos.jelly").put("order", 8)
            .put("capturedAt", now.get()).put("uri", "content://0@media/external_primary/images/media/23"))
        check(run("save").getJSONObject("delivery").getString("imageUri") == "content://media/external_primary/images/media/23")
        rejects("INVALID_ARGUMENT") {
            call("capture", JSONObject().put("packageName", "com.discord").put("order", 4)
                .put("capturedAt", now.get()).put("uri", "file:///other"))
        }
    }

    private fun checkAttachmentLifetime(root: File) {
        val folder = File(root, "composer-attachments")
        val before = folder.listFiles().orEmpty().toSet()
        fun send(failure: String) = SidekickDelivery.execute(run("send_to_agent"), image = {
            check(it == "content://media/external/images/media/2")
            val input = object : java.io.ByteArrayInputStream(byteArrayOf(1, 2)) {
                override fun close() {
                    super.close()
                    if (failure == "close") {
                        check(available() == 0)
                        throw IOException("CLOSE_FAILED")
                    }
                }
            }
            SidekickDelivery.attachment(root, "image/png", input)
        }, notebook = { error("unexpected Notebook action") }, create = {
            check(failure != "close")
            if (failure == "create") JSONObject() else JSONObject().put("threadId", UUID.randomUUID().toString())
        }, submit = { _, _, _, options ->
            val copy = File(options.getJSONArray("attachments").getJSONObject(0).getString("path"))
            check(copy.isFile && copy !in before)
            if (failure == "submit") throw IOException("QUEUE_UNAVAILABLE")
            "queued-id"
        }, open = { throw IOException("OPEN_FAILED") }, dismiss = { error("no navigation occurred") })

        rejects("CLOSE_FAILED") { send("close") }
        check(folder.listFiles().orEmpty().toSet() == before)
        rejects("THREAD_UNAVAILABLE") { send("create") }
        check(folder.listFiles().orEmpty().toSet() == before)
        rejects("QUEUE_UNAVAILABLE") { send("submit") }
        check(folder.listFiles().orEmpty().toSet() == before)
        val queued = send("open")
        check(!queued.getBoolean("opened") && queued.getString("taskId") == "queued-id")
        check((folder.listFiles().orEmpty().toSet() - before).single().readBytes().contentEquals(byteArrayOf(1, 2)))

        val stubborn = object : File(folder, UUID.randomUUID().toString()) {
            override fun delete() = false
        }
        stubborn.writeText("unpublished")
        SidekickDelivery.discard(stubborn)
        check(!stubborn.exists() && File(folder, ".sweep/${stubborn.name}").readText() == "unpublished")
    }

    private fun social() {
        val x = "com.twitter.android"
        val ig = "com.instagram.android"
        check(!SidekickBookmark.clicked(x, "", "Remove bookmark", false))
        check(!SidekickBookmark.clicked(ig, "", "Like", false))
        check(!SidekickBookmark.clicked("org.other", "bookmark", "Save", true))
        check(!SidekickBookmark.clicked("org.other", "bookmark", "Unsave", true))
        for ((pkg, link) in listOf(x to "https://x.com/clara/status/1234567", ig to "https://www.instagram.com/p/AbCdef123/")) {
            check(SidekickBookmark.clicked(pkg, if (pkg == x) "bookmark" else "row_feed_button_save", "", false))
            val event = SidekickBookmark.post(pkg, listOf(SidekickBookmark.Field("username", "@clara"),
                SidekickBookmark.Field("caption", "My new post"), SidekickBookmark.Field("link", link)))!!
            call("context", event)
            check(actions() == """["save","translate"]""")
            val plan = run("send_to_agent").getJSONObject("delivery")
            check(plan.getString("text").contains("@clara") && plan.getString("text").contains("My new post"))
            check(plan.getString("sourceUrl").isNotBlank())
            check(run("save").has("note"))
            check(run("translate").has("translation"))
        }
    }

    private fun manualFocus() {
        val jelly = "org.lineageos.jelly"
        val update = JSONObject().put("type", "text_deselected").put("packageName", jelly)
            .put("sensitive", true).put("recheckFocus", true)
        rejects("INVALID_ARGUMENT") { call("context", update) }
        focus.emit(update)
        check(call("status").getBoolean("suppressed"))
        rejects("PERMISSION_DENIED") { call("show") }
        focus.check = { throw IOException("UI_INSPECT_TIMEOUT") }
        rejects("PERMISSION_DENIED") { call("show") }
        focus.check = { focus.emit(update); true }
        rejects("PERMISSION_DENIED") { call("show") }
        focus.check = { it == jelly }
        val shown = call("show")
        check(!shown.getBoolean("suppressed") && shown.getString("scene") == "manual")
        check(call("show").isNull("selection"))
        focus.emit(JSONObject(update.toString()).put("recheckFocus", false))
        rejects("PERMISSION_DENIED") { call("show") }
        select("private", jelly, "editable")
        rejects("PERMISSION_DENIED") { call("show") }
        select("private", jelly, "isPassword")
        rejects("PERMISSION_DENIED") { call("show") }
    }

    private fun sensitive() {
        for (flag in listOf("editable", "isPassword", "sensitive")) {
            select()
            select("private data", flag = flag)
            val status = call("status")
            check(status.isNull("selection") && !status.toString().contains("private data"))
        }
        select()
        call("context", JSONObject().put("type", "text_selected").put("packageName", "org.taku.surf")
            .put("selector", JSONObject().put("className", "android.widget.EditText")).put("text", "hidden"))
        check(call("status").getBoolean("suppressed") && call("status").isNull("selection"))
        select("password manager", "org.taku.vault")
        check(call("status").isNull("selection"))
        VaultSecretScrubber.registerSecrets("test", listOf("sensitive-secret"))
        try {
            select("value sensitive-secret")
            check(call("status").isNull("selection"))
        } finally { VaultSecretScrubber.clearTurn("test", null) }
        select()
        engine.onPackagesBlocked(setOf("org.taku.surf"))
        select()
        check(call("status").isNull("selection"))
        engine.onOwnerUnavailable()
        call("setEnabled", JSONObject().put("enabled", false))
        rejects("SIDEKICK_SELECTION_EXPIRED") { capture(5) }
    }
}
