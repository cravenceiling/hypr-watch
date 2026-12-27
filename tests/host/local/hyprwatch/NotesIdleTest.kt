package local.hyprwatch

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** The real 15 s scheduler with the screen off: a 5 minute backstop, and fresh reads for the screen and API callers. */
object NotesIdleTest {
    @JvmStatic
    fun main(args: Array<String>) {
        val notes = NotesStore()
        notes.meta("silent_notes_supported", "true")
        for (id in listOf("a", "b")) notes.records[id] = note(id)
        val reads = AtomicInteger()
        val watch = WatchConnection()
        // The stub copies its list through toString() on every reminders() call.
        watch.items = object : JSONArray() {
            override fun toString(): String {
                reads.incrementAndGet()
                return super.toString()
            }
        }
        val start = System.nanoTime()
        val sync = NotesSync(notes, watch)
        fun age(field: String, seconds: Long) = age(sync, field, seconds)
        fun sleepUntil(second: Long) = Thread.sleep(maxOf(0, TimeUnit.SECONDS.toMillis(second) - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)))
        try {
            sync.sync().get(5, TimeUnit.SECONDS)
            check(watch.creates == 2 && watch.items.length() == 2)
            sync.screen(false)
            // Backstop due 10 s from now: of the ticks at about 3 s and 18 s, only the second reads.
            age("readAt", 290)
            var before = reads.get()
            sleepUntil(20)
            check(reads.get() - before == 1) { "screen off, idle 20 s: ${reads.get() - before} reads, expected 1" }

            age("readAt", 16)
            before = reads.get()
            repeat(100) {
                sync.screen(true)
                sync.screen(false)
            }
            Thread.sleep(500)
            check(reads.get() - before in 1..2) { "100 quick screen toggles: ${reads.get() - before} reads" }

            age("readAt", 16)
            watch.items.getJSONObject(0).put("completion_status", 2).put("modified_second", watch.items.getJSONObject(0).getLong("modified_second") + 5)
            sync.fresh()
            check(notes.get("a")!!.getBoolean("done")) { "an API read with the screen off missed a wrist completion" }
            check(notes.get("a")!!.getString("watch_state") == "completed" && notes.get("a")!!.isNull("watch_id"))
            check(watch.deletes == 1 && watch.items.length() == 1)
            before = reads.get()
            sync.fresh()
            check(reads.get() == before) { "a second API read within 15 s read the watch again" }
            age("readAt", 16)
            sync.fresh()
            check(reads.get() - before == 1) { "an API read 16 s after the last read did not read the watch" }

            // A phone-side batch with the screen off keeps the 15 s cycle until it is done.
            age("askedAt", 120)
            notes.records["c"] = note("c")
            notes.records["d"] = note("d")
            sync.request()
            Thread.sleep(500)
            check(watch.creates == 3)
            sleepUntil(36)
            check(watch.creates == 4 && notes.get("d")!!.getString("watch_state") == "synced") { "second note of a batch: ${watch.creates} creates" }
            println("Notes poll with the screen off: backstop, screen toggles, API freshness and a batch checked")
        } finally {
            sync.shutdown()
        }
        lostAckWithScreenOff()
        hungLinkSharesOneRead()
        for (routeReadsFirst in listOf(true, false)) writesAfterWristChange(routeReadsFirst)
        println("Notes poll with the screen off: lost ACK, hung link, delete and reopen after a wrist completion checked")
    }

    /** Screen off and nobody asking: a lost create ACK is reconciled on the next tick, not 5 minutes later. */
    private fun lostAckWithScreenOff() {
        val (notes, watch, sync) = converged()
        try {
            sync.screen(false)
            notes.records["n"] = note("n")
            watch.loseCreate = true
            sync.request()
            Thread.sleep(500)
            check(notes.meta("pending_write") != null && watch.creates == 2)
            val t0 = System.nanoTime()
            while (notes.meta("pending_write") != null && System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(20)) Thread.sleep(100)
            check(notes.meta("pending_write") == null && notes.get("n")!!.getString("watch_state") == "synced") { "lost ACK with the screen off: still pending after 20 s" }
            check(watch.creates == 2 && watch.items.length() == 2)
        } finally {
            sync.shutdown()
        }
    }

    /** API callers share one read: while each read hangs 6 s and fails, a second caller does not queue another. */
    private fun hungLinkSharesOneRead() {
        val reads = AtomicInteger()
        val hung = AtomicBoolean(false)
        val notes = NotesStore()
        notes.meta("silent_notes_supported", "true")
        notes.records["a"] = note("a")
        val watch = WatchConnection()
        watch.items = object : JSONArray() {
            override fun toString(): String {
                reads.incrementAndGet()
                if (hung.get()) {
                    Thread.sleep(6_000)
                    throw IllegalStateException("Simulated hung link")
                }
                return super.toString()
            }
        }
        val sync = NotesSync(notes, watch)
        try {
            sync.sync().get(5, TimeUnit.SECONDS)
            // The converge reads 3 times; the 4th is the timer's first tick (3 s), and the next is 15 s away.
            while (reads.get() < 4) Thread.sleep(20)
            hung.set(true)
            age(sync, "readAt", 20)
            val before = reads.get()
            val t0 = System.nanoTime()
            sync.fresh()
            check(System.nanoTime() - t0 < TimeUnit.MILLISECONDS.toNanos(5_900)) { "an API read waited past its 5 s bound" }
            sync.fresh()
            Thread.sleep(500)
            check(reads.get() - before == 1) { "two API reads on a hung link: ${reads.get() - before} watch reads, expected 1" }
        } finally {
            sync.shutdown()
        }
    }

    /**
     * The PATCH and DELETE routes call fresh() first; [routeReadsFirst] false is the order before, as a control.
     * Screen off for a while, then a wrist completion: a delete must not see the stale watch id, and a reopen must stick.
     */
    private fun writesAfterWristChange(routeReadsFirst: Boolean) {
        var (notes, watch, sync) = converged()
        try {
            sync.screen(false)
            age(sync, "readAt", 20)
            complete(watch)
            if (routeReadsFirst) sync.fresh()
            val refused = try {
                synchronized(notes) { SyncGuards.requireDeletable(notes.get("a")!!, notes.meta("pending_write"), notes.meta("pending_probe")) }
                null
            } catch (e: IllegalArgumentException) {
                e.message
            }
            check(refused == if (routeReadsFirst) null else "Remove this note from the watch before deleting it") { "delete after a wrist completion: $refused" }
        } finally {
            sync.shutdown()
        }
        converged().let { notes = it.first; watch = it.second; sync = it.third }
        try {
            sync.screen(false)
            age(sync, "readAt", 20)
            complete(watch)
            if (routeReadsFirst) sync.fresh()
            notes.save("a", JSONObject().put("done", false))
            sync.request()
            Thread.sleep(1_000)
            if (routeReadsFirst) {
                check(!notes.get("a")!!.getBoolean("done") && notes.get("a")!!.getString("watch_state") == "synced") { "a reopen after a wrist completion did not stick" }
                check(watch.deletes == 1 && watch.creates == 2 && watch.items.length() == 1)
            } else {
                check(notes.get("a")!!.getBoolean("done"))
            }
        } finally {
            sync.shutdown()
        }
    }

    private fun converged(): Triple<NotesStore, WatchConnection, NotesSync> {
        val notes = NotesStore()
        notes.meta("silent_notes_supported", "true")
        notes.records["a"] = note("a")
        val watch = WatchConnection()
        val sync = NotesSync(notes, watch)
        sync.sync().get(5, TimeUnit.SECONDS)
        check(watch.creates == 1 && notes.get("a")!!.getString("watch_state") == "synced")
        return Triple(notes, watch, sync)
    }

    private fun complete(watch: WatchConnection) {
        val item = watch.items.getJSONObject(0)
        item.put("completion_status", 2).put("modified_second", item.getLong("modified_second") + 5)
    }

    private fun age(sync: NotesSync, field: String, seconds: Long) =
        NotesSync::class.java.getDeclaredField(field).apply { isAccessible = true }.setLong(sync, System.nanoTime() - TimeUnit.SECONDS.toNanos(seconds))

    private fun note(id: String): JSONObject =
        JSONObject().put("id", id).put("title", id).put("body", "Full note").put("watch_title", id)
            .put("watch_enabled", true).put("done", false).put("watch_id", JSONObject.NULL)
            .put("watch_fingerprint", JSONObject.NULL).put("watch_state", "not_sent")
}
