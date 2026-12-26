package local.hyprwatch

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/** Compiles the production NotesStore against a JDBC-backed Android database contract. */
object NotesStoreTest {
    @JvmStatic
    fun main(args: Array<String>) {
        NotesStore(Context()).use { store ->
            check(store.count() == 0)
            val (emptyTag, empty) = store.list(null)
            check(empty!!.length() == 0)
            check(store.list(emptyTag).second == null)
            val note = store.save(null, JSONObject().put("title", "Milk").put("body", "Two cartons"))!!
            val id = note.getString("id")
            check(store.count() == 1)
            var tag = store.list(emptyTag).also { check(it.first != emptyTag && it.second!!.length() == 1) }.first
            val first = exchange(store, null)
            check(first.startsWith("HTTP/1.1 200 OK\r\n"))
            check(first.contains("\r\nETag: $tag\r\n"))
            check(JSONObject(first.substringAfter("\r\n\r\n")).getJSONArray("notes").getJSONObject(0).getString("title") == "Milk")
            val same = exchange(store, tag)
            check(same.startsWith("HTTP/1.1 304 Not Modified\r\n"))
            check(same.substringAfter("\r\n\r\n") == "")
            check(!same.contains("Content-Length:") && !same.contains("Content-Type:"))
            check(store.list("W/$tag").second == null)
            check(store.list("\"other\", $tag").second == null)
            check(store.list("*").second == null)
            store.save(id, JSONObject().put("title", "Bread"))
            val edited = exchange(store, tag)
            check(edited.startsWith("HTTP/1.1 200 OK\r\n"))
            check(JSONObject(edited.substringAfter("\r\n\r\n")).getJSONArray("notes").getJSONObject(0).getString("title") == "Bread")
            tag = store.list(tag).also { check(it.second != null) }.first
            store.save(id, JSONObject().put("done", true))
            tag = store.list(tag).also { check(it.first != tag && it.second!!.getJSONObject(0).getBoolean("done")) }.first
            check(store.count() == 1)
            val updated = store.get(id)!!.getLong("updated_at")
            store.setWatch(id, 7L, "fingerprint", "synced")
            tag = store.list(tag).also { check(it.first != tag && it.second!!.getJSONObject(0).getString("watch_state") == "synced") }.first
            check(store.get(id)!!.getLong("updated_at") == updated)
            store.setWatch(id, null, null, "removed_on_watch")
            tag = store.list(tag).also { check(it.first != tag && it.second!!.getJSONObject(0).isNull("watch_id")) }.first
            store.markDone(id)
            tag = store.list(tag).also { check(it.first != tag && it.second!!.getJSONObject(0).getString("watch_state") == "completed_on_watch") }.first
            store.meta("sync_report", "changed")
            check(store.list(tag).second == null)
            store.removeMeta("sync_report")
            check(store.list(tag).second == null)
            try {
                store.save(id, JSONObject().put("title", ""))
                error("Expected invalid title")
            } catch (_: IllegalArgumentException) {
            }
            check(store.list(tag).second == null)
            store.delete(id)
            check(store.count() == 0)
            check(store.list(tag).let { it.first != tag && it.second!!.length() == 0 })
            val snapshot = store.list(null)
            store.save(null, JSONObject().put("title", "Later"))
            check(snapshot.second!!.length() == 0 && store.list(snapshot.first).second!!.length() == 1)
            NotesStore(Context()).use { restarted -> check(restarted.list(null).first != emptyTag) }
        }
        println("Notes store: count, 200/304/200, all note writes and restart passed")
    }

    private fun exchange(store: NotesStore, validator: String?): String {
        val (etag, list) = store.list(validator)
        val out = ByteArrayOutputStream()
        if (list == null) Http.respond(out, 304, null, ByteArray(0), etag)
        else Http.respond(out, 200, "application/json", JSONObject().put("notes", list).toString().toByteArray(Charsets.UTF_8), etag)
        return out.toString(Charsets.UTF_8.name())
    }
}
