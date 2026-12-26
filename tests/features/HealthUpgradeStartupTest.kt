package local.hyprwatch

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Service start with a slow health.db upgrade pending: the app's features install on the calling
 * thread without touching health.db, health routes wait for the upgrade and then answer from the
 * upgraded tables, and the music and alarm settings saved before it still apply.
 */
object HealthUpgradeStartupTest {
    private var assertions = 0

    private fun check(b: Boolean, label: String) {
        assertions++
        if (!b) throw AssertionError(label)
    }

    /**
     * HealthStore's locking over sqlite-jdbc: the first call opens health.db and runs the v8 to v9
     * upgrade, after [slow], under the store's lock, so every other call waits for it.
     */
    private class UpgradingStore(private val sql: JdbcSql, private val slow: () -> Unit) : HealthFeature.Store, SettingsStore, HealthApi.Source {
        val tables = HealthTables(sql)
        private var open = false

        @Volatile var openedBy: String? = null

        private fun <T> locked(block: () -> T): T =
            synchronized(this) {
                if (!open) {
                    openedBy = Thread.currentThread().name
                    sql.transaction {
                        slow()
                        tables.upgrade(8)
                    }
                    open = true
                }
                block()
            }

        override fun oversized(): Set<String> = locked { tables.oversized() }

        override fun oversized(id: ByteArray, size: Long, at: Long) = locked { tables.oversized(id, size, at) }

        override fun seen(ids: List<ByteArray>, at: Long): Set<String> = locked { tables.seen(ids, at) }

        override fun save(id: ByteArray, crc: Long, data: ByteArray, complete: Boolean, at: Long): Boolean = locked { tables.save(id, crc, data, complete, at) }

        override fun list(): JSONArray = locked { tables.list() }

        override fun count(): Long = locked { tables.count() }

        override fun file(idHex: String, crc: Long?): JSONObject? = locked { tables.file(idHex, crc) }

        override fun setting(key: String): String? = locked { tables.setting(key) }

        override fun setting(key: String, value: String) = locked { tables.setting(key, value) }

        override fun profile(): JSONObject? = setting("profile")?.let { JSONObject(it) }

        override fun profile(p: JSONObject) = setting("profile", p.toString())

        override fun dailySummaries(from: String, to: String) = locked { tables.dailySummaries(from, to) }

        override fun forEachMinute(from: String, to: String, block: (MinuteRow) -> Unit) = locked { tables.forEachMinute(from, to, block) }

        override fun sleepSessions(from: String, to: String, limit: Int, includeSignals: Boolean) = locked { tables.sleepSessions(from, to, limit, includeSignals) }

        override fun manualSamples(from: String, to: String, limit: Int) = locked { tables.manualSamples(from, to, limit) }

        override fun workouts(from: String, to: String, limit: Int) = locked { tables.workouts(from, to, limit) }

        override fun parseReport() = locked { tables.parseReport() }
    }

    private val listener = object : NotificationsFeature.ListenerSettings {
        override fun get(): JSONObject = JSONObject()

        override fun put(input: JSONObject): JSONObject = input

        override fun openAccess(): Boolean = false
    }

    private const val DAY = "2026-01-02"
    private const val DAYS = "/api/health/days?from=$DAY&to=$DAY"

    /** A schema-9 health.db with one day's summary and the music and alarm settings a user saved. */
    private fun saved(): JdbcSql {
        val sql = JdbcSql()
        val tables = HealthTables(sql)
        tables.create()
        val id = HealthFileId(1_767_312_000, 4, 1, HealthFileType.ACTIVITY, 0, HealthDetailType.SUMMARY).toHex()
        val daily = DailyRow(DAY, 1_767_312_000, 3600, 8_421, 312, 2_050, 58, 71, 52, 133, 97, 91, 31, 77, 9)
        tables.replace(id, IngestMark(0x1234, HealthIngest.PARSER_VERSION, 1), HealthRows(daily = listOf(daily)), IngestOutcome("parsed", null), 1)
        tables.setting("feature.music.settings", JSONObject().put("enabled", false).toString())
        tables.setting("feature.alarms.labels", JSONObject().put("3", JSONObject().put("label", "Gym").put("time", "07:30").put("repeat", 0)).toString())
        return sql
    }

