package local.hyprwatch

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Reconciles one owned watch mutation per cycle; intent survives a lost acknowledgement. */
class NotesSync(private val notes: NotesStore, private val watch: WatchConnection) {
    private val worker = Executors.newSingleThreadScheduledExecutor()

    // No watch push is known for a task changed on the wrist, so only a read sees it. While nobody can
    // look (screen off, no API caller lately, no change under way), one read every 5 minutes is enough.
    @Volatile
    private var screenOn = true

    @Volatile
    private var settled = true

    @Volatile
    private var readAt = System.nanoTime() - BACKSTOP

    @Volatile
    private var askedAt = System.nanoTime() - ASKED

    /** The read API callers wait for; one at a time, so a hung link cannot queue one per call. */
    private var reading: Future<*>? = null

    @Volatile
    private var requested = false
    private var nextReadAt = 0L

    // An unchanged report is not committed again, so status() takes the time of the latest check from here.
    @Volatile
    private var reportedAt = 0L

    init {
        watch.onAuthenticated = ::request
        worker.scheduleWithFixedDelay({ run() }, 3, 15, TimeUnit.SECONDS)
    }

    /** Screen on: the 15 s poll again, with a read at once when the last one is older. */
    fun screen(on: Boolean) {
        screenOn = on
        if (on && System.nanoTime() - readAt >= FRESH) request()
    }

    /** Before an API answer from the notes table: a list older than 15 s is read first, waiting up to 5 s for it. */
    fun fresh() {
        askedAt = System.nanoTime()
        if (System.nanoTime() - readAt < FRESH) return
        try {
            val read = synchronized(this) {
                // Checked again on the worker: a screen-on read queued just before may already have read.
                reading?.takeIf { !it.isDone } ?: worker.submit(Runnable { if (System.nanoTime() - readAt >= FRESH) run(asked = true) }).also { reading = it }
            }
            read.get(5, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            // A slow link or a running batch: answers from the table, as before.
        } catch (e: RejectedExecutionException) {
        }
    }

    fun request() {
        if (!requested) {
            requested = true
            worker.submit(Runnable { run(asked = true) })
        }
    }

    /** Drains the batch on the same worker as automatic cycles, verifying each mutation separately. */
    fun sync(): Future<*> = worker.submit {
        while (true) {
            val wait = nextReadAt - System.nanoTime()
            if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait)
            if ("connected" != watch.status().getString("state")) throw IOException("Watch disconnected during notes sync")
            val finished = synchronized(notes) {
                if (notes.meta("pending_probe") != null) {
                    recoverProbe()
                    false
                } else if ("true" == notes.meta("silent_notes_supported")) {
                    cycle()
                } else {
                    if (notes.listSyncable().length() > 0) throw IOException("Silent reminder mode is not verified on this watch")
                    true
                }
            }
            if (finished) break
        }
        val all = notes.listSyncable()
        for (i in 0 until all.length()) {
            val n = all.getJSONObject(i)
            val reason = when (n.getString("watch_state")) {
                "watch_full" -> "The watch is full. Remove a reminder, then sync again."
                "needs_watch_title" -> "A note needs a short watch title before it can sync."
                "watch_changed" -> "A reminder changed on the watch. Check the flagged note before syncing again."
                else -> null
            }
            if (reason != null) throw IOException(reason)
        }
    }

    fun shutdown() {
        worker.shutdownNow()
    }

    fun status(): JSONObject {
        val value = notes.meta("sync_report") ?: return JSONObject().put("state", "idle")
        val report = JSONObject(value)
        if (reportedAt > report.optLong("at")) report.put("at", reportedAt)
        return report
    }

    /** [asked]: a request or an API read, never skipped; the timer's own cycles are, while nobody can look. */
    private fun run(asked: Boolean = false) {
        requested = false
        val now = System.nanoTime()
        if (!asked && !screenOn && settled && now - askedAt >= ASKED && now - readAt < BACKSTOP) return
        try {
            if ("connected" != watch.status().getString("state")) return
            if (nextReadAt - System.nanoTime() > 0) return
            synchronized(notes) {
                if (notes.meta("pending_probe") != null) {
                    recoverProbe()
                    return
                }
                if ("true" == notes.meta("silent_notes_supported")) settled = cycle()
            }
        } catch (e: Exception) {
            // A failed write leaves its intent to reconcile on the next cycle, which must not wait 5 minutes.
            settled = false
            try {
                report("error", rootCause(e).message ?: "Sync interrupted")
            } catch (ignored: Exception) {
            }
        }
    }

