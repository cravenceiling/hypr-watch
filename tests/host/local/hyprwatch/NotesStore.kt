package local.hyprwatch

import org.json.JSONArray
import org.json.JSONObject

/** In-memory host stand-in for the SQLite store, compiled with the real NotesSync. */
class NotesStore {
    val records = LinkedHashMap<String, JSONObject>()
    val metadata = HashMap<String, String>()

    /** Makes listSyncable() return every note, as list() did for the sync cycle before it existed. */
    var listAll = false
    var writes = 0
    var listed = 0

    @Synchronized
    fun list(): JSONArray {
        val a = JSONArray()
        for (n in records.values) {
            a.put(JSONObject(n.toString()))
        }
        return a
    }

    /** Same rows as the SQLite store's WHERE watch_id IS NOT NULL OR (watch_enabled<>0 AND done=0). */
    @Synchronized
    fun listSyncable(): JSONArray {
        val a = JSONArray()
        for (n in records.values) {
            if (listAll || !n.isNull("watch_id") || n.getBoolean("watch_enabled") && !n.getBoolean("done")) a.put(JSONObject(n.toString()))
        }
        listed += a.length()
        return a
    }

    @Synchronized
    fun get(id: String): JSONObject? = records[id]?.let { JSONObject(it.toString()) }

    @Synchronized
    fun save(id: String, input: JSONObject): JSONObject? {
        writes++
        val n = records[id]!!
        for (k in input.keySet()) {
            n.put(k, input.get(k))
        }
        return get(id)
    }

    @Synchronized
    fun setWatch(id: String, wid: Long?, f: String?, s: String) {
        writes++
        val n = records[id]!!
        n.put("watch_id", wid ?: JSONObject.NULL).put("watch_fingerprint", f ?: JSONObject.NULL).put("watch_state", s)
    }

    @Synchronized
    fun meta(k: String, v: String) {
        writes++
        metadata[k] = v
    }

    @Synchronized
    fun meta(k: String): String? = metadata[k]

    @Synchronized
    fun removeMeta(k: String) {
        writes++
        metadata.remove(k)
    }
}
