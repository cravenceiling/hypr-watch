package local.hyprwatch

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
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
        fun age(field: String, seconds: Long) =
            NotesSync::class.java.getDeclaredField(field).apply { isAccessible = true }.setLong(sync, System.nanoTime() - TimeUnit.SECONDS.toNanos(seconds))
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
    }

    private fun note(id: String): JSONObject =
        JSONObject().put("id", id).put("title", id).put("body", "Full note").put("watch_title", id)
            .put("watch_enabled", true).put("done", false).put("watch_id", JSONObject.NULL)
            .put("watch_fingerprint", JSONObject.NULL).put("watch_state", "not_sent")
}