    private fun cycle(): Boolean {
        val snapshot = watch.reminders()
        readAt = System.nanoTime()
        val items = snapshot.getJSONArray("items")
        // received_at changes on every read; without it an unchanged watch list matches the stored one and is not rewritten.
        snapshot.remove("received_at")
        snapshot.toString().let { if (it != notes.meta("last_watch_snapshot")) notes.meta("last_watch_snapshot", it) }
        val pending = notes.meta("pending_write")
        if (pending != null) {
            recover(JSONObject(pending), items)
            report("reconciled", "Previous write checked against the watch")
            return false
        }
        val all = notes.listSyncable()
        var active = 0
        var checkingRemoval = false
        for (i in 0 until all.length()) {
            val n = all.getJSONObject(i)
            val nid = n.getString("id")
            var wanted = n.getBoolean("watch_enabled") && !n.getBoolean("done")
            if (wanted) active++
            var present = if (n.isNull("watch_id")) null else byId(items, n.getLong("watch_id"))
            if (!n.isNull("watch_id")) {
                var fingerprint = JSONObject(n.getString("watch_fingerprint"))
                if (present == null) {
                    val missing = "missing:$nid"
                    val count = (notes.meta(missing) ?: "0").toInt()
                    if (count < 1) {
                        notes.meta(missing, "1")
                        notes.setWatch(nid, n.getLong("watch_id"), fingerprint.toString(), "checking_watch_removal")
                        checkingRemoval = true
                        nextReadAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
                        continue
                    }
                    notes.save(nid, JSONObject().put("watch_enabled", false))
                    notes.setWatch(nid, null, null, "removed_on_watch")
                    notes.removeMeta(missing)
                    continue
                }
                if (notes.meta("missing:$nid") != null) notes.removeMeta("missing:$nid")
                if (!matches(present, fingerprint)) {
                    // Completing a task on this firmware changes its timestamp as well as status.
                    // Accept that one documented transition after a second read; never adopt edits to title/source/mode.
                    if (completedFrom(present, fingerprint)) {
                        val confirmation = byId(watch.reminders().getJSONArray("items"), n.getLong("watch_id"))
                        if (confirmation != null && matches(confirmation, identity(present)) && confirmation.getInt("completion_status") == 2) {
                            fingerprint = identity(confirmation)
                            present = confirmation
                            notes.setWatch(nid, present.getLong("id"), fingerprint.toString(), "completed_on_watch")
                        } else {
                            setWatch(n, n.getLong("watch_id"), fingerprint.toString(), "watch_changed")
                            continue
                        }
                    } else {
                        setWatch(n, n.getLong("watch_id"), fingerprint.toString(), "watch_changed")
                        continue
                    }
                }
                if (present.getInt("completion_status") == 2) {
                    notes.save(nid, JSONObject().put("done", true))
                    wanted = false
                }
                if (!wanted) {
                    mutate(JSONObject().put("kind", "delete").put("note_id", nid).put("id", present.getLong("id")).put("old", fingerprint), items)
                    return false
                }
                val title = n.getString("watch_title")
                if (title.isEmpty()) {
                    setWatch(n, present.getLong("id"), fingerprint.toString(), "needs_watch_title")
                    continue
                }
                if (title != present.getString("title")) {
                    mutate(
                        JSONObject().put("kind", "edit").put("note_id", nid).put("id", present.getLong("id")).put("old", fingerprint).put("desired", desired(title)),
                        items,
                    )
                    return false
                }
                setWatch(n, present.getLong("id"), fingerprint.toString(), "synced")
            } else if (wanted) {
                if ("watch_changed" == n.getString("watch_state")) continue
                if (items.length() >= snapshot.getInt("capacity")) {
                    setWatch(n, null, null, "watch_full")
                    continue
                }
                val title = n.getString("watch_title")
                if (title.isEmpty()) {
                    setWatch(n, null, null, "needs_watch_title")
                    continue
                }
                mutate(JSONObject().put("kind", "create").put("note_id", nid).put("desired", desired(title)), items)
                return false
            }
        }
        report("up_to_date", "$active active note${if (active == 1) "" else "s"} checked")
        return !checkingRemoval
    }

    /** Writes only a changed row, so a converged or waiting note does not commit the same values every cycle. */
    private fun setWatch(n: JSONObject, watchId: Long?, fingerprint: String?, state: String) {
        val same = state == n.getString("watch_state") &&
            watchId == (if (n.isNull("watch_id")) null else n.getLong("watch_id")) &&
            fingerprint == (if (n.isNull("watch_fingerprint")) null else n.getString("watch_fingerprint"))
        if (!same) notes.setWatch(n.getString("id"), watchId, fingerprint, state)
    }

