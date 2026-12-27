package local.hyprwatch

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

object WatchFaceGalleryTest {
    private const val BIN = "https://region-cdn-fds.xiaomiwear.com/face.bin"
    private const val ICON = "https://region-cdn-fds.xiaomiwear.com/preview.png"
    private val file = ByteArray(256).also {
        it[0] = 0x5a
        it[1] = 0xa5.toByte()
        "123".toByteArray().copyInto(it, 0x28)
    }
    private val hash = MessageDigest.getInstance("MD5").digest(file).joinToString("") { "%02x".format(it.toInt() and 255) }
    private val entry = """{"id":"123","icon":"$ICON","config_file":"$BIN","file_hash":"$hash","file_size":${file.size}}"""
    private val detail = """{"code":200,"data":$entry}""".toByteArray()
    private val list = """{"code":200,"data":[$entry]}""".toByteArray()
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)

    private fun await(label: String, block: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!block()) {
            check(System.nanoTime() < until) { "Timed out: $label" }
            Thread.sleep(2)
        }
    }

    private fun job(rig: FeatureRig) = rig.status().getJSONObject("watch_faces").getJSONObject("install")

    @JvmStatic
    fun main(args: Array<String>) {
        val cache = Files.createTempDirectory("face-gallery-").toFile()
        try {
            parsingAndCache(File(cache, "parsing"))
            catalogPreviews(File(cache, "catalog-previews"))
            listedPreviewIdentity(File(cache, "listed-identity"))
            parallelPreviews(File(cache, "parallel-previews"))
            slowPreviews(File(cache, "slow-previews"))
            previews(File(cache, "images"))
            catalogConcurrency(File(cache, "concurrency"))
            installScheduling(File(cache, "scheduling"))
            pendingInstall(File(cache, "pending"))
            failedJobs(File(cache, "failures"))
            totalDeadline()
        } finally {
            cache.deleteRecursively()
        }
        println("Watch face gallery: mixed entries, stale fallback, misses, eviction, preview concurrency, install scheduling, job identity and deadlines passed")
    }

    private fun parsingAndCache(cache: File) {
        val logs = ArrayList<String>()
        val fixture = File("tests/fixtures/watch-face-list.json").readText()
        check(WatchFaceStore.parseList(fixture, logs::add).map { it.id } == listOf("123", "125"))
        check(logs.size == 1 && logs.single().contains("entry 1"))
        for (bad in listOf("{}", """{"id":"bad"}""", """{"id":null}""")) {
            check(WatchFaceStore.parseList("""{"code":200,"data":[$entry,$bad]}""", logs::add).size == 1)
        }
        val mixedPage = WatchFaceStore(File(cache, "mixed"), log = logs::add) { _, _, _ -> fixture.toByteArray() }.list(1, 3)
        check(mixedPage.faces.size == 2 && mixedPage.hasMore)
        var time = System.currentTimeMillis()
        var response = list
        var requests = 0
        val store = WatchFaceStore(cache, now = { time }) { _, _, _ -> requests++; response }
        check(store.list(1, 2).faces.size == 1)
        val stale = File(cache, "list-1-2.json").readText()
        time += 7 * 60 * 60 * 1000L
        for (bad in listOf("{broken", """{"code":200,"data":{}}""", """{"code":200,"data":${"[".repeat(20_000)}0${"]".repeat(20_000)}}""")) {
            response = bad.toByteArray()
            check(store.list(1, 2).faces.single().id == "123")
            check(File(cache, "list-1-2.json").readText() == stale)
        }
        response = """{"code":200,"data":null}""".toByteArray()
        val beforeMissing = requests
        repeat(2) { check(runCatching { store.detail("999") }.exceptionOrNull() is WatchFaceStore.NotFound) }
        val restarted = WatchFaceStore(cache, now = { time }) { _, _, _ -> requests++; response }
        check(runCatching { restarted.image("/api/watch-faces/catalog/999/preview/0") }.exceptionOrNull() is WatchFaceStore.NotFound)
        check(requests == beforeMissing + 1)
        time += 24 * 60 * 60 * 1000L
        check(runCatching { store.detail("999") }.exceptionOrNull() is WatchFaceStore.NotFound)
        check(requests == beforeMissing + 2)
        val old = File(cache, "old.png").also { it.writeBytes(png); it.setLastModified(time) }
        time += 8 * 24 * 60 * 60 * 1000L
        response = list
        store.list(1, 2)
        check(!old.exists())
    }

    private fun catalogPreviews(cache: File) {
        val calls = mutableListOf<String>()
        fun entry(id: Int) = """{"id":"$id","icon":"$ICON?id=$id"}"""
        val get: (String, Int, (Int) -> Unit) -> ByteArray = { url, limit, _ ->
            check(limit == 2_000_000)
            calls.add(url)
            when {
                "/list?" in url -> {
                    val page = Regex("page=([0-9]+)").find(url)!!.groupValues[1].toInt()
                    ("""{"code":200,"data":[""" + (page * 100 until page * 100 + 12).joinToString(",", transform = ::entry) + "]}").toByteArray()
                }
                "/detail?" in url -> {
                    val id = Regex("id=([0-9]+)").find(url)!!.groupValues[1].toInt()
                    """{"code":200,"data":${entry(id)}}""".toByteArray()
                }
                else -> png + url.substringAfter("?id=").toByteArray()
            }
        }
        val store = WatchFaceStore(cache, get = get)
        val rig = FeatureRig(WatchFacesFeature(store = store))
        val bytes = mutableListOf<ByteArray>()
        for (page in 1..2) {
            calls.clear()
            val result = rig.call("GET", "/api/watch-faces/catalog?page=$page&size=12")
            check(result.first == 200)
            val faces = result.second.getJSONArray("faces")
            check(faces.length() == 12)
            for (i in 0 until faces.length()) {
                val face = faces.getJSONObject(i)
                val image = store.image(face.getJSONArray("previews").getString(0))
                check(image.contentEquals(png + (page * 100 + i).toString().toByteArray()))
                bytes.add(image)
            }
            check(calls.size == 13) { "Cold page $page made ${calls.size} requests instead of 13" }
            check(calls.count { "/detail?" in it } == 0)
        }
        calls.clear()
        val reopened = WatchFaceStore(cache, get = get)
        for (page in 1..2) for (face in reopened.list(page, 12).faces) {
            check(reopened.image("/api/watch-faces/catalog/${face.id}/preview/0").contentEquals(png + face.id.toByteArray()))
        }
        check(calls.isEmpty())
        val detailPath = WatchFaceStore(File(cache, "detail"), get = get)
        for ((i, id) in (100..111).toList().plus((200..211).toList()).withIndex()) {
            check(detailPath.image("/api/watch-faces/catalog/$id/preview/0").contentEquals(bytes[i]))
        }
        check(calls.count { "/detail?" in it } == 24 && calls.size == 48)
        val failingDetails = WatchFaceStore(File(cache, "failing")) { url, limit, progress ->
            if ("/detail?" in url) throw IOException("Detail unavailable")
            get(url, limit, progress)
        }
        calls.clear()
        for (face in failingDetails.list(1, 12).faces) {
            check(failingDetails.image("/api/watch-faces/catalog/${face.id}/preview/0").contentEquals(png + face.id.toByteArray()))
        }
        check(calls.size == 13)
    }

    private fun listedPreviewIdentity(cache: File) {
        var time = System.currentTimeMillis()
        var version: String? = "2.0 +test"
        var listEntry = entry
        val calls = mutableListOf<String>()
        val store = WatchFaceStore(cache, now = { time }, firmware = { version }) { url, _, _ ->
            calls.add(url)
            when {
                "/list?" in url -> """{"code":200,"data":[$listEntry]}""".toByteArray()
                "/detail?" in url -> detail
                url == ICON -> png + byteArrayOf(1)
                else -> error("Unexpected request $url")
            }
        }
        store.list(1, 12)
        check(calls.single().endsWith("&firmware_version=2.0+%2Btest"))
        version = "2.1"
        check(store.image("/api/watch-faces/catalog/123/preview/0").contentEquals(png + byteArrayOf(1)))
        check(calls[1].contains("/detail?") && calls[1].endsWith("&firmware_version=2.1"))
        File(cache, "preview-123-0.png").delete()
        version = null
        store.list(1, 12)
        time += 6 * 60 * 60 * 1000L
        check(store.image("/api/watch-faces/catalog/123/preview/0").contentEquals(png + byteArrayOf(1)))
        check(calls[calls.size - 2].contains("/detail?"))
        File(cache, "preview-123-0.png").delete()
        // Reopening a cached list must not restart its freshness window.
        store.list(1, 12)
        time += 5 * 60 * 60 * 1000L
        calls.clear()
        store.list(1, 12)
        check(calls.isEmpty())
        time += 60 * 60 * 1000L
        store.image("/api/watch-faces/catalog/123/preview/0")
        check(calls.size == 2 && calls.first().contains("/detail?"))
        File(cache, "preview-123-0.png").delete()
        listEntry = """{"id":"123"}"""
        store.list(2, 12)
        calls.clear()
        store.image("/api/watch-faces/catalog/123/preview/0")
        check(calls.size == 1 && calls.single() == ICON)
        // Entries without a URL and IDs absent from the last two pages still use detail.
        val fallback = WatchFaceStore(File(cache, "fallback")) { url, _, _ ->
            calls.add(url)
            when {
                "/list?" in url -> """{"code":200,"data":[$listEntry]}""".toByteArray()
                "/detail?" in url -> detail
                url == ICON -> png
                else -> error("Unexpected request $url")
            }
        }
        fallback.list(1, 12)
        calls.clear()
        check(fallback.image("/api/watch-faces/catalog/123/preview/0").contentEquals(png))
        check(calls.size == 2 && calls.first().contains("/detail?"))
        listEntry = entry.replace("123", "124")
        fallback.list(2, 12)
        fallback.list(3, 12)
        File(cache, "fallback/preview-123-0.png").delete()
        File(cache, "fallback/detail-123.json").delete()
        calls.clear()
        fallback.image("/api/watch-faces/catalog/123/preview/0")
        check(calls.size == 2 && calls.first().contains("id=123"))
        // After Load more, the previous page's queued previews still skip detail.
        val pages = WatchFaceStore(File(cache, "pages")) { url, _, _ ->
            calls.add(url)
            val page = Regex("page=([0-9]+)").find(url)?.groupValues?.get(1)
            if (page != null) """{"code":200,"data":[{"id":"$page","icon":"$ICON?id=$page"}]}""".toByteArray() else png
        }
        pages.list(1, 12)
        pages.list(2, 12)
        calls.clear()
        check(pages.image("/api/watch-faces/catalog/1/preview/0").contentEquals(png))
        check(pages.image("/api/watch-faces/catalog/2/preview/0").contentEquals(png))
        check(calls == listOf("$ICON?id=1", "$ICON?id=2"))
    }

    private fun parallelPreviews(cache: File) {
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        var fail = true
        val store = WatchFaceStore(cache) { url, limit, _ ->
            check(limit == 2_000_000)
            if (url == ICON) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                if (fail) throw IOException("Connection dropped")
                png
            } else detail.toString(Charsets.UTF_8).replace("123", url.substringAfter("id=").substringBefore('&')).toByteArray()
        }
        for (id in 123..125) store.detail(id.toString())
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = (123..124).map { id -> pool.submit<Throwable?> { runCatching { store.image("/api/watch-faces/catalog/$id/preview/0") }.exceptionOrNull() } }
            check(entered.await(3, TimeUnit.SECONDS))
            check(runCatching { store.image("/api/watch-faces/catalog/125/preview/0") }.exceptionOrNull() is Http.Conflict)
            check(cache.listFiles()!!.none { it.extension == "png" || it.extension == "tmp" })
            release.countDown()
            for (request in first) check(request.get(3, TimeUnit.SECONDS) is IOException)
            fail = false
            check(store.image("/api/watch-faces/catalog/125/preview/0").contentEquals(png))
            check(cache.listFiles()!!.count { it.extension == "png" } == 1)
        } finally {
            release.countDown()
            pool.shutdown()
            check(pool.awaitTermination(3, TimeUnit.SECONDS))
        }
    }

    /** Previews slower than the one-second slot wait must not turn details, lists or installs busy. */
    private fun slowPreviews(cache: File) {
        var entered = CountDownLatch(2)
        var release = CountDownLatch(1)
        fun face(id: String) = """{"code":200,"data":${entry.replace("123", id).replace(ICON, "$ICON?id=$id")}}""".toByteArray()
        val get: (String, Int, (Int) -> Unit) -> ByteArray = { url, _, _ ->
            val id = Regex("id=([0-9]+)").find(url)?.groupValues?.get(1)
            when {
                url == BIN -> file
                "/list?" in url -> """{"code":200,"data":[${(1..12).joinToString(",") { entry.replace("123", "$it").replace(ICON, "$ICON?id=$it") }}]}""".toByteArray()
                url.startsWith(ICON) || id!!.startsWith("90") -> {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    if (url.startsWith(ICON)) png else face(id!!)
                }
                else -> face(id)
            }
        }
        val pool = Executors.newFixedThreadPool(2)
        try {
            for (listed in listOf(true, false)) {
                entered = CountDownLatch(2)
                release = CountDownLatch(1)
                val store = WatchFaceStore(File(cache, "$listed"), get = get)
                val rig = FeatureRig(WatchFacesFeature(store = store))
                if (listed) store.list(1, 12)
                val ids = if (listed) listOf(1, 2) else listOf(901, 902)
                val loading = ids.map { id -> pool.submit<ByteArray> { store.image("/api/watch-faces/catalog/$id/preview/0") } }
                check(entered.await(3, TimeUnit.SECONDS))
                for (id in 3..10) check(rig.call("GET", "/api/watch-faces/catalog/$id").first == 200)
                check(rig.call("GET", "/api/watch-faces/catalog?page=2&size=12").first == 200)
                check(store.download("123") {}.contentEquals(file))
                check(runCatching { store.image("/api/watch-faces/catalog/3/preview/0") }.exceptionOrNull() is Http.Conflict)
                check(loading.none { it.isDone })
                release.countDown()
                for (request in loading) check(request.get(3, TimeUnit.SECONDS).contentEquals(png))
            }
        } finally {
            release.countDown()
            pool.shutdown()
            check(pool.awaitTermination(3, TimeUnit.SECONDS))
        }
    }

    private fun previews(cache: File) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store = WatchFaceStore(cache) { url, _, _ ->
            if (url.contains("id=999")) {
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                detail.toString(Charsets.UTF_8).replace("123", "999").toByteArray()
            } else if (url == ICON) png else detail
        }
        var first: ByteArray? = null
        val thread = Thread { first = store.image("/api/watch-faces/catalog/999/preview/0") }.also { it.start() }
        try {
            check(entered.await(3, TimeUnit.SECONDS))
            check(store.image("/api/watch-faces/catalog/123/preview/0").contentEquals(png))
        } finally {
            release.countDown()
            thread.join(3_000)
        }
        check(first?.contentEquals(png) == true)
    }

    private class Slow(override val name: String, private val entered: CountDownLatch, private val release: CountDownLatch) : WatchFeature {
        override fun install(host: FeatureHost) {
            host.route("POST", "/api/$name") {
                host.operation {
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                    JSONObject()
                }
            }
        }
    }

    private fun catalogConcurrency(cache: File) {
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val store = WatchFaceStore(cache) { url, _, _ ->
            if (url == ICON || url.contains("/list?")) {
                calls.incrementAndGet()
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                if (url == ICON) png else list
            } else detail
        }
        store.detail("123")
        val rig = FeatureRig(WatchFacesFeature(store = store))
        val pool = Executors.newFixedThreadPool(5)
        try {
            val listing = pool.submit<Pair<Int, JSONObject>> { rig.call("GET", "/api/watch-faces/catalog") }
            val preview = pool.submit<ByteArray> { store.image("/api/watch-faces/catalog/123/preview/0") }
            check(entered.await(3, TimeUnit.SECONDS))
            // Previews leave a slot free, so a detail refresh goes straight through.
            check(store.detail("123", refresh = true).id == "123")
            val second = pool.submit<Pair<Int, JSONObject>> { rig.call("GET", "/api/watch-faces/catalog?page=2") }
            await("third slot taken") { calls.get() == 3 }
            val fourth = pool.submit<Pair<Int, JSONObject>> { rig.call("GET", "/api/watch-faces/catalog/125") }
            val status = pool.submit<JSONObject> { rig.status() }
            check(status.get(500, TimeUnit.MILLISECONDS).has("watch_faces"))
            val result = fourth.get(2, TimeUnit.SECONDS)
            check(result.first == 409 && result.second.getString("error").contains("catalog is busy"))
            check(!listing.isDone && !preview.isDone && !second.isDone)
            release.countDown()
            check(listing.get(2, TimeUnit.SECONDS).first == 200)
            check(second.get(2, TimeUnit.SECONDS).first == 200)
            check(preview.get(2, TimeUnit.SECONDS).contentEquals(png))
            check(store.detail("123", refresh = true).id == "123")
        } finally {
            release.countDown()
            pool.shutdown()
            check(pool.awaitTermination(3, TimeUnit.SECONDS))
        }
    }

    private fun installScheduling(cache: File) {
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val store = WatchFaceStore(cache) { url, _, _ -> if (url == BIN) file else if (url.contains("/list?")) list else detail }
        val up = DataUpload()
        val feature = WatchFacesFeature(uploads = up, store = store)
        val rig = FeatureRig(up, feature, Slow("a", entered, release), Slow("b", entered, release))
        rig.connect()
        rig.take()
        val slow = listOf("a", "b").map { name -> Thread { check(rig.call("POST", "/api/$name").first == 200) }.also { it.start() } }
        try {
            check(entered.await(3, TimeUnit.SECONDS))
            check(rig.call("GET", "/api/watch-faces/catalog").first == 200)
            check(rig.call("GET", "/api/watch-faces/catalog/123").first == 200)
            val started = rig.call("POST", "/api/watch-faces/catalog/123/install").second.getJSONObject("install")
            await("waiting for slots") { job(rig).getString("state") == "verifying" }
            check(rig.sent().isEmpty())
            check(rig.call("GET", "/api/watch-faces/catalog?page=2").first == 200)
            release.countDown()
            await("install start") { rig.sent().any { it.startsWith("08041004") } }
            rig.receive(Proto.command(4, 4, Proto.bytes(6, Proto.num(5, 0))))
            await("uploading") { job(rig).getString("state") == "uploading" }
            check(job(rig).getString("job_id") == started.getString("job_id"))
            check(job(rig).getLong("started_at") == started.getLong("started_at"))
            check(cache.listFiles()!!.none { it.extension == "bin" })
            rig.disconnect()
            check(job(rig).getString("job_id") == started.getString("job_id"))
        } finally {
            release.countDown()
            slow.forEach { it.join(3_000) }
            feature.close()
        }
        // A refresh holds this feature's slot, even though other app-wide slots remain free.
        val refreshUp = DataUpload()
        val refreshFeature = WatchFacesFeature(uploads = refreshUp, store = store, replyTimeoutMs = 1_000)
        val refresh = FeatureRig(refreshUp, refreshFeature)
        refresh.connect()
        refresh.receive(Proto.command(4, 0, Proto.bytes(6, Proto.bytes(1, ByteArray(0)))))
        refresh.take()
        val readSent = CountDownLatch(1)
        refresh.watch.onSend = { readSent.countDown() }
        val read = Thread { check(refresh.call("GET", "/api/watch-faces?refresh=true").first == 200) }.also { it.start() }
        try {
            check(readSent.await(3, TimeUnit.SECONDS))
            refresh.call("POST", "/api/watch-faces/catalog/123/install")
            await("waiting for refresh") { job(refresh).getString("state") == "verifying" }
            check(refresh.sent().size == 1)
            check(refresh.call("GET", "/api/watch-faces/catalog").first == 200)
            refresh.receive(Proto.command(4, 0, Proto.bytes(6, Proto.bytes(1, ByteArray(0)))))
            await("install after refresh") { refresh.sent().size == 2 }
            refresh.receive(Proto.command(4, 4, Proto.bytes(6, Proto.num(5, 1))))
            await("watch refusal") { job(refresh).getString("state") == "failed" }
            check(job(refresh).getString("error").contains("watch is busy"))
        } finally {
            read.join(3_000)
            refreshFeature.close()
        }
    }

    private fun pendingInstall(cache: File) {
        val store = WatchFaceStore(cache) { _, _, _ -> error("A second install must not reach the catalog") }
        val up = DataUpload()
        val feature = WatchFacesFeature(uploads = up, store = store, replyTimeoutMs = 1_000)
        val rig = FeatureRig(up, feature)
        rig.connect()
        rig.take()
        val sent = CountDownLatch(1)
        rig.watch.onSend = { sent.countDown() }
        val upload = Thread {
            check(rig.call("POST", "/api/watch-faces/upload", JSONObject().put("data", Base64.getEncoder().encodeToString(file))).first == 503)
        }.also { it.start() }
        try {
            check(sent.await(3, TimeUnit.SECONDS))
            check(rig.call("POST", "/api/watch-faces/catalog/124/install").first == 409)
            check(rig.status().getJSONObject("watch_faces").isNull("install"))
            rig.receive(Proto.command(4, 4, Proto.bytes(6, Proto.num(5, 1))))
        } finally {
            upload.join(3_000)
            feature.close()
        }
    }

    private fun failedJobs(cache: File) {
        for (failure in listOf<Throwable>(IOException("network stopped"), AssertionError("download error"))) {
            val store = WatchFaceStore(File(cache, failure.javaClass.simpleName)) { _, _, _ -> throw failure }
            val up = DataUpload()
            val feature = WatchFacesFeature(uploads = up, store = store)
            val rig = FeatureRig(up, feature)
            rig.connect()
            rig.call("POST", "/api/watch-faces/catalog/123/install")
            await("terminal job after ${failure.javaClass.simpleName}") { job(rig).getString("state") == "failed" }
            check(job(rig).getString("error") == failure.message)
            check(job(rig).has("finished_at"))
            check(rig.call("POST", "/api/watch-faces/catalog/124/install").first == 200)
            await("second failed job") { job(rig).getString("state") == "failed" }
            feature.close()
        }
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val store = WatchFaceStore(File(cache, "timeout")) { url, _, _ -> if (url == BIN) file else detail }
        val up = DataUpload()
        val feature = WatchFacesFeature(uploads = up, store = store, operationWaitMs = 50)
        val rig = FeatureRig(up, feature, Slow("a", entered, release), Slow("b", entered, release))
        rig.connect()
        val threads = listOf("a", "b").map { name -> Thread { rig.call("POST", "/api/$name") }.also { it.start() } }
        try {
            check(entered.await(3, TimeUnit.SECONDS))
            rig.call("POST", "/api/watch-faces/catalog/123/install")
            await("bounded slot wait") { job(rig).getString("state") == "failed" }
            check(job(rig).getString("error").contains("Timed out waiting for a watch operation slot"))
        } finally {
            release.countDown()
            threads.forEach { it.join(3_000) }
            feature.close()
        }
    }

    private fun totalDeadline() {
        for (headers in listOf(false, true)) ServerSocket(0).use { server ->
            val thread = Thread {
                server.accept().use { socket ->
                    try {
                        val input = socket.getInputStream().bufferedReader()
                        while (!input.readLine().isNullOrEmpty()) { }
                        val out = socket.getOutputStream()
                        if (headers) {
                            out.write("HTTP/1.1 200 OK\r\nX-Slow: ".toByteArray())
                            repeat(100) { out.write('a'.code); out.flush(); Thread.sleep(10) }
                            out.write("\r\nContent-Length: 0\r\n\r\n".toByteArray())
                        } else {
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\n".toByteArray())
                            repeat(100) { out.write(1); out.flush(); Thread.sleep(10) }
                        }
                    } catch (_: IOException) { }
                }
            }.also { it.start() }
            val start = System.nanoTime()
            val failure = runCatching { WatchFaceStore.http("http://127.0.0.1:${server.localPort}/", 1000, {}, timeoutMs = 100) }.exceptionOrNull()
            check(failure is IOException && failure.message!!.contains("timed out")) { failure.toString() }
            check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 800)
            thread.join(2_000)
        }
    }
}
