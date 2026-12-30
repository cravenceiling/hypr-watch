package local.hyprwatch

import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

object NotesConnectTest {
    @JvmStatic
    fun main(args: Array<String>) {
        val notes = NotesStore()
        notes.meta("silent_notes_supported", "true")
        val original = WatchConnection.item(7, "Original", 12)
        notes.records["note"] = JSONObject().put("id", "note").put("body", "Full note stays on the phone")
            .put("watch_title", "Offline edit").put("watch_enabled", true).put("done", false)
            .put("watch_id", 7).put("watch_fingerprint", NotesSync.identity(original).toString()).put("watch_state", "synced")
        val watch = WatchConnection().apply { state = "connecting"; items.put(original) }
        val sync = NotesSync(notes, watch)
        // Hold the automatic tick so only authentication or an edit request can deliver this change.
        val field = NotesSync::class.java.getDeclaredField("worker").apply { isAccessible = true }
        (field.get(sync) as java.util.concurrent.ScheduledExecutorService).shutdownNow()
        val worker = ScheduledThreadPoolExecutor(1)
        field.set(sync, worker)
        val reading = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        val reads = AtomicInteger()
        watch.beforeReminders = {
            reads.incrementAndGet()
            maximum.accumulateAndGet(active.incrementAndGet(), ::maxOf)
            reading.countDown()
            check(resume.await(5, TimeUnit.SECONDS))
            active.decrementAndGet()
        }
        try {
            sync.request()
            try {
                sync.sync().get(5, TimeUnit.SECONDS)
                error("Notes sync ran before authentication")
            } catch (e: ExecutionException) {
                check(NotesSync.rootCause(e).message == "Watch disconnected during notes sync")
            }
            check(watch.edits == 0 && reading.count == 1L)
            watch.authenticate()
            check(reading.await(5, TimeUnit.SECONDS)) { "Authentication did not deliver the pending edit before the next timer tick" }
            repeat(20) { sync.request() }
            resume.countDown()
            worker.submit {}.get(5, TimeUnit.SECONDS)
            check(watch.edits == 1 && watch.creates == 0 && watch.deletes == 0)
            check(watch.items.getJSONObject(0).getLong("id") == 7L)
            check(watch.items.getJSONObject(0).getString("title") == "Offline edit")
            check(notes.get("note")!!.getString("body") == "Full note stays on the phone")
            check(notes.get("note")!!.getString("watch_state") == "synced")
            check(maximum.get() == 1)
            check(reads.get() == 3)

            watch.state = "connecting"
            notes.save("note", JSONObject().put("watch_title", "Second offline edit"))
            watch.authenticate()
            worker.submit {}.get(5, TimeUnit.SECONDS)
            check(watch.items.getJSONObject(0).getString("title") == "Second offline edit" && watch.edits == 2)

            val busy = CountDownLatch(1)
            val release = CountDownLatch(1)
            worker.execute { busy.countDown(); release.await(5, TimeUnit.SECONDS) }
            check(busy.await(5, TimeUnit.SECONDS))
            notes.save("note", JSONObject().put("watch_title", "Edit after drop"))
            watch.authenticate()
            watch.state = "connecting"
            release.countDown()
            worker.submit {}.get(5, TimeUnit.SECONDS)
            check(watch.edits == 2 && watch.items.getJSONObject(0).getString("title") == "Second offline edit")
            watch.authenticate()
            worker.submit {}.get(5, TimeUnit.SECONDS)
            check(watch.edits == 3 && watch.items.getJSONObject(0).getString("title") == "Edit after drop")
            notes.meta("silent_notes_supported", "false")
            notes.save("note", JSONObject().put("watch_title", "Unverified mode"))
            watch.authenticate()
            worker.submit {}.get(5, TimeUnit.SECONDS)
            check(watch.edits == 3 && watch.items.getJSONObject(0).getString("title") == "Edit after drop")
            println("Notes after authentication: immediate edit, ready link, serialized requests, repeated reconnect, queued drop, capability check")
        } finally {
            resume.countDown()
            sync.shutdown()
        }
    }
}