    private fun desired(title: String): JSONObject {
        val previous = (notes.meta("last_write_second") ?: "0").toLong()
        val time = maxOf(System.currentTimeMillis() / 1000, previous + 1)
        notes.meta("last_write_second", time.toString())
        return JSONObject().put("title", title).put("repeat_mode", 15).put("source", 1).put("modified_second", time)
    }

    private fun recoverProbe() {
        val p = JSONObject(notes.meta("pending_probe")!!)
        val snapshot = watch.reminders()
        val items = snapshot.getJSONArray("items")
        notes.meta("last_watch_snapshot", snapshot.toString())
        val nid = p.getString("note_id")
        if (notes.get(nid) == null) throw IOException("Interrupted probe needs inspection: its phone note is missing")
        val expected = JSONObject().put("title", p.getString("title")).put("repeat_mode", 15).put("source", 1).put("modified_second", p.getLong("modified_second"))
        var found: JSONObject? = null
        var uncertain = false
        for (i in 0 until items.length()) {
            val r = items.getJSONObject(i)
            if (r.getString("title") != p.getString("title")) continue
            if (r.getInt("source") == 1 && r.getLong("modified_second") == p.getLong("modified_second") || completedFrom(r, expected)) {
                if (found != null) throw IOException("Ambiguous probe result; no further writes")
                found = r
            } else {
                uncertain = true
            }
        }
        if (found != null && !uncertain) {
            if (found.getInt("completion_status") == 2) {
                val confirmed = byId(watch.reminders().getJSONArray("items"), found.getLong("id"))
                if (!sameIdentity(confirmed, identity(found)) || confirmed!!.getInt("completion_status") != 2) {
                    throw IOException("Probe completion changed while checking; no further writes")
                }
            }
            if (found.getInt("repeat_mode") == 15) {
                notes.save(nid, JSONObject().put("watch_enabled", true))
                notes.setWatch(nid, found.getLong("id"), identity(found).toString(), "synced")
                notes.meta("silent_notes_supported", "true")
            } else {
                notes.meta("silent_notes_supported", "false")
                watch.deleteReminder(found.getLong("id"))
                if (byId(watch.reminders().getJSONArray("items"), found.getLong("id")) != null) throw IOException("Probe cleanup not yet confirmed")
            }
            notes.removeMeta("pending_probe")
            report("probe_recovered", "Interrupted capability test reconciled")
            return
        }
        if (uncertain) throw IOException("Interrupted probe changed on the watch. Inspect or remove that test item before continuing.")
        val missing = p.optInt("missing_reads", 0) + 1
        if (missing < 2) {
            nextReadAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            p.put("missing_reads", missing)
            notes.meta("pending_probe", p.toString())
            report("checking_probe", "Confirming the interrupted test did not persist")
            return
        }
        notes.removeMeta("pending_probe")
        report("probe_recovered", "Interrupted test left no watch item; it can be retried")
    }

    private fun mutate(intent: JSONObject, before: JSONArray) {
        intent.put("before", before)
        notes.meta("pending_write", intent.toString())
        report("syncing", intent.getString("kind") + " watch note")
        when (intent.getString("kind")) {
            "create" -> {
                val d = intent.getJSONObject("desired")
                val id = watch.createSilent(d.getString("title"), d.getLong("modified_second"))
                intent.put("ack_id", id)
                notes.meta("pending_write", intent.toString())
            }
            "edit" -> {
                val d = intent.getJSONObject("desired")
                watch.editSilent(intent.getLong("id"), d.getString("title"), d.getLong("modified_second"))
            }
            else -> watch.deleteReminder(intent.getLong("id"))
        }
        val after = watch.reminders()
        notes.meta("last_watch_snapshot", after.toString())
        val items = after.getJSONArray("items")
        recover(intent, items)
        val applied = when (intent.getString("kind")) {
            "create" -> notes.get(intent.getString("note_id"))!!.let { n -> !n.isNull("watch_id") && matches(byId(items, n.getLong("watch_id")), intent.getJSONObject("desired")) }
            "edit" -> matches(byId(items, intent.getLong("id")), intent.getJSONObject("desired"))
            else -> byId(items, intent.getLong("id")) == null
        }
        if (!applied) throw IOException("The watch did not confirm a note change. Sync again to check it.")
        report("synced", "Watch write verified")
    }

