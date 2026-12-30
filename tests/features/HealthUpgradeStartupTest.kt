package local.hyprwatch

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Service start with a slow health.db upgrade pending: the app's features install on the calling
 * thread without touching health.db, health routes wait for the upgrade and then answer from the
 * upgraded tables, and the music and alarm settings saved before it still apply. A failing upgrade
 * runs once, and every later call fails at once.
 */
object HealthUpgradeStartupTest {
    private var assertions = 0

    private fun check(b: Boolean, label: String) {
        assertions++
        if (!b) throw AssertionError(label)
    }

    /**
     * HealthStore's locking over sqlite-jdbc: the first call opens health.db through [OpenOnce] and
     * runs the upgrade from version 8, after [slow], under the store's lock, so every other call waits for it.
     */
    private class UpgradingStore(val sql: JdbcSql, private val slow: () -> Unit) : HealthFeature.Store, SettingsStore, HealthApi.Source {
        val tables = HealthTables(sql)

        @Volatile var openedBy: String? = null

        @Volatile var attempts = 0

        private val database = OpenOnce(this) {
            attempts++
            openedBy = Thread.currentThread().name
            sql.transaction {
                slow()
                tables.upgrade(8)
            }
        }

        private fun <T> locked(block: () -> T): T =
            synchronized(this) {
                database.get()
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

    /**
     * health.db as version 8 created it, frozen here so that each later migration runs from this
     * schema: the minutes' date index on date alone.
     */
    private val V8 = listOf(
        "CREATE TABLE health_files (id_hex TEXT NOT NULL,crc INTEGER NOT NULL,size INTEGER NOT NULL,raw BLOB NOT NULL," +
            "first_seen INTEGER NOT NULL,last_seen INTEGER NOT NULL,complete INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(id_hex,crc))",
        "CREATE TABLE settings (key TEXT PRIMARY KEY,value TEXT NOT NULL)",
        "CREATE TABLE health_minutes (time INTEGER NOT NULL,file_rank INTEGER NOT NULL,date TEXT NOT NULL,tz_offset INTEGER NOT NULL,steps INTEGER," +
            "active_calories INTEGER,distance_m INTEGER,heart_rate INTEGER,spo2 INTEGER,stress INTEGER,PRIMARY KEY(time,file_rank))",
        "CREATE TABLE health_daily (date TEXT NOT NULL,file_rank INTEGER NOT NULL,time INTEGER NOT NULL,tz_offset INTEGER NOT NULL,steps INTEGER," +
            "active_calories INTEGER,calories INTEGER,resting_hr INTEGER,avg_hr INTEGER,min_hr INTEGER,max_hr INTEGER,avg_spo2 INTEGER,min_spo2 INTEGER," +
            "avg_stress INTEGER,max_stress INTEGER,standing_hours INTEGER,PRIMARY KEY(date,file_rank))",
        "CREATE TABLE health_sleep (bed_time INTEGER NOT NULL,file_rank INTEGER NOT NULL,wakeup_time INTEGER NOT NULL,date TEXT NOT NULL," +
            "tz_offset INTEGER NOT NULL,finished INTEGER NOT NULL,breathing_quality INTEGER,total_minutes INTEGER,deep_minutes INTEGER,light_minutes INTEGER," +
            "rem_minutes INTEGER,awake_minutes INTEGER,stages TEXT NOT NULL,source INTEGER NOT NULL,win INTEGER NOT NULL DEFAULT 0," +
            "nap INTEGER NOT NULL DEFAULT 0,wake_count INTEGER,signals TEXT NOT NULL DEFAULT '[]',respiration_packets TEXT NOT NULL DEFAULT '[]'," +
            "efficiency INTEGER,latency_seconds INTEGER,in_bed_seconds INTEGER,into_bed_time INTEGER,leave_bed_time INTEGER,PRIMARY KEY(bed_time,file_rank))",
        "CREATE TABLE health_manual (time INTEGER NOT NULL,kind TEXT NOT NULL,file_rank INTEGER NOT NULL,date TEXT NOT NULL,tz_offset INTEGER NOT NULL," +
            "value INTEGER NOT NULL,PRIMARY KEY(time,kind,file_rank))",
        "CREATE TABLE health_workouts (start INTEGER NOT NULL,file_rank INTEGER NOT NULL,end_time INTEGER NOT NULL,date TEXT NOT NULL," +
            "tz_offset INTEGER NOT NULL,sport TEXT NOT NULL,active_seconds INTEGER,calories INTEGER,avg_hr INTEGER,max_hr INTEGER,min_hr INTEGER," +
            "steps INTEGER,distance_m INTEGER,PRIMARY KEY(start,file_rank))",
        "CREATE INDEX health_minutes_file ON health_minutes(file_rank)",
        "CREATE INDEX health_minutes_date ON health_minutes(date)",
        "CREATE INDEX health_daily_file ON health_daily(file_rank)",
        "CREATE INDEX health_sleep_file ON health_sleep(file_rank)",
        "CREATE INDEX health_sleep_date ON health_sleep(date)",
        "CREATE INDEX health_manual_file ON health_manual(file_rank)",
        "CREATE INDEX health_manual_date ON health_manual(date)",
        "CREATE INDEX health_workouts_file ON health_workouts(file_rank)",
        "CREATE INDEX health_workouts_date ON health_workouts(date)",
        "CREATE TABLE health_ingest (id_hex TEXT PRIMARY KEY,crc INTEGER NOT NULL,parser_version INTEGER NOT NULL,status TEXT NOT NULL," +
            "reason TEXT,ingested_at INTEGER NOT NULL,versions INTEGER NOT NULL DEFAULT 0,seq INTEGER NOT NULL DEFAULT 0)",
        "CREATE INDEX health_files_versions ON health_files(id_hex,first_seen,crc,complete)",
    )

    /** A version-8 health.db with one day's summary and the music and alarm settings a user saved. */
    private fun saved(): JdbcSql {
        val sql = JdbcSql()
        for (statement in V8) sql.exec(statement)
        val rank = HealthFileId(1_767_312_000, 4, 1, HealthFileType.ACTIVITY, 0, HealthDetailType.SUMMARY).rank
        sql.exec(
            "INSERT INTO health_daily VALUES (?,?,1767312000,3600,8421,312,2050,58,71,52,133,97,91,31,77,9)",
            DAY, rank,
        )
        sql.exec("INSERT INTO settings VALUES ('feature.music.settings',?)", JSONObject().put("enabled", false).toString())
        sql.exec("INSERT INTO settings VALUES ('feature.alarms.labels',?)", JSONObject().put("3", JSONObject().put("label", "Gym").put("time", "07:30").put("repeat", 0)).toString())
        return sql
    }

    /** Each schema object as type, name and its CREATE statement with whitespace collapsed. */
    private fun schema(sql: JdbcSql): List<String> =
        sql.rows("SELECT type,name,sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type,name").map { it.replace(Regex("\\s+"), " ") }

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

    /**
     * The upgrade throws: it runs once, and the status, health routes, settings, connect hooks and
     * file saves that follow fail at once with its error instead of running it again.
     */
    private fun failingUpgrade() {
        val store = UpgradingStore(saved()) { throw java.sql.SQLException("disk I/O error") }
        val logs = ArrayList<String>()
        val watch = FakeWatch { synchronized(logs) { logs.add(it) } }
        val health = HealthFeature(store, { path, query -> HealthApi(store).route("GET", path, query) }, { JSONObject() })
        val features = Features(appFeatures(health, listener) { false }, store, FakePhone()) { synchronized(logs) { logs.add(it) } }
        features.install(watch)
        check(store.attempts == 0, "Install opens nothing: ${store.attempts}")

        val first = runCatching { store.count() }.exceptionOrNull()
        check(first is java.sql.SQLException && first.message == "disk I/O error", "The first call fails with the upgrade's error: $first")
        val status = JSONObject().also(features::status)
        val routed = runCatching { routeDays(features) }.exceptionOrNull()
        watch.connected = true
        features.connected()
        val saved = runCatching { store.save(ByteArray(7), 1, ByteArray(8), true, 1) }.exceptionOrNull()
        val later = runCatching { store.setting("profile") }.exceptionOrNull()
        check(store.attempts == 1, "The failing upgrade ran once: ${store.attempts}")
        for ((what, e) in listOf("route" to routed, "save" to saved, "setting" to later)) {
            check(e is IllegalStateException && e.message == "Health database did not open" && e.cause === first, "A later $what rethrows the first failure: $e")
        }
        check(status.getJSONObject("music").getString("error") == "Status unavailable (IllegalStateException)", "Music's status shows the failure: $status")
        check(synchronized(logs) { logs.any { it.startsWith("music connect hook failed: Health database did not open") } }, "Connect hooks fail at once: $logs")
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
        check(store.attempts == 1, "health.db opened once: ${store.attempts}")
        val fresh = JdbcSql().also { HealthTables(it).create() }
        check(schema(store.sql) == schema(fresh), "The frozen version 8 upgrades to the current schema: ${schema(store.sql) - schema(fresh).toSet()}")

        failingUpgrade()
        println("Health upgrade at startup: install took $installMs ms during the upgrade; $assertions assertions passed")
    }
}
