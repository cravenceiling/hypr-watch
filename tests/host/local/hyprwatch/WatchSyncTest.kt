package local.hyprwatch

import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object WatchSyncTest {
    private var assertions = 0

    private fun check(value: Boolean, label: String) {
        assertions++
        if (!value) throw AssertionError(label)
    }

    private fun await(sync: WatchSync, phase: String): JSONObject {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            val s = sync.status()
            if (s.getString("state") == phase) return s
            Thread.sleep(5)
        }
        throw AssertionError("Expected $phase, got ${sync.status()}")
    }

    private fun health(state: String = "idle", errors: Int = 0, reason: String = "", deferred: Int = 0): JSONObject = JSONObject()
        .put("state", state).put("message", "Fetching 3 of 8").put("fetched", 2).put("failed", 0).put("completed", 2).put("total", 8)
        .put("errors", errors).put("last_error", reason).put("deferred", deferred).put("skipped", org.json.JSONArray())

    @JvmStatic
    fun main(args: Array<String>) {
        val connected = CountDownLatch(1)
        val noted = CountDownLatch(1)
        val processed = CountDownLatch(1)
        val healthDone = CompletableFuture<JSONObject>()
        var connects = 0
        var captures = 0
        var notes = 0
        var saved = 0L
        val sync = WatchSync(
            connect = { connects++; connected.await() },
            notes = { notes++; noted.await() },
            capture = { captures++; healthDone },
            health = { health("fetching") },
            ingest = { processed.await() },
            saveSuccess = { saved = it },
            clock = { 123_000L },
        )
        try {
            check(sync.status().getString("state") == "idle" && sync.status().getLong("last_success_at") == 0L, "Never synced")
            val started = sync.request()
            check(started.getBoolean("started") && started.getJSONObject("sync").getString("state") == "connecting", "Request returns the connecting phase")
            val joined = sync.request()
            check(!joined.getBoolean("started") && joined.getJSONObject("sync").getLong("started_at") == 123_000L, "Second request joins this run")
            connected.countDown()
            val noteState = await(sync, "notes")
            check(noteState.getString("message") == "Syncing notes" && noteState.getBoolean("running"), "Notes progress remains readable while its worker waits")
            check(!sync.request().getBoolean("started"), "Join while notes sync")
            noted.countDown()
            val fetching = await(sync, "health")
            check(fetching.getString("message") == "Fetching health files: 3 of 8" && fetching.getInt("completed") == 2 && fetching.getInt("total") == 8, "Public progress includes literal file counts")
            check(!sync.request().getBoolean("started"), "Join while fetching")
            healthDone.complete(health().put("fetched", 8).put("completed", 8))
            val processing = await(sync, "processing")
            check(processing.getBoolean("running") && processing.getLong("last_success_at") == 0L, "Capture alone is not success")
            check(!sync.request().getBoolean("started"), "Join while processing")
            processed.countDown()
            val done = await(sync, "done")
            check(!done.getBoolean("running") && done.getLong("finished_at") == 123_000L && done.getLong("last_success_at") == 123_000L && done.isNull("error"), "Success has a timestamp and no error")
            check(connects == 1 && captures == 1 && notes == 1 && saved == 123_000L, "Joined requests run and persist once")
        } finally {
            connected.countDown(); noted.countDown(); processed.countDown(); sync.shutdown()
        }

        var failConnect = true
        val retry = WatchSync(
            connect = { if (failConnect) throw IOException("Turn on phone Bluetooth") },
            notes = {}, capture = { CompletableFuture.completedFuture(health()) }, health = { health() }, ingest = {},
            lastSuccessAt = 100L, clock = { 200L },
        )
        try {
            check(retry.status().getString("state") == "done" && retry.status().getLong("last_success_at") == 100L, "Last success survives a service restart")
            retry.request()
            val failed = await(retry, "failed")
            check(failed.getString("error") == "Turn on phone Bluetooth" && failed.getLong("last_success_at") == 100L && failed.getLong("finished_at") == 200L, "Connection failure keeps its reason and prior success")
            failConnect = false
            check(retry.request().getBoolean("started"), "A failed run can retry")
            check(await(retry, "done").isNull("error"), "A successful retry clears the old error")
        } finally { retry.shutdown() }

        val timeout = WatchSync(
            connect = { throw java.util.concurrent.TimeoutException() }, notes = {},
            capture = { CompletableFuture.completedFuture(health()) }, health = { health() }, ingest = {},
        )
        try {
            timeout.request()
            check(await(timeout, "failed").getString("error") == "Watch did not respond. Is it nearby with Bluetooth on?", "A connect timeout has a readable reason")
        } finally { timeout.shutdown() }

        val skipped = org.json.JSONArray().put("1 health file on the watch is too large to fetch and was left there")
        var processedIds = ""
        val warning = WatchSync(
            connect = {}, notes = {},
            capture = { CompletableFuture.completedFuture(health().put("completed", 3).put("skipped", skipped).put("file_ids", org.json.JSONArray().put("saved"))) },
            health = { health() }, ingest = { processedIds = it.getJSONArray("file_ids").getString(0) },
        )
        try {
            warning.request()
            val done = await(warning, "done")
            check(done.isNull("error") && done.getJSONArray("skipped").toString() == skipped.toString(), "An oversized file is reported as skipped without failing the sync")
            check(processedIds == "saved" && done.getInt("completed") == 3, "Processing uses this capture's saved ids and progress includes skipped files")
        } finally { warning.shutdown() }

        val oversizedDone = CompletableFuture<JSONObject>()
        val oversizedProgress = WatchSync(
            connect = {}, notes = {}, capture = { oversizedDone },
            health = { health("fetching").put("fetched", 0).put("completed", 0).put("total", 1).put("skipped", skipped) },
            ingest = {},
        )
        try {
            oversizedProgress.request()
            check(await(oversizedProgress, "health").getInt("completed") == 0, "An oversized file still downloading is not complete")
            oversizedDone.complete(health(errors = 1, reason = "Timed out waiting for health file").put("fetched", 0).put("failed", 1).put("completed", 1).put("total", 1).put("skipped", skipped))
            val failed = await(oversizedProgress, "failed")
            check(failed.getInt("completed") == 1 && failed.getInt("total") == 1, "An oversized file that timed out contributes once despite its warning")
        } finally { oversizedProgress.shutdown() }

        var ingests = 0
        val partial = WatchSync(
            connect = {}, notes = { throw IOException("The watch is full") },
            capture = { CompletableFuture.completedFuture(health(errors = 1, reason = "Watch did not list health files", deferred = 2)) },
            health = { health() }, ingest = { ingests++; throw IOException("Ingest failed: disk full") }, clock = { 300L },
        )
        try {
            partial.request()
            val failed = await(partial, "failed")
            check(failed.getString("error") == "The watch is full Watch did not list health files 2 health files remain on the watch. Sync again to fetch them. Ingest failed: disk full", "Notes, capture, deferred files and processing failures are visible")
            check(ingests == 1 && failed.getLong("last_success_at") == 0L, "Health still processes when notes fail; partial work never reports success")
        } finally { partial.shutdown() }
        println("Combined sync phases, joining, progress, completion, failures and retry: $assertions assertions passed")
    }
}