    private fun recover(p: JSONObject, items: JSONArray) {
        val kind = p.getString("kind")
        val nid = p.getString("note_id")
        val note = notes.get(nid) ?: throw IOException("Pending watch write refers to a missing phone note")
        if (kind == "create") {
            var match: JSONObject? = null
            for (i in 0 until items.length()) {
                val r = items.getJSONObject(i)
                if (matches(r, p.getJSONObject("desired"))) {
                    if (match != null) throw IOException("Ambiguous watch note; sync paused")
                    match = r
                }
            }
            if (match != null) {
                notes.setWatch(nid, match.getLong("id"), identity(match).toString(), "synced")
                notes.removeMeta("pending_write")
                return
            }
            val before = p.getJSONArray("before")
            var unexpected: JSONObject? = null
            for (i in 0 until items.length()) {
                val r = items.getJSONObject(i)
                if (byId(before, r.getLong("id")) == null && r.getString("title") == p.getJSONObject("desired").getString("title")) {
                    if (unexpected != null) throw IOException("Ambiguous unverified write; sync paused")
                    unexpected = r
                }
            }
            if (unexpected != null) throw IOException("Watch changed the no-alert write; sync paused for inspection")
            val count = p.optInt("missing_reads", 0) + 1
            if (count < 2) {
                // A lagging list after a lost ACK must not permit a second create in the same instant.
                nextReadAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
                p.put("missing_reads", count)
                notes.meta("pending_write", p.toString())
                return
            }
            notes.setWatch(nid, null, null, "not_sent")
            notes.removeMeta("pending_write")
            return
        }
        val r = byId(items, p.getLong("id"))
        if (kind == "delete" && r == null) {
            notes.setWatch(nid, null, null, if (note.getBoolean("done")) "completed" else "not_sent")
            notes.removeMeta("pending_write")
            return
        }
        if (kind == "edit" && matches(r, p.getJSONObject("desired"))) {
            notes.setWatch(nid, r!!.getLong("id"), identity(r).toString(), "synced")
            notes.removeMeta("pending_write")
            return
        }
        if (matches(r, p.getJSONObject("old"))) {
            notes.removeMeta("pending_write")
            return
        }
        val watchId = if (note.isNull("watch_id")) null else note.getLong("watch_id")
        // Same call as before: a null fallback, which Android's org.json accepts despite its annotation.
        @Suppress("NULLABILITY_MISMATCH_BASED_ON_JAVA_ANNOTATIONS")
        val fingerprint: String? = note.optString("watch_fingerprint", null)
        notes.setWatch(nid, watchId, fingerprint, "watch_changed")
        notes.removeMeta("pending_write")
    }

    private fun report(state: String, message: String) {
        val at = System.currentTimeMillis()
        val old = notes.meta("sync_report")?.let { JSONObject(it) }
        if (old == null || old.getString("state") != state || old.optString("message") != message) {
            notes.meta("sync_report", JSONObject().put("state", state).put("message", message).put("at", at).toString())
        }
        reportedAt = at
    }

    companion object {
        private val FRESH = TimeUnit.SECONDS.toNanos(15)
        private val ASKED = TimeUnit.MINUTES.toNanos(1)
        private val BACKSTOP = TimeUnit.MINUTES.toNanos(5)

        @JvmStatic
        fun identity(r: JSONObject): JSONObject =
            JSONObject()
                .put("title", r.getString("title"))
                .put("repeat_mode", r.getInt("repeat_mode"))
                .put("source", r.getInt("source"))
                .put("completion_status", r.getInt("completion_status"))
                .put("modified_second", r.getLong("modified_second"))

        /** Innermost cause, whose message is what callers report. */
        fun rootCause(e: Throwable): Throwable {
            var cause = e
            while (cause.cause != null) {
                cause = cause.cause!!
            }
            return cause
        }

        private fun sameIdentity(r: JSONObject?, f: JSONObject): Boolean =
            r != null &&
                r.getInt("repeat_mode") == f.getInt("repeat_mode") &&
                r.getString("title") == f.getString("title") &&
                r.getLong("modified_second") == f.getLong("modified_second") &&
                r.getInt("source") == f.optInt("source", 1)

        internal fun matches(r: JSONObject?, f: JSONObject): Boolean =
            r != null && r.getInt("repeat_mode") == 15 && f.getInt("repeat_mode") == 15 && sameIdentity(r, f)

        internal fun completedFrom(r: JSONObject?, f: JSONObject): Boolean =
            r != null &&
                r.getInt("completion_status") == 2 &&
                f.optInt("completion_status", 1) == 1 &&
                r.getInt("repeat_mode") == 15 &&
                f.getInt("repeat_mode") == 15 &&
                r.getString("title") == f.getString("title") &&
                r.getInt("source") == f.optInt("source", 1) &&
                r.getLong("modified_second") >= f.getLong("modified_second")

        private fun byId(items: JSONArray, id: Long): JSONObject? {
            for (i in 0 until items.length()) {
                val r = items.getJSONObject(i)
                if (r.getLong("id") == id) return r
            }
            return null
        }
    }
}
