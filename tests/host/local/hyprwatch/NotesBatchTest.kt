package local.hyprwatch

import org.json.JSONObject
import java.util.concurrent.TimeUnit

object NotesBatchTest {
    @JvmStatic
    fun main(args: Array<String>) {
        val notes = NotesStore()
        val watch = WatchConnection()
        notes.meta("silent_notes_supported", "true")
        for (id in listOf("a", "b", "c")) {
            notes.records[id] = JSONObject().put("id", id).put("title", id).put("body", "Full note")
                .put("watch_title", id).put("watch_enabled", true).put("done", false)
                .put("watch_id", JSONObject.NULL).put("watch_fingerprint", JSONObject.NULL).put("watch_state", "not_sent")
        }
        val sync = NotesSync(notes, watch)
        try {
            sync.sync().get(5, TimeUnit.SECONDS)
            check(watch.creates == 3 && watch.items.length() == 3)
            check(notes.list().let { (0 until it.length()).all { i -> it.getJSONObject(i).getString("watch_state") == "synced" } })
            watch.items.remove(0)
            val beforeRemoval = System.nanoTime()
            sync.sync().get(20, TimeUnit.SECONDS)
            check(System.nanoTime() - beforeRemoval >= TimeUnit.SECONDS.toNanos(15))
            check(notes.get("a")!!.getString("watch_state") == "removed_on_watch")
            check(!notes.get("a")!!.getBoolean("watch_enabled"))
            notes.save("b", JSONObject().put("done", true))
            sync.sync().get(5, TimeUnit.SECONDS)
            check(watch.deletes == 1 && notes.get("b")!!.isNull("watch_id"))
            notes.save("b", JSONObject().put("done", false))
            watch.ignoreCreate = true
            val reason = try {
                sync.sync().get(5, TimeUnit.SECONDS)
                null
            } catch (e: java.util.concurrent.ExecutionException) { NotesSync.rootCause(e).message }
            check(reason == "The watch did not confirm a note change. Sync again to check it.")
            check(notes.meta("pending_write") != null)
            println("Notes batch via public sync: 7 assertions passed")
        } finally { sync.shutdown() }
        lostCreateWithLaggingList()
    }

    private fun lostCreateWithLaggingList() {
        val notes = NotesStore()
        notes.meta("silent_notes_supported", "true")
        notes.records["lag"] = JSONObject().put("id", "lag").put("watch_title", "Example")
            .put("watch_enabled", true).put("done", false).put("watch_id", JSONObject.NULL)
            .put("watch_fingerprint", JSONObject.NULL).put("watch_state", "not_sent")
        val watch = WatchConnection().apply { loseCreate = true; lagAfterCreateMs = 5_000 }
        val sync = NotesSync(notes, watch)
        try {
            val automatic = NotesSync::class.java.getDeclaredMethod("run", Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            automatic.invoke(sync, false)
            check(notes.meta("pending_write") != null && watch.creates == 1)
            try {
                sync.sync().get(20, TimeUnit.SECONDS)
            } finally {
                check(watch.creates == 1 && watch.items.length() == 1)
            }
            check(notes.get("lag")!!.getString("watch_state") == "synced" && notes.meta("pending_write") == null)
            println("Lost automatic create ACK and lagging watch list: no duplicate reminder")
        } finally { sync.shutdown() }
    }
}
