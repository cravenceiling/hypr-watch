package local.hyprwatch

import org.json.JSONArray
import org.json.JSONObject

/** The cycle lists only notes it can act on; on a mixed account it must send and store exactly what listing every note did. */
object NotesListTest {
    private var passed = 0

    private fun check(b: Boolean, label: String) {
        if (!b) throw AssertionError(label)
        passed++
    }

    private class Run(val notes: NotesStore, val watch: WatchConnection, val sync: NotesSync) {
        val cycle = NotesSync::class.java.getDeclaredMethod("cycle").apply { isAccessible = true }

        fun cycle(): String =
            try {
                cycle.invoke(sync).toString()
            } catch (e: java.lang.reflect.InvocationTargetException) {
                "error: " + NotesSync.rootCause(e).message
            }
    }

    private fun item(id: Long, title: String, second: Long, status: Int = 1): JSONObject =
        WatchConnection.item(id, title, second).put("completion_status", status)

    private fun account(listAll: Boolean): Run {
        val notes = NotesStore()
        notes.listAll = listAll
        notes.meta("silent_notes_supported", "true")
        // Every write second is the previous one plus one, so both runs choose the same values.
        notes.meta("last_write_second", "4000000000")
        val watch = WatchConnection()
        watch.capacity = 7
        watch.items = JSONArray()
            .put(item(1, "Linked", 101))
            .put(item(2, "Done on phone", 102))
            .put(item(3, "Turned off", 103))
            .put(item(4, "Both watch", 140))
            .put(item(5, "Phone edit", 105))
            .put(item(6, "Completed", 160, 2))
            .put(item(7, "Deleted note", 107))
            .put(item(0, "Old title", 100))
        fun note(id: String, title: String, enabled: Boolean, done: Boolean, watchId: Long?, fingerprint: JSONObject?, state: String) {
            notes.records[id] = JSONObject().put("id", id).put("title", "Phone $id").put("body", "Body of $id")
                .put("watch_title", title).put("watch_enabled", enabled).put("done", done)
                .put("watch_id", watchId ?: JSONObject.NULL).put("watch_fingerprint", fingerprint?.toString() ?: JSONObject.NULL)
                .put("watch_state", state).put("updated_at", 1000)
        }
        fun phoneOnly(i: Int) = note("phone$i", "Phone $i", false, i % 3 == 0, null, null, listOf("not_sent", "removed_on_watch", "completed")[i % 3])
        phoneOnly(0)
        note("linked", "Linked", true, false, 1, NotesSync.identity(item(1, "Linked", 101)), "synced")
        phoneOnly(1)
        note("wanted", "Wanted", true, false, null, null, "not_sent")
        note("done", "Done", true, true, null, null, "completed")
        phoneOnly(2)
        note("doneLinked", "Done on phone", true, true, 2, NotesSync.identity(item(2, "Done on phone", 102)), "synced")
        note("off", "Turned off", false, false, 3, NotesSync.identity(item(3, "Turned off", 103)), "synced")
        note("missing", "Missing", true, false, 9, NotesSync.identity(item(9, "Missing", 109)), "synced")
        note("both", "Both phone", true, false, 4, NotesSync.identity(item(4, "Both", 104)), "synced")
        note("phoneEdit", "Phone edit new", true, false, 5, NotesSync.identity(item(5, "Phone edit", 105)), "synced")
        note("completed", "Completed", true, false, 6, NotesSync.identity(item(6, "Completed", 106)), "synced")
        note("noTitle", "", true, false, null, null, "not_sent")
        note("linkedNoTitle", "", true, false, 0, NotesSync.identity(item(0, "Old title", 100)), "synced")
        note("flagged", "Flagged", true, false, null, null, "watch_changed")
        note("doneOff", "Done off", false, true, null, null, "removed_on_watch")
        note("wanted2", "Wanted 2", true, false, null, null, "not_sent")
        phoneOnly(3)
        note("wanted3", "Wanted 3", true, false, null, null, "not_sent")
        for (i in 4 until 40) phoneOnly(i)
        val sync = NotesSync(notes, watch)
        sync.shutdown()
        return Run(notes, watch, sync)
    }

    private fun drive(r: Run): List<String> {
        val trace = ArrayList<String>()
        repeat(12) {
            val result = r.cycle()
            trace.add("$result ${r.watch.log}")
        }
        return trace
    }

