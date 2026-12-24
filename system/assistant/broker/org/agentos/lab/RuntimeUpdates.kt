package org.agentos.lab

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import org.json.JSONObject
import org.taku.acphost.*

/**
 * A single broker journal chooses the active slot, including for the separate-UID host.
 * Network and validation run off the dispatcher. Only its idle tick can consume pending
 * changes. All journal writes commit by rename, never by editing the active slot.
 */
internal class RuntimeUpdates(
    private val dir: File,
    private val channel: RuntimeChannel,
    private val installed: (String) -> Boolean,
    private val stage: (Release, Set<String>, (Long) -> Unit) -> Unit,
    private val fetch: () -> String = { channel.fetch(CheckedTransport()) },
    private val now: () -> Long = System::currentTimeMillis,
    private val worker: Executor = Executors.newSingleThreadExecutor { Thread(it, "runtime-updater").apply { isDaemon = true } },
) {
    private val file = File(dir, "state.json")
    private var journal = runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())
    private val views = mutableMapOf<String, JSONObject>()
    private val offers = mutableMapOf<String, Release>()
    private val queued = mutableMapOf<String, Boolean>()
    private val selected = mutableMapOf<String, Release>()
    private var dirtyRollback = false
    private var checking = false
    private var automaticCheck = false
    private var nextCheck = 0L
    private var autoEpoch = 0

    init {
        for (id in runtimeIds) {
            val entry = entry(id)
            restore(id, "active")?.let { selected[id] = it }
            when {
                entry.has("pending") -> views[id] = view("pending", restore(id, "pending"))
                entry.has("transfer") -> views[id] = view("failed", error = "RUNTIME_DOWNLOAD_FAILED")
                entry.optLong("bad") >= (selected[id]?.revision ?: 1L) -> views[id] = view("rolled_back", error = "RUNTIME_UPDATE_ROLLED_BACK")
                selected.containsKey(id) -> views[id] = view("updated", selected[id])
            }
        }
    }

    private fun entry(id: String) = journal.optJSONObject(id) ?: JSONObject()
    private fun restore(id: String, name: String): Release? {
        val signed = entry(id).optString(name)
        return if (signed.isEmpty()) null else runCatching {
            channel.read(signed, installed = true).releases[id]?.takeIf { it.compatible && compareVersion(it.version, channel.baseline(id)) > 0 }
        }.getOrNull()
    }

    private fun save(change: (JSONObject) -> Unit) {
        val data = JSONObject(journal.toString())
        change(data)
        val tmp = File(dir, ".next")
        try {
            if (!dir.mkdirs() && !dir.isDirectory) updateError("STORAGE_ERROR")
            FileOutputStream(tmp).use { it.write(data.toString().toByteArray()); it.fd.sync() }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            journal = data
        } catch (_: IOException) {
            tmp.delete()
            updateError("STORAGE_ERROR")
        }
    }

    private fun edit(id: String, change: (JSONObject) -> Unit) = save { data ->
        val row = data.optJSONObject(id) ?: JSONObject()
        change(row)
        data.put(id, row)
    }

    private fun view(state: String, release: Release? = null, error: String? = null): JSONObject =
        JSONObject().put("state", state).put("version", release?.version)
            .put("quote", release?.quote)
            .put("totalBytes", release?.bytes).put("error", error)
            .put("requiredRom", if (state == "incompatible") release?.requiredRom else null)

    @Synchronized fun auto() = journal.optBoolean("auto", false)

    @Synchronized fun enable(value: Boolean) {
        if (auto() == value) return
        if (value && !channel.configured()) updateError("UPDATE_UNAVAILABLE")
        save { it.put("auto", value) }
        autoEpoch++
        if (value) nextCheck = 0
    }

    @Synchronized fun active(id: String) = selected[id]
    @Synchronized fun version(id: String) = selected[id]?.version ?: channel.baseline(id)
    @Synchronized fun status(id: String) = when {
        checking && !queued.containsKey(id) && !entry(id).has("pending") -> view("checking")
        else -> views[id] ?: view("idle")
    }

    @Synchronized fun requireRemovable(id: String) {
        if (id in queued) updateError("UPDATE_BUSY")
    }

    @Synchronized fun removed(id: String) {
        save { it.remove(id) }
        selected.remove(id)
        offers.remove(id)
        views.remove(id)
    }

    @Synchronized fun schedule() {
        if (dirtyRollback) {
            save { }
            dirtyRollback = false
        }
        if (!auto() || checking || now() < nextCheck) return
        val elapsed = now() - journal.optLong("checkedAt")
        if (elapsed in 0 until DAY && !runtimeIds.any { entry(it).has("transfer") }) {
            nextCheck = now() + DAY - elapsed
            return
        }
        nextCheck = now() + HOUR
        check(true)
    }

    @Synchronized fun check(background: Boolean = false) {
        if (checking) {
            automaticCheck = automaticCheck || background
            return
        }
        checking = true
        automaticCheck = background
        worker.execute {
            try {
                val raw = fetch()
                val catalog = channel.read(raw)
                val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()).hex()
                val present = runtimeIds.filter(installed)
                synchronized(this) {
                    val serial = journal.optLong("serial")
                    if (serial > catalog.serial || (serial == catalog.serial && digest != journal.optString("digest")))
                        updateError("UPDATE_SIGNATURE")
                    save { state ->
                        state.put("serial", catalog.serial).put("digest", digest)
                        if (automaticCheck) state.put("checkedAt", now())
                        for (id in runtimeIds) if (id !in queued) state.optJSONObject(id)?.remove("transfer")
                    }
                    for (id in runtimeIds) {
                        if (id in queued || entry(id).has("pending")) continue
                        offers.remove(id)
                        val target = catalog.releases[id]
                        val current = selected[id]
                        val row = entry(id)
                        views[id] = when {
                            id !in present -> view("idle")
                            target == null || target.revision <= (current?.revision ?: 0) ||
                                compareVersion(target.version, channel.baseline(id)) <= 0 ||
                                (current != null && compareVersion(target.version, current.version) < 0) -> view("current")
                            target.revision <= row.optLong("bad") -> view("rolled_back", target, "RUNTIME_UPDATE_ROLLED_BACK")
                            !target.compatible -> view("incompatible", target, "RUNTIME_UPDATE_COMPATIBILITY")
                            else -> {
                                offers[id] = target
                                view("available", target)
                            }
                        }
                        if (automaticCheck && auto() && id in offers) enqueue(id, true)
                    }
                    if (automaticCheck) nextCheck = now() + DAY
                    checking = false
                }
            } catch (failure: Exception) {
                synchronized(this) {
                    for (id in runtimeIds) if (id !in queued && !entry(id).has("pending")) {
                        offers.remove(id)
                        views[id] = view("failed", error = failure.updateCode())
                    }
                    checking = false
                }
            }
        }
    }

    @Synchronized fun request(id: String, quote: String? = null) {
        if (id !in runtimeIds || !installed(id)) updateError("NOT_INSTALLED")
        if (quote != null && quote != offers[id]?.quote) updateError("UPDATE_CHANGED")
        if (id in queued) { queued[id] = false; return }
        if (entry(id).has("pending")) return
        if (checking) updateError("UPDATE_BUSY")
        if (id !in offers) updateError("UPDATE_CHANGED")
        enqueue(id, false)
    }

    private fun enqueue(id: String, background: Boolean) {
        val release = offers.getValue(id)
        val epoch = autoEpoch
        queued[id] = background
        views[id] = view("queued", release)
        worker.execute {
            try {
                val keep = synchronized(this) {
                    if (queued[id] == true && (!auto() || epoch != autoEpoch)) {
                        views[id] = view("available", release)
                        return@execute
                    }
                    if (!installed(id)) updateError("NOT_INSTALLED")
                    if (now() / 1000 >= release.expires) updateError("UPDATE_SIGNATURE")
                    edit(id) { it.put("transfer", true) }
                    views[id] = view("downloading", release)
                    setOfNotNull(active(id)?.slot, restore(id, "previous")?.slot)
                }
                stage(release, keep) { bytes ->
                    synchronized(this) {
                        views[id] = view("downloading", release).put("downloadedBytes", bytes)
                    }
                }
                synchronized(this) {
                    if (!installed(id)) updateError("NOT_INSTALLED")
                    edit(id) {
                        it.remove("transfer")
                        it.put("pending", release.envelope)
                    }
                    offers.remove(id)
                    views[id] = view("pending", release)
                }
            } catch (failure: Exception) {
                synchronized(this) {
                    val error = failure.updateCode()
                    val quarantine = error == "RUNTIME_UPDATE_HEALTH"
                    runCatching {
                        edit(id) {
                            it.remove("transfer")
                            if (quarantine) it.put("bad", release.revision)
                        }
                    }
                    if (quarantine) offers.remove(id)
                    views[id] = view(if (error == "RUNTIME_UPDATE_COMPATIBILITY") "incompatible" else "failed", release, error)
                }
            } finally {
                synchronized(this) { queued.remove(id) }
            }
        }
    }

    @Synchronized fun pending() = runtimeIds.filter { entry(it).has("pending") && it !in queued }

    /** The caller holds the task reservation monitor until the old idle transport is closed. */
    @Synchronized fun activate(id: String, idle: () -> Boolean, close: () -> Unit) {
        if (!entry(id).has("pending") || !idle() || id in queued) return
        val next = restore(id, "pending")
        if (next == null || !installed(id) || next.revision <= entry(id).optLong("bad") ||
            next.expires <= now() / 1000) {
            edit(id) { it.remove("pending") }
            views[id] = view("failed", error = "RUNTIME_UPDATE_CHANGED")
            return
        }
        // If committing the pointer fails, keep serving the previous process unchanged.
        try {
            edit(id) {
                it.put("previous", selected[id]?.envelope)
                it.put("active", next.envelope)
                it.remove("pending")
                it.remove("crashes")
            }
        } catch (failure: IOException) {
            views[id] = view("failed", error = failure.updateCode())
            throw failure
        }
        try { close() } finally { selected[id] = next }
        views[id] = view("updated", next)
    }

    /** Only local startup, protocol and abnormal child exits use this path. Never replay a prompt. */
    @Synchronized fun unhealthy(id: String, slot: String, crash: Boolean = false): Boolean {
        val bad = selected[id]?.takeIf { it.slot == slot } ?: return false
        if (crash && entry(id).optInt("crashes") == 0) {
            edit(id) { it.put("crashes", 1) }
            return false
        }
        val previous = restore(id, "previous")
        val rollback = { row: JSONObject ->
            row.put("bad", maxOf(row.optLong("bad"), bad.revision))
            row.put("active", previous?.envelope)
            row.remove("previous")
            row.remove("crashes")
            Unit
        }
        try {
            edit(id, rollback)
        } catch (_: IOException) {
            // ENOSPC must not keep a broken executable selected in this process.
            rollback(entry(id))
            dirtyRollback = true
        }
        if (previous == null) selected.remove(id) else selected[id] = previous
        views[id] = view("rolled_back", bad, "RUNTIME_UPDATE_ROLLED_BACK")
        return true
    }

    @Synchronized fun stable(id: String, slot: String) {
        if (selected[id]?.slot == slot && entry(id).has("crashes")) edit(id) { it.remove("crashes") }
    }

    companion object {
        private const val HOUR = 3600000L
        private const val DAY = HOUR * 24
    }
}
