package local.hyprwatch

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayInputStream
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
            check(same.contains("\r\nETag: $tag\r\n"))
            check(exchange(store, "W/$tag").startsWith("HTTP/1.1 304 Not Modified\r\n"))
            check(exchange(store, "\"stale\"").startsWith("HTTP/1.1 200 OK\r\n"))
            try {
                exchange(store, tag, mapOf("transfer-encoding" to "chunked"))
                error("Expected a chunked request to be refused")
            } catch (e: Http.Failure) {
                check(e.status == 411)
            }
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
            val current = store.list(null).first
            store.close()
            val failed = exchange(store, "\"stale\"")
            check(failed.startsWith("HTTP/1.1 503 Error\r\n"))
            check(!failed.contains("ETag:"))
            check(JSONObject(failed.substringAfter("\r\n\r\n")).getString("error") == "Notes database is closed")
            check(exchange(store, current).startsWith("HTTP/1.1 304 Not Modified\r\n"))
        }
        println("Notes store: count, 200/304/200 route, 411 and 503 errors, all note writes and restart passed")
    }

    /** Runs the production GET /api/notes route; [validator] goes in If-None-Match. */
    private fun exchange(store: NotesStore, validator: String?, headers: Map<String, String> = emptyMap()): String {
        val head = Http.Head("GET", "/api/notes", if (validator == null) headers else headers + ("if-none-match" to validator))
        val out = ByteArrayOutputStream()
        Http.notes(head, ByteArrayInputStream(ByteArray(0)), out, store::list)
        return out.toString(Charsets.UTF_8.name())
    }
}