    private fun state(r: Run): String {
        val meta = HashMap(r.notes.metadata)
        meta["sync_report"] = JSONObject(meta["sync_report"]!!).apply { remove("at") }.toString()
        return r.notes.records.values.joinToString("\n") + "\n" + meta.toSortedMap() + "\n" + r.watch.items
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val all = account(listAll = true)
        val syncable = account(listAll = false)
        val allTrace = drive(all)
        val syncableTrace = drive(syncable)
        check(allTrace == syncableTrace, "Same watch commands and cycle results:\n$allTrace\n$syncableTrace")
        check(state(all) == state(syncable), "Same final notes, metadata and watch:\n${state(all)}\n${state(syncable)}")
        check(
            syncable.watch.log == listOf(
                "delete 2",
                "delete 3",
                "create Wanted 4000000001",
                "edit 5 Phone edit new 4000000002",
                "delete 6",
                "create Wanted 2 4000000003",
            ),
            "Commands: ${syncable.watch.log}",
        )
        fun note(id: String) = syncable.notes.records[id]!!
        check(note("linked").getString("watch_state") == "synced" && note("linked").getLong("watch_id") == 1L, "Linked note stays synced")
        check(note("wanted").getString("watch_state") == "synced" && note("wanted").getLong("watch_id") == 8L, "Wanted note created once the watch had room")
        check(note("wanted2").getLong("watch_id") == 9L && note("wanted3").isNull("watch_id") && note("wanted3").getString("watch_state") == "watch_full", "Last wanted note waits for room")
        check(note("doneLinked").isNull("watch_id") && note("doneLinked").getString("watch_state") == "completed", "Phone-done note removed from the watch")
        check(note("off").isNull("watch_id") && note("off").getString("watch_state") == "not_sent", "Turned-off note removed from the watch")
        check(note("missing").isNull("watch_id") && note("missing").getString("watch_state") == "removed_on_watch" && !note("missing").getBoolean("watch_enabled"), "Missing note confirmed removed")
        check(note("both").getLong("watch_id") == 4L && note("both").getString("watch_state") == "watch_changed", "Note edited on both sides is flagged, not overwritten")
        check(note("phoneEdit").getString("watch_state") == "synced", "Phone edit sent")
        check(note("completed").getBoolean("done") && note("completed").isNull("watch_id") && note("completed").getString("watch_state") == "completed", "Watch completion adopted")
        check(note("noTitle").getString("watch_state") == "watch_full" && note("flagged").getString("watch_state") == "watch_changed", "Untitled note waits for room, flagged note is skipped")
        check(note("linkedNoTitle").getString("watch_state") == "needs_watch_title" && note("linkedNoTitle").getLong("watch_id") == 0L, "Linked untitled note waits for a title")
        check(note("done").getString("watch_state") == "completed" && note("doneOff").getString("watch_state") == "removed_on_watch", "Done notes untouched")
        check(note("phone4").getString("watch_state") == "removed_on_watch" && note("phone4").isNull("watch_id"), "Phone-only notes untouched")
        check(syncable.watch.items.length() == 7 && syncable.watch.items.toString().contains("Deleted note"), "Unlinked watch item left alone")

        // Converged: one more idle cycle lists the 9 linked or wanted notes, writes nothing, and still reports a fresh check.
        val writes = syncable.notes.writes
        val listed = syncable.notes.listed
        val reportedAt = JSONObject(syncable.notes.meta("sync_report")!!).getLong("at")
        Thread.sleep(5)
        check(syncable.cycle() == "true", "Idle cycle finishes")
        check(syncable.notes.writes == writes, "Idle cycle commits nothing: ${syncable.notes.writes - writes} writes")
        check(syncable.notes.listed - listed == 9, "Idle cycle lists 9 notes, not ${syncable.notes.listed - listed}")
        check(JSONObject(syncable.notes.meta("sync_report")!!).getLong("at") == reportedAt, "Unchanged report not rewritten")
        val status = syncable.sync.status()
        check(status.getString("state") == "up_to_date" && status.getString("message") == "9 active notes checked", "Status: $status")
        check(status.getLong("at") > reportedAt, "Status shows the latest check time")

        // Same state, new message: a phone-only note turned on waits for room, so the count changes without a watch write.
        syncable.notes.records["phone4"]!!.put("watch_enabled", true)
        check(syncable.cycle() == "true", "Cycle with one more waiting note finishes")
        check(note("phone4").getString("watch_state") == "watch_full", "Newly wanted note waits for room")
        val changed = JSONObject(syncable.notes.meta("sync_report")!!)
        check(changed.getString("state") == "up_to_date" && changed.getString("message") == "10 active notes checked", "Changed count reported: $changed")
        val allListed = all.notes.listed
        all.cycle()
        check(all.notes.listed - allListed == 55, "Listing every note reads all 55, not ${all.notes.listed - allListed}")
        println("Notes sync listing: $passed assertions passed")
    }
}