    private fun routeDays(features: Features): JSONObject = features.route("GET", DAYS, JSONObject())!!

    /** What the routes answer with no upgrade pending: the same database, opened before features install. */
    private fun reference(): JSONObject {
        val store = UpgradingStore(saved()) {}
        store.count()
        val health = HealthFeature(store, { path, query -> HealthApi(store).route("GET", path, query) }, { JSONObject() })
        val features = Features(appFeatures(health, listener) { false }, store, FakePhone()) {}
        features.install(FakeWatch {})
        return routeDays(features)
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val expected = reference()
        val day = expected.getJSONArray("days").getJSONObject(0)
        check(
            expected.getJSONArray("days").length() == 1 && day.getString("date") == DAY && day.getInt("steps") == 8_421 && day.getInt("calories") == 2_050 &&
                day.getInt("resting_hr") == 58 && day.getInt("max_hr") == 133 && day.getInt("min_spo2") == 91 && day.getInt("standing_hours") == 9 && day.isNull("sleep_minutes"),
            "The day as stored: $expected",
        )

        val upgrading = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val store = UpgradingStore(saved()) {
            upgrading.countDown()
            // Until the test lets it finish, or 3 s, so a build that installs on the upgrade fails instead of hanging.
            finish.await(3, TimeUnit.SECONDS)
        }
        // As at service start: the ingest thread's first pass opens health.db and runs the upgrade.
        val ingest = Thread({ store.count() }, "health-ingest").apply { start() }
        check(upgrading.await(5, TimeUnit.SECONDS), "The upgrade started")

        val logs = ArrayList<String>()
        val watch = FakeWatch { synchronized(logs) { logs.add(it) } }
        val started = System.nanoTime()
        val health = HealthFeature(store, { path, query -> HealthApi(store).route("GET", path, query) }, { JSONObject() })
        val features = Features(appFeatures(health, listener) { false }, store, FakePhone()) { synchronized(logs) { logs.add(it) } }
        features.install(watch)
        val installMs = (System.nanoTime() - started) / 1_000_000
        check(installMs < 300, "Feature install on the calling thread took $installMs ms while health.db upgraded")
        check(store.openedBy == "health-ingest", "Only the ingest thread opened health.db: ${store.openedBy}")

        var answer: JSONObject? = null
        val http = Thread({ answer = routeDays(features) }, "http").apply { start() }
        http.join(200)
        check(http.isAlive && answer == null, "A health route waits for the upgrade instead of answering before it")
        finish.countDown()
        ingest.join(5_000)
        http.join(5_000)
        check(answer?.similar(expected) == true, "After the upgrade the route answers as without one: $answer")

        // Settings saved before the upgrade apply once read.
        val status = JSONObject().also(features::status)
        check(!status.getJSONObject("music").getBoolean("enabled"), "Music stays off: ${status.getJSONObject("music")}")
        watch.connected = true
        features.connected()
        val alarm = Proto.join(Proto.num(1, 3), Proto.bytes(2, Proto.join(Proto.bytes(2, Proto.join(Proto.num(1, 7), Proto.num(2, 30))), Proto.num(3, 0), Proto.num(5, 1), Proto.num(7, 2))))
        watch.handlers.getValue(17 to 0)(Proto.decode(Proto.command(17, 0, Proto.bytes(19, Proto.bytes(1, Proto.join(Proto.bytes(1, alarm), Proto.num(2, 10)))))))
        val alarms = features.route("GET", "/api/alarms", JSONObject())!!.getJSONArray("alarms")
        check(alarms.length() == 1 && alarms.getJSONObject(0).getString("label") == "Gym" && alarms.getJSONObject(0).getString("time") == "07:30", "The saved alarm label shows: $alarms")
        check(synchronized(logs) { logs.none { it.contains("failed") } }, "No feature failed: $logs")
        println("Health upgrade at startup: install took $installMs ms during the upgrade; $assertions assertions passed")
    }
}
