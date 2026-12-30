package android.content

class Context

class ContentValues : LinkedHashMap<String, Any?>() {
    fun putNull(key: String) {
        put(key, null)
    }
}
