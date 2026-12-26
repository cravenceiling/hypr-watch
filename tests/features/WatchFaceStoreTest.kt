package local.hyprwatch

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object WatchFaceStoreTest {
    private const val ICON = "https://region-cdn-fds.xiaomiwear.com/preview.png?Signature=example"
    private const val SECOND = "https://region-cdn-fds.xiaomiwear.com/second.png"
    private const val BIN = "https://region-cdn-fds.xiaomiwear.com/face.bin"
    private val entry = """{"id":"123","display_name":"Example face","icon":"$ICON","icon_list":[{"icon":"$ICON"},{"icon":"$SECOND"}],"config_file":"$BIN","file_hash":"900150983cd24fb0d6963f7d28e17f72","file_size":3} """.trim()
    private val detail = """{"code":200,"data":$entry}"""
    private val list = """{"code":200,"data":[$entry]}"""

    private inline fun fails(message: String, block: () -> Unit) {
        val failure = runCatching(block).exceptionOrNull() ?: error("Expected failure: $message")
        check(failure.message.orEmpty().contains(message)) { failure.toString() }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val face = WatchFaceStore.parseDetail(detail)
        check(face.id == "123" && face.name == "Example face" && face.size == 3)
        check(face.previews == listOf(ICON, SECOND))
        check(face.json().getJSONArray("previews").getString(1) == "/api/watch-faces/catalog/123/preview/1")
        check(!face.json().toString().contains("https://"))
        check(WatchFaceStore.parseList(list) == listOf(face))
        check(WatchFaceStore.parseList("""{"code":200,"data":[]}""").isEmpty())
        fails("unavailable") { WatchFaceStore.parseList("""{"code":401,"data":[]}""") }
        fails("invalid face list") { WatchFaceStore.parseList(detail) }
        fails("invalid face details") { WatchFaceStore.parseDetail(list) }
        fails("decimal digits") { WatchFaceStore.parseDetail(detail.replace("\"123\"", "\"../status\"")) }
        for (url in listOf("http://region-cdn-fds.xiaomiwear.com/a.png", "https://region-cdn-fds.xiaomiwear.com.evil.test/a.png", "https://127.0.0.1/a.png", "https://region-cdn-fds.xiaomiwear.com:443/a.png", "https://user@region-cdn-fds.xiaomiwear.com/a.png")) {
            fails("Unsupported") { WatchFaceStore.checkedAsset(url) }
            check(!WatchFaceStore.imageAllowed(face, url))
        }
        check(WatchFaceStore.imageAllowed(face, ICON))
        check(!WatchFaceStore.imageAllowed(face, "https://region-cdn-fds.xiaomiwear.com/not-in-entry.png"))
        WatchFaceStore.verify("abc".toByteArray(), 3, face.md5.uppercase())
        fails("wrong size") { WatchFaceStore.verify("ab".toByteArray(), 3, face.md5) }
        fails("MD5") { WatchFaceStore.verify("abd".toByteArray(), 3, face.md5) }

        File("build/tests").mkdirs()
        val cache = Files.createTempDirectory(File("build/tests").toPath(), "face-store-").toFile()
        try {
            var time = System.currentTimeMillis()
            var requests = 0
            var offline = false
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1)
            val store = WatchFaceStore(cache, { time }) { url, _, _ ->
                requests++
                if (offline) throw IOException("offline")
                when {
                    url.contains("prize/list?model=lchz.watch.n65agl&page=1&size=2") -> list.toByteArray()
                    url.contains("prize/detail?model=lchz.watch.n65agl&id=123") -> detail.toByteArray()
                    url == ICON -> png
                    url == BIN -> "abc".toByteArray()
                    else -> error("Unexpected request: $url")
                }
            }
            check(store.list(1, 2).faces == listOf(face))
            check(store.list(1, 2).faces == listOf(face) && requests == 1)
            // The listed entry's preview URL serves the image without a detail request.
            check(store.image("/api/watch-faces/catalog/123/preview/0").contentEquals(png))
            check(requests == 2)
            check(store.image("/api/watch-faces/catalog/123/preview/0").contentEquals(png) && requests == 2)
            for (path in listOf("/api/watch-faces/catalog/123/preview/0?url=https://example.com", "/api/watch-faces/catalog/../preview/0", "/api/watch-faces/catalog/123/preview/https://example.com")) {
                fails("Invalid watch face preview path") { store.image(path) }
            }
            check(requests == 2)
            fails("no preview") { store.image("/api/watch-faces/catalog/123/preview/2") }
            fails("Invalid preview") { store.image("/api/watch-faces/catalog/123/preview/20") }
            fails("Not a watch face file") { store.download("123") {} }
            check(!File(cache, "123.bin").exists())
            time += 7 * 60 * 60 * 1000L
            offline = true
            check(store.list(1, 2).faces == listOf(face))
            check(store.image("/api/watch-faces/catalog/123/preview/0").contentEquals(png))
            time += 8 * 24 * 60 * 60 * 1000L
            fails("offline") { store.list(1, 2) }

            var version = "2.2.105"
            var versionRequests = 0
            val versioned = WatchFaceStore(File(cache, "firmware"), firmware = { version }) { url, _, _ ->
                check(url.endsWith("&firmware_version=$version"))
                versionRequests++
                list.toByteArray()
            }
            versioned.list(1, 2)
            versioned.list(1, 2)
            check(versionRequests == 1)
            version = "2.3.0"
            versioned.list(1, 2)
            check(versionRequests == 2)

            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val stopped = CountDownLatch(1)
            val downloading = WatchFaceStore(File(cache, "job")) { url, _, progress ->
                if (url == BIN) {
                    progress(1)
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                    stopped.countDown()
                    throw IOException("Download interrupted")
                }
                detail.toByteArray()
            }
            val up = DataUpload()
            val feature = WatchFacesFeature(uploads = up, store = downloading)
            val rig = FeatureRig(up, feature)
            check(rig.call("GET", "/api/watch-faces/catalog?page=0").first == 400)
            check(rig.call("GET", "/api/watch-faces/catalog?url=example").first == 400)
            check(rig.call("POST", "/api/watch-faces/catalog/123/install").first == 503)
            rig.connect()
            try {
                val started = rig.call("POST", "/api/watch-faces/catalog/123/install")
                check(started.first == 200 && started.second.getBoolean("started"))
                check(entered.await(3, TimeUnit.SECONDS))
                check(rig.status().getJSONObject("watch_faces").getJSONObject("install").getString("state") == "downloading")
                check(rig.call("POST", "/api/watch-faces/catalog/123/install").first == 409)
                check(rig.call("POST", "/api/watch-faces/123/activate").first == 409)
                rig.disconnect()
                val failed = rig.status().getJSONObject("watch_faces").getJSONObject("install")
                check(failed.getString("state") == "failed" && failed.getString("error").contains("disconnected"))
            } finally {
                release.countDown()
                check(stopped.await(3, TimeUnit.SECONDS))
                feature.close()
            }
        } finally {
            cache.deleteRecursively()
        }
        println("Watch face store: parsing, integrity, cache and image route checks passed")
    }
}
