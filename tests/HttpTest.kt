package local.hyprwatch

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream

/** Requests refused before routing get a status and a JSON error instead of a closed socket. */
object HttpTest {
    private var assertions = 0

    private fun check(b: Boolean, label: String) {
        assertions++
        if (!b) throw AssertionError(label)
    }

    /**
     * The response to an authorized [request] as NotesService answers it (Http.answer), and the body
     * its route got: the JSON, or a large-body route's bytes. [route] answers, `{}` by default.
     */
    private fun exchange(request: String, route: ((JSONObject, ByteArray) -> JSONObject)? = null): Pair<String, String?> {
        val input = ByteArrayInputStream(request.toByteArray(Charsets.ISO_8859_1))
        val out = ByteArrayOutputStream()
        var read: String? = null
        Http.serve(input, out) { head ->
            Http.answer(head, input, out) { body, raw ->
                read = if (raw.isEmpty()) body.toString() else String(raw, Charsets.UTF_8)
                route?.invoke(body, raw) ?: JSONObject()
            }
        }
        return out.toString(Charsets.UTF_8.name()) to read
    }

    private fun statusAndBody(response: String): String = response.substringBefore("\r\n") + " " + response.substringAfter("\r\n\r\n")

    @JvmStatic
    fun main(args: Array<String>) {
        val ok = exchange("POST /api/notes HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 2\r\n\r\n{}")
        check(statusAndBody(ok.first) == "HTTP/1.1 200 OK {}" && ok.second == "{}", "A well-formed request reaches the handler with its body")
        check(ok.first.contains("\r\nContent-Security-Policy: default-src 'self'; script-src 'self'; style-src 'self'; connect-src 'self'; frame-ancestors 'none'\r\n"), "Self-only CSP")

        val cases = listOf(
            "POST /api/notes HTTP/1.1\r\nContent-Length: 100001\r\n\r\n" to "HTTP/1.1 413 Error {\"error\":\"Request body is larger than 100000 bytes\"}",
            "POST /api/notes HTTP/1.1\r\nContent-Length: 99999999999999999999999\r\n\r\n" to "HTTP/1.1 413 Error {\"error\":\"Request body is larger than 100000 bytes\"}",
            "POST /api/notes HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n2\r\n{}\r\n0\r\n\r\n" to
                "HTTP/1.1 411 Error {\"error\":\"Send a Content-Length; chunked requests are not supported\"}",
            "POST /api/notes HTTP/1.1\r\nContent-Length: 2x\r\n\r\n{}" to "HTTP/1.1 400 Error {\"error\":\"Invalid Content-Length\"}",
            "POST /api/notes HTTP/1.1\r\nContent-Length: -1\r\n\r\n" to "HTTP/1.1 400 Error {\"error\":\"Invalid Content-Length\"}",
            "POST /api/notes HTTP/1.1\r\nContent-Length: 1\r\n\r\n{" to "HTTP/1.1 400 Error {\"error\":\"Invalid JSON\"}",
            "GET /api/status HTTP/1.1\r\nHost 127.0.0.1\r\n\r\n" to "HTTP/1.1 400 Error {\"error\":\"Invalid header\"}",
            "GET /api/status\r\n\r\n" to "HTTP/1.1 400 Error {\"error\":\"Invalid HTTP request\"}",
            "GET /api/status HTTP/1.1\r\n" + "X: ${"a".repeat(8000)}\r\n".repeat(3) + "\r\n" to "HTTP/1.1 400 Error {\"error\":\"Headers too large\"}",
            "GET /${"a".repeat(9000)} HTTP/1.1\r\n\r\n" to "HTTP/1.1 400 Error {\"error\":\"HTTP line too long\"}",
        )
        for ((request, expected) in cases) {
            val (response, read) = exchange(request)
            check(statusAndBody(response) == expected && read == null, "${request.substringBefore("\r\n").take(40)}: got ${statusAndBody(response)}")
        }

        // One route may send a larger body; the cap stays bounded and ignores the query.
        check(Http.bodyLimit("POST", "/api/watch-faces/upload") == 8_388_608 && Http.bodyLimit("POST", "/api/watch-faces/upload?x=1") == 8_388_608, "Upload route cap")
        check(Http.bodyLimit("POST", "/api/health/import") == 8_388_608 && Http.bodyLimit("GET", "/api/health/import") == 100_000, "Health import cap")
        check(Http.bodyLimit("GET", "/api/watch-faces/upload") == 100_000 && Http.bodyLimit("POST", "/api/watch-faces") == 100_000 && Http.bodyLimit("POST", "/api/notes") == 100_000, "Every other route keeps 100000")
        val large = "{\"data\":\"" + "A".repeat(200_000) + "\"}"
        val upload = exchange("POST /api/watch-faces/upload HTTP/1.1\r\nContent-Length: ${large.length}\r\n\r\n$large")
        check(statusAndBody(upload.first) == "HTTP/1.1 200 OK {}" && upload.second == large, "A 200 kB face upload is read")
        val other = exchange("POST /api/notes HTTP/1.1\r\nContent-Length: ${large.length}\r\n\r\n$large")
        check(statusAndBody(other.first) == "HTTP/1.1 413 Error {\"error\":\"Request body is larger than 100000 bytes\"}" && other.second == null, "Not on another route")
        val huge = exchange("POST /api/watch-faces/upload HTTP/1.1\r\nContent-Length: 8388609\r\n\r\n")
        check(statusAndBody(huge.first) == "HTTP/1.1 413 Error {\"error\":\"Request body is larger than 8388608 bytes\"}" && huge.second == null, "8 MiB + 1 is refused before reading")

        // One large body at a time, from before it is read until its route returns: a second upload meanwhile is
        // refused before its body is read; small bodies are unaffected. A large body reaches its route as bytes.
        var meanwhile: Pair<Pair<String, String?>, Pair<String, String?>>? = null
        val first = exchange("POST /api/watch-faces/upload?x=1 HTTP/1.1\r\nContent-Length: ${large.length}\r\n\r\n$large") { body, raw ->
            meanwhile = exchange("POST /api/watch-faces/upload HTTP/1.1\r\nContent-Length: ${large.length}\r\n\r\n$large") to
                exchange("POST /api/notes HTTP/1.1\r\nContent-Length: 9\r\n\r\n{\"a\":\"b\"}")
            JSONObject().put("got", "${body.length()} keys, ${raw.size} bytes")
        }
        check(statusAndBody(first.first) == "HTTP/1.1 200 OK {\"got\":\"0 keys, 200011 bytes\"}", "The upload route gets {} and the bytes: ${first.first}")
        val (second, small) = meanwhile!!
        check(statusAndBody(second.first) == "HTTP/1.1 409 Error {\"error\":\"Another large upload is in progress\"}" && second.second == null, "Second large body: 409, unread")
        check(statusAndBody(small.first) == "HTTP/1.1 200 OK {}" && small.second == "{\"a\":\"b\"}", "A small body meanwhile is read as JSON")
        val failed = exchange("POST /api/watch-faces/upload HTTP/1.1\r\nContent-Length: 2\r\n\r\n{}") { _, _ -> throw IllegalStateException("route failed") }
        check(statusAndBody(failed.first) == "HTTP/1.1 503 Error {\"error\":\"route failed\"}", "A failing route answers 503")
        check(statusAndBody(exchange("POST /api/watch-faces/upload HTTP/1.1\r\nContent-Length: 2\r\n\r\n{}").first) == "HTTP/1.1 200 OK {}", "The permit is released, even after a failure")

        var closed = false
        try {
            exchange("POST /api/notes HTTP/1.1\r\nContent-Length: 5\r\n\r\n{}")
        } catch (e: java.io.IOException) {
            closed = e.message == "Truncated request"
        }
        check(closed, "A client that sends less than it announced is not answered")

        val text = "\"t\":1767250000,\"value\":72,ñ字".repeat(3000)
        val result = JSONObject().put("text", text)
        val expected = result.toString().toByteArray(Charsets.UTF_8)
        for ((accept, compressed) in listOf(
            "" to false, "br" to false, "gzip" to true, "br, GZip; q=0.5" to true,
            "gzip;q=0" to false, "gzip;q=0.000, *;q=1" to false, "*;q=0.5" to true,
            "*;q=0" to false, "gzip;q=1.001" to false, "gzip;q=-1" to false,
            "gzip;q=NaN" to false, "gzip;q=bad, *" to false, "xgzip" to false,
            "gzip;q=0\r\nAccept-Encoding: br" to false,
        )) {
            val input = ByteArrayInputStream("GET /api/notes HTTP/1.1\r\nAccept-Encoding: $accept\r\n\r\n".toByteArray())
            val out = ByteArrayOutputStream()
            Http.serve(input, out) { head -> Http.answer(head, input, out, compress = true) { _, _ -> result } }
            val wire = out.toByteArray()
            val headers = wire.toString(Charsets.ISO_8859_1).substringBefore("\r\n\r\n")
            val bytes = wire.copyOfRange(headers.length + 4, wire.size)
            check(headers.startsWith("HTTP/1.1 200 OK\r\n") && headers.contains("\r\nVary: Accept-Encoding"), "Negotiated JSON varies for '$accept'")
            check(headers.contains("\r\nContent-Encoding: gzip") == compressed, "Negotiated encoding for '$accept'")
            check(headers.contains("\r\nContent-Length: ${bytes.size}\r\n"), "Encoded byte length for '$accept'")
            val decoded = if (compressed) GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() } else bytes
            check(decoded.contentEquals(expected) && JSONObject(decoded.toString(Charsets.UTF_8)).getString("text") == text, "Exact UTF-8 JSON for '$accept'")
        }
        for (size in listOf(2, 65_535, 65_536)) {
            val body = if (size == 2) "{}" else "{\"text\":\"${"a".repeat(size - 11)}\"}"
            for (accept in listOf(null, "gzip")) {
                val out = ByteArrayOutputStream()
                Http.json(out, 200, body, accept)
                val response = out.toString(Charsets.ISO_8859_1)
                val headers = response.substringBefore("\r\n\r\n")
                check(headers.contains("Content-Encoding: gzip") == (accept != null && size >= 65_536), "Threshold $size, negotiation $accept")
                if (accept == null || size < 65_536) check(response.substringAfter("\r\n\r\n") == body, "Small and loopback bodies stay unchanged")
            }
        }
        // Bytes gzip can't shrink, and a large error reply, go out plain.
        val random = ByteArray(64 * 1024).also { java.util.Random(7).nextBytes(it) }
        for ((status, body) in listOf(200 to random, 503 to expected)) {
            val out = ByteArrayOutputStream()
            Http.respond(out, status, "application/json", body, "gzip")
            val wire = out.toByteArray()
            val headers = wire.toString(Charsets.ISO_8859_1).substringBefore("\r\n\r\n")
            check(!headers.contains("Content-Encoding:") && headers.contains("\r\nContent-Length: ${body.size}\r\n") &&
                wire.copyOfRange(headers.length + 4, wire.size).contentEquals(body), "Plain $status reply of ${body.size} bytes")
        }
        for (type in listOf("application/octet-stream", "font/woff2", "image/png", null)) {
            val out = ByteArrayOutputStream()
            Http.respond(out, if (type == null) 204 else 200, type, if (type == null) ByteArray(0) else expected, "gzip")
            val response = out.toString(Charsets.ISO_8859_1)
            check(!response.contains("Content-Encoding:") && !response.contains("Vary:"), "Binary and empty responses stay unchanged: $type")
            if (type != null) check(response.substringAfter("\r\n\r\n").toByteArray(Charsets.ISO_8859_1).contentEquals(expected), "Binary response bytes: $type")
        }
        val loopback = exchange("GET /api/notes HTTP/1.1\r\nAccept-Encoding: gzip\r\n\r\n") { _, _ -> result }.first
        check(!loopback.contains("Content-Encoding:") && !loopback.contains("Vary:") && loopback.substringAfter("\r\n\r\n") == result.toString(), "WebView and USB ignore gzip even for large JSON")
        println("HTTP framing: $assertions assertions passed")
    }
}
