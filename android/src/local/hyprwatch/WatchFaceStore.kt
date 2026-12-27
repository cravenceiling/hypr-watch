package local.hyprwatch

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.Semaphore
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class StoreFace(
    val id: String,
    val name: String,
    val introduction: String,
    val previews: List<String>,
    val download: String,
    val md5: String,
    val size: Int,
) {
    fun json(): JSONObject = JSONObject().put("id", id).put("name", name)
        .put("introduction", introduction).put("size", size)
        .put("previews", JSONArray(previews.indices.map { "/api/watch-faces/catalog/$id/preview/$it" }))
}

/** The anonymous legacy store uses the US region. Its .bin is already unpacked. */
class WatchFaceStore(
    private val cache: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val firmware: () -> String? = { null },
    private val log: (String) -> Unit = { System.err.println(it) },
    private val get: (String, Int, (Int) -> Unit) -> ByteArray = { url, limit, progress -> http(url, limit, progress) },
) {
    data class Page(val faces: List<StoreFace>, val hasMore: Boolean)

    // Previews hold at most two of the three catalog slots, so list, detail and install calls always find one.
    private val images = Semaphore(2)
    private val catalog = Semaphore(3)

    /** A list page under its firmware key and cache time, so its previews need no detail call. */
    private class Listed(val version: String?, val at: Long, val faces: Map<String, StoreFace>)

    // The previous page too: after Load more, the earlier page's previews are often still queued.
    @Volatile private var listed: List<Listed> = emptyList()

    private var evictedAt = Long.MIN_VALUE

    init {
        cache.mkdirs()
        evict()
    }

    @Synchronized
    private fun evict() {
        val time = now()
        if (evictedAt != Long.MIN_VALUE && time - evictedAt in 0 until METADATA_TTL) return
        cache.listFiles()?.filter { time - it.lastModified() > (if (it.name.endsWith(".missing")) MISSING_TTL else IMAGE_TTL) }?.forEach { it.delete() }
        evictedAt = time
    }

    fun list(page: Int, size: Int): Page {
        require(page in 1..1000 && size in 1..40) { "Use page 1 to 1000 and size 1 to 40" }
        val version = version()
        val (body, at) = metadata("list-$page-$size", "list&page=$page&size=$size", version = version)
        val faces = parseList(body, log)
        listed = listOf(Listed(version, at, faces.take(40).associateBy { it.id })) + listed.take(1)
        return Page(faces, (data(body) as JSONArray).length() == size)
    }

    fun detail(id: String, refresh: Boolean = false): StoreFace {
        checkedId(id)
        evict()
        val missing = File(cache, "detail-$id.missing")
        if (fresh(missing, MISSING_TTL)) throw NotFound()
        try {
            return parseDetail(metadata("detail-$id", "detail&id=$id", refresh).first).also {
                if (it.id != id) throw IOException("The catalog returned another watch face")
            }
        } catch (e: NotFound) {
            save(missing, ByteArray(0))
            throw e
        }
    }

    private fun version(): String? = firmware()?.takeIf { it.isNotEmpty() }?.let { URLEncoder.encode(it, "UTF-8") }

    /** Returns the body and when it was cached; a copy read from disk keeps its original time. */
    private fun metadata(key: String, query: String, refresh: Boolean = false, version: String? = version()): Pair<String, Long> {
        evict()
        val file = File(cache, key + (version?.let { "-$it" } ?: "") + ".json")
        if (!refresh && fresh(file, METADATA_TTL)) return file.readText() to file.lastModified()
        return try {
            val url = "$BASE/${query.substringBefore('&')}?model=$MODEL" + query.substringAfter('&', "").let { if (it.isEmpty()) "" else "&$it" } + (version?.let { "&firmware_version=$it" } ?: "")
            val body = String(catalogGet(url), Charsets.UTF_8)
            try {
                if (key.startsWith("list-")) parseList(body, log) else parseDetail(body)
            } catch (e: JSONException) {
                throw IOException("The catalog returned invalid JSON", e)
            } catch (e: IllegalArgumentException) {
                throw IOException("The catalog returned invalid face details", e)
            }
            save(file, body.toByteArray(Charsets.UTF_8))
            body to file.lastModified()
        } catch (e: NotFound) {
            throw e
        } catch (e: IOException) {
            if (!refresh && file.isFile && now() - file.lastModified() < IMAGE_TTL) file.readText() to file.lastModified() else throw e
        }
    }

    fun image(path: String): ByteArray {
        val match = Regex("/api/watch-faces/catalog/([0-9]{1,20})/preview/([0-9]{1,2})").matchEntire(path)
            ?: throw IllegalArgumentException("Invalid watch face preview path")
        return image(match.groupValues[1], match.groupValues[2].toInt())
    }

    private fun image(id: String, index: Int): ByteArray {
        checkedId(id)
        require(index in 0..19) { "Invalid preview number" }
        evict()
        val file = File(cache, "preview-$id-$index.png")
        if (fresh(file, IMAGE_TTL)) return file.readBytes()
        if (!images.tryAcquire()) throw Http.Conflict("Another preview is loading; try again")
        val bytes = try {
            val version = version()
            val face = listed.firstNotNullOfOrNull { page ->
                page.faces[id]?.takeIf { page.version == version && now() - page.at in 0 until METADATA_TTL && index < it.previews.size }
            } ?: detail(id)
            val url = face.previews.getOrNull(index) ?: throw IllegalArgumentException("This face has no preview")
            require(imageAllowed(face, url)) { "Preview host is not in this face's catalog entry" }
            catalogGet(url)
        } finally {
            images.release()
        }
        if (bytes.size < 8 || !bytes.copyOfRange(0, 8).contentEquals(PNG)) throw IOException("The catalog preview is not a PNG image")
        save(file, bytes)
        return bytes
    }

    private fun catalogGet(url: String): ByteArray {
        // Catalog traffic has its own slots so slow Xiaomi calls cannot fill the HTTP pool.
        if (!catalog.tryAcquire(1, TimeUnit.SECONDS)) throw Http.Conflict("The watch face catalog is busy; try again")
        try {
            return get(url, 2_000_000) {}
        } finally {
            catalog.release()
        }
    }

    fun download(id: String, identified: (StoreFace) -> Unit = {}, progress: (Int) -> Unit): ByteArray {
        // Refresh signed URLs before a download; metadata cached yesterday may hold an expired URL.
        val face = detail(id, refresh = true)
        require(face.download.isNotEmpty() && face.md5.matches(Regex("[a-fA-F0-9]{32}")) && face.size in 1..WatchFacesFeature.MAX_FILE) { "This face has no installable download" }
        checkedAsset(face.download)
        identified(face)
        val bytes = get(face.download, face.size) { received -> progress((received * 100L / face.size).toInt().coerceAtMost(100)) }
        verify(bytes, face.size, face.md5)
        val parsed = WatchFacesFeature.parseFace(bytes)
        require(parsed.id == id) { "The downloaded face ID does not match the catalog" }
        return bytes
    }

    private fun fresh(file: File, ttl: Long): Boolean = file.isFile && now() - file.lastModified() in 0 until ttl

    private fun save(file: File, bytes: ByteArray) {
        val temp = File.createTempFile("face-", ".tmp", cache)
        try {
            temp.writeBytes(bytes)
            if (!temp.renameTo(file)) throw IOException("Could not cache the watch face")
            file.setLastModified(now())
        } finally {
            temp.delete()
        }
    }

    class NotFound : IOException("This watch face is not in the catalog")

    companion object {
        const val MODEL = "lchz.watch.n65agl"
        private const val BASE = "https://us.watch-appstore.iot.mi.com/api/watchface/prize"
        private const val METADATA_TTL = 6 * 60 * 60 * 1000L
        private const val MISSING_TTL = 24 * 60 * 60 * 1000L
        private const val IMAGE_TTL = 7 * 24 * 60 * 60 * 1000L
        private val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)

        fun checkedId(id: String): String = id.also { require(it.matches(Regex("[0-9]{1,20}"))) { "Watch face ids are 1 to 20 decimal digits" } }

        private fun data(body: String): Any {
            val root = try {
                JSONObject(body)
            } catch (e: StackOverflowError) {
                throw IOException("Catalog JSON nested too deeply")
            }
            if (root.optInt("code") == 404) throw NotFound()
            if (root.optInt("code") != 200) throw IOException("Xiaomi's watch face catalog is unavailable")
            return root.get("data")
        }

        fun parseList(body: String, log: (String) -> Unit = { System.err.println(it) }): List<StoreFace> {
            val list = data(body) as? JSONArray ?: throw IOException("The catalog returned an invalid face list")
            return (0 until list.length()).mapNotNull { index ->
                try {
                    parse(list.getJSONObject(index))
                } catch (e: JSONException) {
                    log("Skipping catalog entry $index: invalid fields")
                    null
                } catch (e: IllegalArgumentException) {
                    log("Skipping catalog entry $index: ${e.message}")
                    null
                }
            }
        }

        fun parseDetail(body: String): StoreFace {
            val value = data(body)
            if (value == JSONObject.NULL || value is JSONObject && value.length() == 0) throw NotFound()
            return parse(value as? JSONObject ?: throw IOException("The catalog returned invalid face details"))
        }

        private fun parse(o: JSONObject): StoreFace {
            val previews = mutableListOf<String>()
            o.optString("icon").takeIf { it.isNotEmpty() }?.let { previews.add(checkedAsset(it)) }
            val list = o.optJSONArray("icon_list") ?: JSONArray()
            for (i in 0 until minOf(list.length(), 20)) {
                val icon = list.optJSONObject(i)?.optString("icon") ?: (list.opt(i) as? String).orEmpty()
                if (icon.isNotEmpty()) previews.add(checkedAsset(icon))
            }
            val download = o.optString("config_file").takeIf { it.isNotEmpty() }?.let(::checkedAsset).orEmpty()
            return StoreFace(checkedId(o.getString("id")), o.optString("display_name", "Watch face"), o.optString("introduction"), previews.distinct().take(20), download, o.optString("file_hash"), o.optInt("file_size", 0))
        }

        fun checkedAsset(url: String): String {
            val u = try { URI(url) } catch (e: Exception) { throw IllegalArgumentException("Invalid catalog asset URL") }
            require(u.scheme == "https" && u.userInfo == null && u.port == -1 && u.fragment == null && u.host == "region-cdn-fds.xiaomiwear.com") { "Unsupported catalog asset host" }
            return url
        }

        fun imageAllowed(face: StoreFace, url: String): Boolean = url in face.previews && runCatching { checkedAsset(url) }.isSuccess

        fun verify(bytes: ByteArray, size: Int, md5: String) {
            require(bytes.size == size) { "The watch face download has the wrong size. Try again." }
            val hash = MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
            require(hash.equals(md5, ignoreCase = true)) { "The watch face download failed its MD5 check. Try again." }
        }

        private val deadlines = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "face-http-deadline").also { it.isDaemon = true } }

        fun http(url: String, limit: Int, progress: (Int) -> Unit, timeoutMs: Long = maxOf(60_000, limit * 1000L / 32_768)): ByteArray {
            val connection = URI(url).toURL().openConnection() as HttpURLConnection
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            // A read timeout restarts for each byte, so it cannot bound a trickling response.
            val cancel = deadlines.schedule({ connection.disconnect() }, timeoutMs, TimeUnit.MILLISECONDS)
            try {
                connection.connectTimeout = 15_000
                connection.readTimeout = minOf(20_000L, timeoutMs).toInt().coerceAtLeast(1)
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                if (connection.responseCode == 404) throw NotFound()
                if (connection.responseCode != 200) throw IOException("Xiaomi's watch face server answered HTTP ${connection.responseCode}")
                return connection.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                        if (left <= 0) throw IOException("The watch face download timed out; try again")
                        connection.readTimeout = minOf(20_000L, left).toInt().coerceAtLeast(1)
                        val count = input.read(buffer)
                        if (System.nanoTime() >= deadline) throw IOException("The watch face download timed out; try again")
                        if (count < 0) break
                        if (out.size() + count > limit) throw IOException("The watch face server returned too much data")
                        out.write(buffer, 0, count)
                        progress(out.size())
                    }
                    out.toByteArray()
                }
            } catch (e: IOException) {
                if (System.nanoTime() >= deadline) throw IOException("The watch face download timed out; try again")
                throw e
            } finally {
                cancel.cancel(false)
                connection.disconnect()
            }
        }
    }
}
