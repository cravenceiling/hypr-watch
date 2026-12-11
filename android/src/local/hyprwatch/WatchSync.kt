package local.hyprwatch

import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** One user-requested sync; automatic note checks and health captures keep their own schedules. */
class WatchSync(
    private val connect: () -> Unit,
    private val notes: () -> Unit,
    private val capture: () -> CompletableFuture<JSONObject>,
    private val health: () -> JSONObject,
    private val ingest: (JSONObject) -> Unit,
    lastSuccessAt: Long = 0,
    private val saveSuccess: (Long) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    enum class Phase(val running: Boolean) {
        IDLE(false), CONNECTING(true), NOTES(true), HEALTH(true), PROCESSING(true), DONE(false), FAILED(false),
    }

    data class State(
        val phase: Phase,
        val message: String,
        val startedAt: Long = 0,
        val finishedAt: Long = 0,
        val lastSuccessAt: Long = 0,
        val completed: Int = 0,
        val total: Int = 0,
        val error: String? = null,
        val skipped: List<String> = emptyList(),
    ) {
        fun json(): JSONObject = JSONObject()
            .put("state", phase.name.lowercase()).put("running", phase.running).put("message", message)
            .put("started_at", startedAt).put("finished_at", finishedAt).put("last_success_at", lastSuccessAt)
            .put("completed", completed).put("total", total).put("error", error ?: JSONObject.NULL)
            .put("skipped", org.json.JSONArray(skipped))
    }

    private val worker = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var state = if (lastSuccessAt > 0) State(Phase.DONE, "Sync complete", finishedAt = lastSuccessAt, lastSuccessAt = lastSuccessAt) else State(Phase.IDLE, "Not synced yet")

    fun status(): JSONObject = state.json()

    @Synchronized
    fun request(): JSONObject {
        if (state.phase.running) return JSONObject().put("started", false).put("sync", status())
        state = State(Phase.CONNECTING, "Connecting to watch", startedAt = clock(), lastSuccessAt = state.lastSuccessAt)
        worker.execute {
            try {
                try {
                    connect()
                } catch (e: Exception) {
                    if (NotesSync.rootCause(e) is TimeoutException) {
                        throw java.io.IOException("Watch did not respond. Is it nearby with Bluetooth on?")
                    }
                    throw e
                }
                // Authentication may already have started a capture; join it before checking the notes.
                val completion = capture()
                state = state.copy(phase = Phase.NOTES, message = "Syncing notes")
                val notesError = try {
                    notes()
                    null
                } catch (e: Exception) {
                    NotesSync.rootCause(e).message ?: "Could not sync notes"
                }
                poll(completion, notesError)
            } catch (e: Exception) {
                fail(NotesSync.rootCause(e).message ?: "Sync interrupted")
            }
        }
        return JSONObject().put("started", true).put("sync", status())
    }

    private fun poll(completion: CompletableFuture<JSONObject>, notesError: String?) {
        try {
            val finished = completion.isDone
            val h = if (finished) completion.get() else health()
            val skipped = h.getJSONArray("skipped")
            state = state.copy(
                phase = Phase.HEALTH,
                message = when (h.getString("state")) {
                    "fetching" -> "Fetching health files: ${h.getString("message").removePrefix("Fetching ")}"
                    "acking" -> "Acknowledging health files"
                    "waiting" -> "Waiting for the watch to accept health requests"
                    else -> "Listing health files"
                },
                completed = h.getInt("completed"),
                total = h.getInt("total"),
                skipped = (0 until skipped.length()).map { skipped.getString(it) },
            )
            if (!finished) {
                worker.schedule({ poll(completion, notesError) }, 500, TimeUnit.MILLISECONDS)
                return
            }
            state = state.copy(phase = Phase.PROCESSING, message = "Processing health files")
            val errors = ArrayList<String>()
            notesError?.let { errors.add(it) }
            if (h.getInt("errors") > 0) errors.add(h.getString("last_error"))
            if (h.getInt("deferred") > 0) errors.add("${h.getInt("deferred")} health files remain on the watch. Sync again to fetch them.")
            try {
                ingest(h)
            } catch (e: Exception) {
                errors.add(NotesSync.rootCause(e).message ?: "Could not process health files")
            }
            if (errors.isNotEmpty()) return fail(errors.joinToString(" "))
            val at = clock()
            saveSuccess(at)
            state = state.copy(phase = Phase.DONE, message = "Sync complete", finishedAt = at, lastSuccessAt = at)
        } catch (e: Exception) {
            fail(NotesSync.rootCause(e).message ?: "Sync interrupted")
        }
    }

    private fun fail(reason: String) {
        state = state.copy(phase = Phase.FAILED, message = "Sync failed", finishedAt = clock(), error = reason)
    }

    fun shutdown() {
        worker.shutdownNow()
    }
}
