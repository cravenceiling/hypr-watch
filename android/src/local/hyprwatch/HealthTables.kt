package local.hyprwatch

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.util.Base64
import java.util.TreeSet

/** The few SQLite calls health storage makes, so the same SQL runs on Android and, in host tests, over JDBC. */
interface HealthSql {
    /** Arguments are Long, Int, String, ByteArray or null. */
    fun exec(sql: String, vararg args: Any?)

    /** Rows changed. */
    fun update(sql: String, vararg args: Any?): Int

    /** Runs [sql] once per row, binding [values] of it. */
    fun <T> insertAll(sql: String, rows: List<T>, values: (T) -> Array<Any?>)

    /** Query arguments are bound as text; column affinity converts them where a column is numeric. */
    fun <T> query(sql: String, args: List<String>, read: (Row) -> T): T

    fun <T> transaction(block: () -> T): T

    /** A cursor before its first row; columns count from 0. */
    interface Row {
        fun next(): Boolean

        fun isNull(i: Int): Boolean

        fun long(i: Int): Long

        fun string(i: Int): String

        fun blob(i: Int): ByteArray

        fun int(i: Int): Int? = if (isNull(i)) null else long(i).toInt()
    }
}

/**
 * Raw health files, derived rows and settings in `health.db`, apart from Android so host tests run
 * this SQL on real SQLite. A file id can have several versions, because today's files grow under
 * the same id; a version is its exact bytes. Its key (column `crc`) is the CRC-32 HealthCapture
 * names, plus n * 2^32 for the n-th other version with that CRC-32 (a damaged file's CRC-32 can
 * repeat). `complete` marks a version fetched from the past list (see [HealthCapture]). Callers
 * serialize access (see HealthStore). With [watchOnly] the reads leave out imported rows, for the
 * Health Connect export: the app that recorded them may have written them to Health Connect already.
 */
class HealthTables(private val sql: HealthSql, private val watchOnly: Boolean = false) : HealthIngest.Store, HealthConnectExport.Source {
    /**
     * On each open. A stored file is acked and the watch then deletes it, so a commit must reach the
     * disk before it returns: in WAL mode NORMAL can lose the last commits on a power cut, FULL cannot.
     */
    fun configure() = sql.exec("PRAGMA synchronous=FULL")

    fun create() {
        createFiles("health_files")
        sql.exec("CREATE TABLE settings (key TEXT PRIMARY KEY,value TEXT NOT NULL)")
        createDerived()
        sql.exec(FILES_INDEX)
    }

    fun upgrade(oldVersion: Int) {
        when (oldVersion) {
            1 -> {
                // Version 1 kept one copy per id. Its CRC-32 is the file's last 4 bytes.
                createFiles("health_files_v2")
                val ids = sql.query("SELECT id_hex,substr(raw,size-3,4) FROM health_files", emptyList()) { c ->
                    val out = ArrayList<Pair<String, Long>>()
                    while (c.next()) out.add(c.string(0) to HealthCapture.u32le(c.blob(1), 0))
                    out
                }
                for ((id, crc) in ids) {
                    sql.exec(
                        "INSERT INTO health_files_v2(id_hex,crc,size,raw,first_seen,last_seen) " +
                            "SELECT id_hex,?,size,raw,first_seen,last_seen FROM health_files WHERE id_hex=?",
                        crc, id,
                    )
                }
                sql.exec("DROP TABLE health_files")
                sql.exec("ALTER TABLE health_files_v2 RENAME TO health_files")
                // Version 1 stored a made-up profile here; only a profile the user enters is sent now.
                sql.exec("DELETE FROM settings WHERE key='user_info'")
            }
            // Whether older versions were complete is unknown, so each past file is fetched once more.
            2 -> sql.exec("ALTER TABLE health_files ADD COLUMN complete INTEGER NOT NULL DEFAULT 0")
            3 -> {}
            // Version 4 kept one row per key, so overlapping files depended on ingest order; ingest rebuilds them.
            4 -> for (t in DERIVED + "health_ingest") sql.exec("DROP TABLE $t")
            // Marks without a version count make every id pending once.
            5 -> sql.exec("ALTER TABLE health_ingest ADD COLUMN versions INTEGER NOT NULL DEFAULT 0")
            6, 7, 8, 9, 10 -> {}
            else -> throw IllegalStateException("Unsupported database upgrade")
        }
        if (oldVersion < 5) createDerived()
        // Marks from before ingest numbers count as ingested before every export.
        if (oldVersion in 5..6) sql.exec("ALTER TABLE health_ingest ADD COLUMN seq INTEGER NOT NULL DEFAULT 0")
        if (oldVersion in 5..7) {
            // Android 8 ships SQLite without RENAME COLUMN; copy the rows in the upgrade transaction.
            sql.exec("ALTER TABLE health_sleep RENAME TO health_sleep_old")
            createSleep()
            val columns = "bed_time,file_rank,wakeup_time,date,tz_offset,finished,quality,total_minutes,deep_minutes,light_minutes,rem_minutes,awake_minutes,stages,source,win"
            sql.exec("INSERT INTO health_sleep(${columns.replace("quality", "breathing_quality")}) SELECT $columns FROM health_sleep_old")
            sql.exec("DROP TABLE health_sleep_old")
            sql.exec("CREATE INDEX health_sleep_file ON health_sleep(file_rank)")
            sql.exec("CREATE INDEX health_sleep_date ON health_sleep(date)")
        }
        // Version 9 adds file_rank to the minutes' date index, so the imported-day checks read only the index.
        if (oldVersion in 5..8) {
            sql.exec("DROP INDEX health_minutes_date")
            sql.exec(MINUTES_DATE_INDEX)
        }
        if (oldVersion in 5..10) sql.exec(SLEEP_LENGTH_INDEX)
        if (oldVersion in 5..9) sql.exec(MINUTE_HOURS)
        // Every upgrade empties the totals, so a version that changes which minute rows the reads show
        // changes them too. Ingest builds them again in chunks (buildPendingMinuteHours): building all of
        // them here would hold the database for seconds, and Bluetooth file saves wait on it.
        sql.exec("DELETE FROM health_minute_hours")
        setting(MINUTE_HOURS_UNBUILT, "9999-12-31")
        sql.exec(FILES_INDEX)
    }

    // Rows parsed from raw files, every file's own, tagged with its HealthFileId.rank. Reads show per
    // key the row from the highest-ranked file (latest()), and for sleep the rows marked win=1 by
    // HealthIngest.sleepWinners, so the tables depend only on which rows each file id has. Ingest can
    // rebuild every table from health_files.
    private fun createDerived() {
        sql.exec(
            "CREATE TABLE health_minutes (time INTEGER NOT NULL,file_rank INTEGER NOT NULL,date TEXT NOT NULL,tz_offset INTEGER NOT NULL,steps INTEGER," +
                "active_calories INTEGER,distance_m INTEGER,heart_rate INTEGER,spo2 INTEGER,stress INTEGER,PRIMARY KEY(time,file_rank))",
        )
        sql.exec(
            "CREATE TABLE health_daily (date TEXT NOT NULL,file_rank INTEGER NOT NULL,time INTEGER NOT NULL,tz_offset INTEGER NOT NULL,steps INTEGER," +
                "active_calories INTEGER,calories INTEGER,resting_hr INTEGER,avg_hr INTEGER,min_hr INTEGER,max_hr INTEGER,avg_spo2 INTEGER,min_spo2 INTEGER," +
                "avg_stress INTEGER,max_stress INTEGER,standing_hours INTEGER,PRIMARY KEY(date,file_rank))",
        )
        sql.exec(MINUTE_HOURS)
        createSleep()
        sql.exec(
            "CREATE TABLE health_manual (time INTEGER NOT NULL,kind TEXT NOT NULL,file_rank INTEGER NOT NULL,date TEXT NOT NULL,tz_offset INTEGER NOT NULL," +
                "value INTEGER NOT NULL,PRIMARY KEY(time,kind,file_rank))",
        )
        sql.exec(
            "CREATE TABLE health_workouts (start INTEGER NOT NULL,file_rank INTEGER NOT NULL,end_time INTEGER NOT NULL,date TEXT NOT NULL," +
                "tz_offset INTEGER NOT NULL,sport TEXT NOT NULL,active_seconds INTEGER,calories INTEGER,avg_hr INTEGER,max_hr INTEGER,min_hr INTEGER," +
                "steps INTEGER,distance_m INTEGER,PRIMARY KEY(start,file_rank))",
        )
        for (t in DERIVED) {
            sql.exec("CREATE INDEX ${t}_file ON $t(file_rank)")
            when (t) {
                "health_daily" -> {}
                "health_minutes" -> sql.exec(MINUTES_DATE_INDEX)
                else -> sql.exec("CREATE INDEX ${t}_date ON $t(date)")
            }
        }
        sql.exec(SLEEP_LENGTH_INDEX)
        // versions: how many versions the id had when ingested; a new one makes the id pending again.
        // seq: the ingest's number (see ingestSeq).
        sql.exec(
            "CREATE TABLE health_ingest (id_hex TEXT PRIMARY KEY,crc INTEGER NOT NULL,parser_version INTEGER NOT NULL,status TEXT NOT NULL," +
                "reason TEXT,ingested_at INTEGER NOT NULL,versions INTEGER NOT NULL DEFAULT 0,seq INTEGER NOT NULL DEFAULT 0)",
        )
    }

    private fun createSleep() {
        sql.exec(
            "CREATE TABLE health_sleep (bed_time INTEGER NOT NULL,file_rank INTEGER NOT NULL,wakeup_time INTEGER NOT NULL,date TEXT NOT NULL," +
                "tz_offset INTEGER NOT NULL,finished INTEGER NOT NULL,breathing_quality INTEGER,total_minutes INTEGER,deep_minutes INTEGER,light_minutes INTEGER," +
                "rem_minutes INTEGER,awake_minutes INTEGER,stages TEXT NOT NULL,source INTEGER NOT NULL,win INTEGER NOT NULL DEFAULT 0," +
                "${SLEEP_ADDITIONS.joinToString(",")},PRIMARY KEY(bed_time,file_rank))",
        )
    }

    private fun createFiles(table: String) {
        sql.exec(
            "CREATE TABLE $table (id_hex TEXT NOT NULL,crc INTEGER NOT NULL,size INTEGER NOT NULL,raw BLOB NOT NULL," +
                "first_seen INTEGER NOT NULL,last_seen INTEGER NOT NULL,complete INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(id_hex,crc))",
        )
    }

    fun oversized(): Set<String> = JSONObject(setting("oversized_files") ?: "{}").keys().asSequence().toSet()

    fun oversized(id: ByteArray, size: Long, at: Long) {
        val records = JSONObject(setting("oversized_files") ?: "{}")
        records.put(HealthCapture.hex(id), JSONObject().put("size", size).put("seen_at", at))
        setting("oversized_files", records.toString())
    }

    /** HealthCapture.Files.seen. */
    fun seen(ids: List<ByteArray>, at: Long): Set<String> =
        sql.transaction {
            val found = HashSet<String>()
            for (id in ids) {
                val hex = HealthCapture.hex(id)
                val n = sql.update(
                    "UPDATE health_files SET last_seen=? WHERE rowid=(SELECT rowid FROM health_files WHERE id_hex=? AND complete=1 ORDER BY first_seen DESC LIMIT 1)",
                    at, hex,
                )
                if (n > 0) found.add(hex)
            }
            found
        }

    /**
     * HealthCapture.Files.save: true when [data] is a new version. The same bytes again only update
     * the stored version; other bytes with the CRC-32 [crc] get the next free key. Either way [data]
     * is stored, byte for byte, when this returns.
     */
    fun save(id: ByteArray, crc: Long, data: ByteArray, complete: Boolean, at: Long): Boolean {
        val hex = HealthCapture.hex(id)
        val flag = if (complete) 1L else 0L
        // SQLite compares BLOBs byte for byte; size first, so a version of another size is not read.
        val same = "WHERE id_hex=? AND (crc & $CRC_MASK)=? AND size=? AND raw=?"
        if (sql.update("UPDATE health_files SET last_seen=?,complete=max(complete,?) $same", at, flag, hex, crc, data.size, data) > 0) return false
        val slot = sql.query("SELECT coalesce(max(crc >> 32) + 1,0) FROM health_files WHERE id_hex=? AND (crc & $CRC_MASK)=$crc", listOf(hex)) { c ->
            c.next()
            c.long(0)
        }
        sql.exec("INSERT INTO health_files(id_hex,crc,size,raw,first_seen,last_seen,complete) VALUES (?,?,?,?,?,?,?)", hex, crc + (slot shl 32), data.size, data, at, at, flag)
        return true
    }

    /** Files with their versions, oldest first. */
    fun list(): JSONArray {
        val files = LinkedHashMap<String, JSONArray>()
        sql.query("SELECT id_hex,crc,size,first_seen,last_seen,complete FROM health_files ORDER BY first_seen,id_hex", emptyList()) { c ->
            while (c.next()) {
                files.getOrPut(c.string(0)) { JSONArray() }.put(
                    JSONObject().put("crc32", crcHex(c.long(1))).put("size", c.long(2)).put("first_seen", c.long(3)).put("last_seen", c.long(4))
                        .put("complete", c.long(5) != 0L),
                )
            }
        }
        val a = JSONArray()
        for ((id, versions) in files) {
            a.put(JSONObject().put("id", id).put("versions", versions))
        }
        return a
    }

    /** Distinct file ids. */
    fun count(): Long = sql.query("SELECT COUNT(DISTINCT id_hex) FROM health_files", emptyList()) { c -> if (c.next()) c.long(0) else 0L }

    /** One version with its raw bytes as base64, the newest when [crc] is null; null if absent. */
    fun file(idHex: String, crc: Long?): JSONObject? {
        val filter = if (crc == null) listOf(idHex) else listOf(idHex, crc.toString())
        var version = 0L
        val j = sql.query(
            "SELECT crc,size,first_seen,last_seen,complete FROM health_files WHERE id_hex=?" + (if (crc == null) "" else " AND crc=?") + " ORDER BY first_seen DESC LIMIT 1",
            filter,
        ) { c ->
            if (!c.next()) {
                null
            } else {
                version = c.long(0)
                JSONObject().put("id", idHex).put("crc32", crcHex(version)).put("size", c.long(1)).put("first_seen", c.long(2)).put("last_seen", c.long(3))
                    .put("complete", c.long(4) != 0L)
            }
        } ?: return null
        val raw = slices(idHex, version, j.getLong("size")) ?: return null
        return j.put("raw_base64", Base64.getEncoder().encodeToString(raw))
    }

    // Read in slices: an Android cursor window holds about 2 MB and files may be up to 4 MB.
    private fun slices(idHex: String, crc: Long, size: Long): ByteArray? {
        val key = listOf(idHex, crc.toString())
        val out = ByteArrayOutputStream()
        var offset = 0L
        while (offset < size) {
            val slice = sql.query("SELECT substr(raw,${offset + 1},$SLICE) FROM health_files WHERE id_hex=? AND crc=?", key) { c ->
                if (c.next()) c.blob(0) else null
            } ?: return null
            out.write(slice)
            offset += SLICE
        }
        return out.toByteArray()
    }

    override fun setting(key: String): String? = sql.query("SELECT value FROM settings WHERE key=?", listOf(key)) { c -> if (c.next()) c.string(0) else null }

    override fun setting(key: String, value: String) = sql.exec("INSERT OR REPLACE INTO settings(key,value) VALUES (?,?)", key, value)

    // ---- ingest (HealthIngest.Store) ----

    // seq is the rowid. health_files has no INTEGER PRIMARY KEY, nothing deletes its rows and nothing
    // runs VACUUM, so SQLite gives each new row max(rowid)+1 and a row commits after every lower one.
    override fun lastSeq(): Long = sql.query("SELECT coalesce(max(rowid),0) FROM health_files", emptyList()) { c -> if (c.next()) c.long(0) else 0L }

    /** Every version. */
    fun versions(): List<FileVersion> = versions(0, Long.MAX_VALUE)

    /** Every mark. */
    fun ingested(): Map<String, IngestMark> = ingested(0, Long.MAX_VALUE)

    // Reads only health_files_versions, never the rows, whose raw BLOB puts these columns on overflow
    // pages. Android reads a long result in windows, running the query again for each one; the bound
    // on rowid keeps a version saved meanwhile from shifting the rows between windows.
    override fun versions(after: Long, through: Long): List<FileVersion> =
        sql.query("SELECT id_hex,crc,first_seen,rowid FROM health_files INDEXED BY health_files_versions WHERE ${since(after)}", sinceArgs(after, through)) { c ->
            val out = ArrayList<FileVersion>()
            while (c.next()) out.add(FileVersion(c.string(0), c.long(1), c.long(2), c.long(3)))
            out
        }

    override fun ingested(after: Long, through: Long): Map<String, IngestMark> =
        sql.query(
            "SELECT id_hex,crc,parser_version,versions FROM health_ingest" + if (after == 0L) "" else " WHERE $ADDED",
            if (after == 0L) emptyList() else listOf(after.toString(), through.toString()),
        ) { c ->
            val out = HashMap<String, IngestMark>()
            while (c.next()) out[c.string(0)] = IngestMark(c.long(1), c.long(2).toInt(), c.long(3).toInt())
            out
        }

    /** The ids HealthIngest.pending() would return for [versions] and [ingested] with the same arguments, for the equivalence tests. */
    fun pendingIds(parserVersion: Int, after: Long = 0, through: Long = Long.MAX_VALUE): Set<String> =
        sql.query(pendingSql(after), sinceArgs(after, through) + parserVersion.toString()) { c ->
            val out = HashSet<String>()
            while (c.next()) out.add(c.string(0))
            out
        }

    /** Every pending id's count, for the equivalence tests. */
    fun pendingCount(parserVersion: Int): Int = pendingCount(parserVersion, 0, Long.MAX_VALUE)

    override fun pendingCount(parserVersion: Int, after: Long, through: Long): Int =
        sql.query("SELECT COUNT(*) FROM (${pendingSql(after)})", sinceArgs(after, through) + parserVersion.toString()) { c -> c.next(); c.long(0).toInt() }

    override fun raw(idHex: String, crc: Long): ByteArray? {
        val size = sql.query("SELECT size FROM health_files WHERE id_hex=? AND crc=?", listOf(idHex, crc.toString())) { c -> if (c.next()) c.long(0) else null }
            ?: return null
        return slices(idHex, crc, size)
    }

    override fun forgetIngested() = sql.exec("DELETE FROM health_ingest")

    override fun replace(idHex: String, mark: IngestMark, rows: HealthRows, outcome: IngestOutcome, at: Long) {
        val rank = requireNotNull(HealthFileId.fromHex(idHex)) { "Invalid file id" }.rank
        sql.transaction {
            // The times the file's nights covered before and after; a night covers bed to wakeup time, or its bed time if it wakes earlier.
            var span = sql.query("SELECT min(bed_time),max(max(bed_time,wakeup_time)) FROM health_sleep WHERE file_rank=?", listOf(rank.toString())) { c ->
                if (c.next() && !c.isNull(0)) longArrayOf(c.long(0), c.long(1)) else null
            }
            writeMinutes("file_rank=$rank", emptyList(), rows.minutes, rank)
            for (t in DERIVED - "health_minutes") sql.exec("DELETE FROM $t WHERE file_rank=?", rank)
            insert(DAILY, rows.daily, rank)
            insert(SLEEP, rows.sleep, rank)
            insert(MANUAL, rows.manual, rank)
            insert(WORKOUTS, rows.workouts, rank)
            for (r in rows.sleep) {
                val end = maxOf(r.bedTime, r.wakeupTime)
                span = span?.let { longArrayOf(minOf(it[0], r.bedTime), maxOf(it[1], end)) } ?: longArrayOf(r.bedTime, end)
            }
            if (span != null) markSleepWinners(span)
            val seq = ingestSeq() + 1
            setting(INGEST_SEQ, seq.toString())
            sql.exec(
                "INSERT OR REPLACE INTO health_ingest(id_hex,crc,parser_version,status,reason,ingested_at,versions,seq) VALUES (?,?,?,?,?,?,?,?)",
                idHex, mark.crc, mark.parserVersion, outcome.status, outcome.reason, at, mark.versions, seq,
            )
        }
    }

    /**
     * Sets win=1 on exactly the rows [HealthIngest.sleepWinners] picks from all sleep rows, writing only rows that change.
     * Given the [span] of times a file's nights covered before and after it changed, reads only the
     * rows chained to it by overlap: two rows are the same night only if both cover an instant from bed
     * to wakeup time, so no other row's pick can change. That relies on every stored pick being current:
     * a change to the rules in sleepWinners needs one pass without a span.
     */
    private fun markSleepWinners(span: LongArray? = null) {
        fun read(where: String, args: List<String>) = sql.query("SELECT file_rank,bed_time,wakeup_time,finished,source,win FROM health_sleep$where", args) { c ->
            val out = ArrayList<Pair<SleepCandidate, Boolean>>()
            while (c.next()) out.add(SleepCandidate(c.long(0), c.long(1), c.long(2), c.long(3) != 0L, c.long(4).toInt()) to (c.long(5) != 0L))
            out
        }
        var rows: List<Pair<SleepCandidate, Boolean>>
        if (span == null) {
            rows = read("", emptyList())
        } else {
            // A row that reaches a time went to bed at most this long before it; the last entry of health_sleep_length.
            val longest = sql.query("SELECT wakeup_time-bed_time FROM health_sleep ORDER BY wakeup_time-bed_time DESC LIMIT 1", emptyList()) { c ->
                if (c.next()) maxOf(c.long(0), 0L) else 0L
            }
            // Read the rows that reach 2 days either side, then grow the span by every row that reaches it
            // until none does. If it stays within what was read, those are all the rows that reach it;
            // otherwise read twice as far.
            var margin = 86_400L
            var lo: Long
            var hi: Long
            var near: List<Pair<SleepCandidate, Boolean>>
            do {
                margin *= 2
                val from = span[0] - margin
                val to = span[1] + margin
                near = read(" WHERE bed_time BETWEEN ? AND ? AND (bed_time>=? OR wakeup_time>=?) ORDER BY bed_time", listOf((from - longest).toString(), to.toString(), from.toString(), from.toString()))
                lo = span[0]
                hi = span[1]
                do {
                    val width = hi - lo
                    // In bed time order and back, so a chain in either direction joins in one pass.
                    for ((c, _) in near + near.asReversed()) {
                        if (c.bedTime <= hi && maxOf(c.bedTime, c.wakeupTime) >= lo) {
                            lo = minOf(lo, c.bedTime)
                            hi = maxOf(hi, c.wakeupTime)
                        }
                    }
                } while (hi - lo != width)
            } while (lo < from || hi > to)
            rows = near.filter { (c, _) -> c.bedTime <= hi && maxOf(c.bedTime, c.wakeupTime) >= lo }
        }
        val winners = HealthIngest.sleepWinners(rows.map { it.first }).toHashSet()
        for ((c, won) in rows) {
            val wins = c in winners
            if (wins != won) sql.exec("UPDATE health_sleep SET win=? WHERE bed_time=? AND file_rank=?", if (wins) 1 else 0, c.bedTime, c.fileRank)
        }
    }

    /**
     * The only write to health_minutes: deletes the rows [where] picks (none when null), inserts [rows]
     * under [rank], and returns how many rows it deleted. It then rebuilds the hour totals of the dates
     * with a minute row, before or after, at a time from the first to the last time it wrote. Which row
     * of a time the reads show depends only on the rows at that time, and an imported row only on its
     * date's watch rows, so no other date's totals can change. Dates not built yet are rebuilt too:
     * their totals are not read, and their chunk replaces them (buildPendingMinuteHours).
     */
    private fun writeMinutes(where: String?, args: List<String>, rows: List<MinuteRow>, rank: Long): Int {
        val old = if (where == null) emptyList() else sql.query("SELECT min(time),max(time) FROM health_minutes WHERE $where", args) { c ->
            c.next()
            if (c.isNull(0)) emptyList() else listOf(c.long(0), c.long(1))
        }
        val times = old + listOfNotNull(rows.minOfOrNull { it.time }, rows.maxOfOrNull { it.time })
        if (times.isEmpty()) return 0
        fun dates() = sql.query("SELECT min(date),max(date) FROM health_minutes WHERE time BETWEEN ? AND ?", listOf(times.min().toString(), times.max().toString())) { c ->
            c.next()
            if (c.isNull(0)) emptyList() else listOf(c.string(0), c.string(1))
        }
        val before = dates()
        val deleted = if (where == null) 0 else sql.update("DELETE FROM health_minutes WHERE $where", *args.toTypedArray())
        insert(MINUTES, rows, rank)
        val dates = before + dates()
        if (dates.isNotEmpty()) {
            sql.exec("DELETE FROM health_minute_hours WHERE date BETWEEN ? AND ?", dates.min(), dates.max())
            buildMinuteHours(dates.min(), dates.max())
        }
        return deleted
    }

    /**
     * Builds the hour totals of the newest [MINUTE_HOURS_CHUNK] days not built since an upgrade, in one
     * transaction; false once every day is built. Dates after [MINUTE_HOURS_UNBUILT] are built. Each
     * chunk computes its dates from the minute rows as they are now, so writes between chunks need
     * nothing more than writeMinutes.
     */
    override fun buildPendingMinuteHours(): Boolean = sql.transaction {
        val unbuilt = setting(MINUTE_HOURS_UNBUILT) ?: return@transaction false
        val newest = sql.query("SELECT max(date) FROM health_minutes WHERE date<=?", listOf(unbuilt)) { c -> c.next(); if (c.isNull(0)) null else c.string(0) }
        if (newest == null) {
            sql.exec("DELETE FROM settings WHERE key=?", MINUTE_HOURS_UNBUILT)
            return@transaction false
        }
        val from = LocalDate.parse(newest).minusDays(MINUTE_HOURS_CHUNK - 1)
        sql.exec("DELETE FROM health_minute_hours WHERE date BETWEEN ? AND ?", from.toString(), unbuilt)
        buildMinuteHours(from.toString(), unbuilt)
        setting(MINUTE_HOURS_UNBUILT, from.minusDays(1).toString())
        true
    }

    /** Fills health_minute_hours for the dates [from] to [to] by grouping what forEachMinute returns, with the same rules. */
    private fun buildMinuteHours(from: String, to: String) =
        sql.exec(
            "INSERT INTO health_minute_hours SELECT date,time-((time+tz_offset)%3600+3600)%3600 AS start," +
                MINUTE_METRICS.joinToString("") { "coalesce(sum($it),0),count($it),min($it),max($it)," } +
                STRESS_BANDS.joinToString(",") { (lo, hi) -> "count(CASE WHEN stress BETWEEN $lo AND $hi THEN 1 END)" } +
                " ${minutes(watchOnly = false)} GROUP BY date,start",
            from, to, from, to,
        )

    private fun <T> insert(t: Derived<T>, rows: List<T>, rank: Long) {
        if (rows.isEmpty()) return
        val columns = t.columns.count { it == ',' } + 1
        sql.insertAll("INSERT OR REPLACE INTO ${t.name}(${t.columns}) VALUES (" + List(columns) { "?" }.joinToString(",") + ")", rows) { t.values(it, rank) }
    }

    // ---- import (POST /api/health/import) ----

    /**
     * Adds rows from another app under [IMPORT_RANK]. Ingest deletes rows only by a watch file's rank,
     * so these survive every re-ingest. Reads hide an imported row wherever watch data covers it, by
     * the rules in [IMPORT_HIDDEN] and [HealthIngest.sleepWinners]; this skips the rows those rules
     * would hide anyway, except minutes, which are kept so a day the watch only partly recorded can
     * be recovered. An imported row with the same key is rewritten only when its values differ, so
     * the same batch twice changes nothing. [dryRun] counts the same without writing.
     */
    fun importRows(rows: HealthRows, dryRun: Boolean): JSONObject = sql.transaction {
        fun <T> watch(sqlText: String, dates: List<String>, read: (HealthSql.Row) -> T): List<T> {
            if (dates.isEmpty()) return emptyList()
            // A day either side: nights and workouts can cross midnight, and a night belongs to its wakeup day.
            val range = listOf(LocalDate.parse(dates.min()).minusDays(1).toString(), LocalDate.parse(dates.max()).plusDays(1).toString())
            return sql.query("$sqlText AND date BETWEEN ? AND ?", range) { c ->
                val out = ArrayList<T>()
                while (c.next()) out.add(read(c))
                out
            }
        }
        val dates = (rows.minutes.map { it.date } + rows.daily.map { it.date })
        val minuteDays = watch("SELECT DISTINCT date FROM health_minutes WHERE file_rank>=0", dates) { it.string(0) }.toHashSet()
        val dailyDays = watch("SELECT date FROM health_daily WHERE file_rank>=0", rows.daily.map { it.date }) { it.string(0) }.toHashSet()
        val nights = watch("SELECT bed_time,wakeup_time,finished,source FROM health_sleep WHERE file_rank>=0", rows.sleep.map { it.date }) { c ->
            SleepCandidate(0, c.long(0), c.long(1), c.long(2) != 0L, c.long(3).toInt())
        }
        val workouts = watch("SELECT start,end_time FROM health_workouts WHERE file_rank>=0", rows.workouts.map { it.date }) { longArrayOf(it.long(0), it.long(1)) }
        val samples = watch("SELECT (time/60)||'|'||kind FROM health_manual WHERE file_rank>=0", rows.manual.map { it.date }) { it.string(0) }.toHashSet()
        val report = JSONObject()
            .put("minutes", importInto(MINUTES, rows.minutes, dryRun, { it.date }, skip = { false }, hidden = { it.date in minuteDays },
                write = { writeMinutes(null, emptyList(), it, IMPORT_RANK) }))
            .put("daily", importInto(DAILY, rows.daily, dryRun, { it.date }, skip = { it.date in minuteDays || it.date in dailyDays }))
            .put("sleep", importInto(SLEEP, rows.sleep, dryRun, { it.date }, skip = { r ->
                val c = SleepCandidate(IMPORT_RANK, r.bedTime, r.wakeupTime, r.finished, r.source)
                nights.any { HealthIngest.sameNight(it, c) }
            }))
            .put("samples", importInto(MANUAL, rows.manual, dryRun, { it.date }, skip = { "${it.time / 60}|${it.kind}" in samples }))
            .put("workouts", importInto(WORKOUTS, rows.workouts, dryRun, { it.date }, skip = { w ->
                workouts.any { (s, e) -> s == w.start || (s < w.end && w.start < e) }
            }))
        if (!dryRun && report.getJSONObject("sleep").let { it.getInt("inserted") + it.getInt("updated") } > 0) markSleepWinners()
        report
    }

    private fun <T> importInto(t: Derived<T>, rows: List<T>, dryRun: Boolean, date: (T) -> String, skip: (T) -> Boolean, hidden: (T) -> Boolean = { false },
        write: (List<T>) -> Unit = { insert(t, it, IMPORT_RANK) }): JSONObject {
        val existing = HashMap<String, String>()
        if (rows.isNotEmpty()) {
            val dates = rows.map(date)
            // A day either side: a key's date follows its tz_offset, which another batch may have set differently.
            val range = listOf(LocalDate.parse(dates.min()).minusDays(1).toString(), LocalDate.parse(dates.max()).plusDays(1).toString())
            val quoted = t.columns.split(",").joinToString("||','||") { "quote($it)" }
            // "+file_rank" keeps SQLite off the file_rank index, which would walk every imported row, not one range of days.
            sql.query("SELECT ${t.keySql},$quoted FROM ${t.name} WHERE +file_rank=$IMPORT_RANK AND date BETWEEN ? AND ?", range) { c ->
                while (c.next()) existing[c.string(0)] = c.string(1)
            }
        }
        var inserted = 0
        var updated = 0
        var unchanged = 0
        var hiddenRows = 0
        val written = TreeSet<String>()
        val skipped = TreeSet<String>()
        val hiddenDates = TreeSet<String>()
        val changed = ArrayList<T>()
        for (r in rows) {
            if (skip(r)) {
                skipped.add(date(r))
                continue
            }
            if (hidden(r)) {
                hiddenRows++
                hiddenDates.add(date(r))
            }
            val old = existing[t.key(r)]
            val now = t.values(r, IMPORT_RANK).joinToString(",") { quote(it) }
            when (old) {
                null -> inserted++
                now -> {
                    unchanged++
                    continue
                }
                else -> updated++
            }
            changed.add(r)
            written.add(date(r))
        }
        if (!dryRun) write(changed)
        return JSONObject().put("received", rows.size).put("inserted", inserted).put("updated", updated).put("unchanged", unchanged)
            .put("skipped_watch", rows.size - inserted - updated - unchanged).put("hidden_watch", hiddenRows)
            .put("dates", span(written)).put("skipped_dates", span(skipped)).put("hidden_dates", span(hiddenDates))
    }

    /** DELETE /api/health/import: removes imported rows dated [from] to [to]; watch rows are never touched. [dryRun] only counts. */
    fun deleteImported(from: String, to: String, dryRun: Boolean): JSONObject = sql.transaction {
        val counts = JSONObject()
        for ((name, table) in listOf("minutes" to "health_minutes", "daily" to "health_daily", "sleep" to "health_sleep", "samples" to "health_manual",
            "workouts" to "health_workouts")) {
            val where = "+file_rank=$IMPORT_RANK AND date BETWEEN ? AND ?"
            counts.put(name, when {
                dryRun -> sql.query("SELECT COUNT(*) FROM $table WHERE $where", listOf(from, to)) { c -> c.next(); c.long(0) }
                table == "health_minutes" -> writeMinutes(where, listOf(from, to), emptyList(), IMPORT_RANK).toLong()
                else -> sql.update("DELETE FROM $table WHERE $where", from, to).toLong()
            })
        }
        if (!dryRun && counts.getLong("sleep") > 0) markSleepWinners()
        counts
    }

    // ---- queries (HealthApi.Source) ----

    override fun dailySummaries(from: String, to: String): List<DailyRow> =
        sql.query(
            "SELECT date,time,tz_offset,steps,active_calories,calories,resting_hr,avg_hr,min_hr,max_hr,avg_spo2,min_spo2,avg_stress,max_stress,standing_hours " +
                "FROM health_daily d WHERE date BETWEEN ? AND ? AND ${latest("health_daily", "d", "date")} AND ${shown("health_daily", "d")} ORDER BY date",
            if (watchOnly) listOf(from, to) else listOf(from, to, from, to),
        ) { c ->
            val out = ArrayList<DailyRow>()
            while (c.next()) {
                out.add(
                    DailyRow(
                        c.string(0), c.long(1), c.long(2).toInt(), c.int(3), c.int(4), c.int(5), c.int(6), c.int(7), c.int(8), c.int(9),
                        c.int(10), c.int(11), c.int(12), c.int(13), c.int(14),
                    ),
                )
            }
            out
        }

    override fun forEachMinute(from: String, to: String, block: (MinuteRow) -> Unit) =
        sql.query(
            "SELECT time,tz_offset,steps,active_calories,distance_m,heart_rate,spo2,stress ${minutes(watchOnly)} ORDER BY time",
            if (watchOnly) listOf(from, to) else listOf(from, to, from, to),
        ) { c ->
            while (c.next()) block(MinuteRow(c.long(0), c.long(1).toInt(), c.int(2), c.int(3), c.int(4), c.int(5), c.int(6), c.int(7)))
        }

    // The totals hold every shown row, imported ones too, so the watch-only reads sum the minutes, as
    // do reads of a range not yet built: built dates are the ones after MINUTE_HOURS_UNBUILT.
    override fun minuteHours(from: String, to: String): List<MinuteHour>? =
        if (watchOnly || setting(MINUTE_HOURS_UNBUILT)?.let { from <= it } == true) null else sql.query("SELECT * FROM health_minute_hours WHERE date BETWEEN ? AND ?", listOf(from, to)) { c ->
            val out = ArrayList<MinuteHour>()
            fun stat(k: Int) = HealthApi.Stat(c.long(k), c.long(k + 1).toInt(), c.int(k + 2), c.int(k + 3))
            while (c.next()) out.add(MinuteHour(c.string(0), c.long(1), stat(2), stat(6), stat(10), stat(14), stat(18), stat(22), List(4) { c.long(26 + it).toInt() }))
            out
        }

    override fun sleepSessions(from: String, to: String, limit: Int, includeSignals: Boolean): List<SleepRow> =
        sql.query("SELECT ${if (includeSignals) SLEEP_COLUMNS else SLEEP_COLUMNS.replace("signals,respiration_packets", "'[]','[]'")} FROM health_sleep WHERE win=1 AND date BETWEEN ? AND ?${if (watchOnly) " AND file_rank>=0" else ""} ORDER BY bed_time LIMIT $limit", listOf(from, to)) { c ->
            val out = ArrayList<SleepRow>()
            while (c.next()) out.add(sleepRow(c))
            out
        }

    override fun manualSamples(from: String, to: String, limit: Int): List<ManualRow> =
        sql.query(
            "SELECT time,tz_offset,kind,value FROM health_manual m WHERE date BETWEEN ? AND ? AND ${latest("health_manual", "m", "time", "kind")} AND ${shown("health_manual", "m")} " +
                "ORDER BY time,kind LIMIT $limit",
            listOf(from, to),
        ) { c ->
            val out = ArrayList<ManualRow>()
            while (c.next()) out.add(ManualRow(c.long(0), c.long(1).toInt(), c.string(2), c.long(3).toInt()))
            out
        }

    override fun workouts(from: String, to: String, limit: Int): List<WorkoutRow> =
        sql.query(
            "SELECT start,end_time,tz_offset,sport,active_seconds,calories,avg_hr,max_hr,min_hr,steps,distance_m FROM health_workouts w " +
                "WHERE date BETWEEN ? AND ? AND ${latest("health_workouts", "w", "start")} AND ${shown("health_workouts", "w")} ORDER BY start LIMIT $limit",
            listOf(from, to),
        ) { c ->
            val out = ArrayList<WorkoutRow>()
            while (c.next()) {
                out.add(WorkoutRow(c.long(0), c.long(1), c.long(2).toInt(), c.string(3), c.int(4), c.int(5), c.int(6), c.int(7), c.int(8), c.int(9), c.int(10)))
            }
            out
        }

    // Kept in settings, which forgetIngested leaves alone, so the number never starts over.
    override fun ingestSeq(): Long = setting(INGEST_SEQ)?.toLong() ?: 0L

    override fun exportDates(ingestedAfter: Long?): List<String> {
        val dates = TreeSet<String>()
        if (ingestedAfter == null) {
            sql.query(DERIVED.joinToString(" UNION ") { "SELECT date FROM $it" + if (watchOnly) " WHERE file_rank>=0" else "" }, emptyList()) { c -> while (c.next()) dates.add(c.string(0)) }
            return dates.toList()
        }
        val ranks = sql.query("SELECT id_hex FROM health_ingest WHERE seq>?", listOf(ingestedAfter.toString())) { c ->
            val out = ArrayList<Long>()
            while (c.next()) HealthFileId.fromHex(c.string(0))?.let { out.add(it.rank) }
            out
        }
        // Ranks are numbers, so they go into the SQL as literals.
        for (chunk in ranks.chunked(500)) {
            val list = chunk.joinToString(",")
            sql.query(DERIVED.joinToString(" UNION ") { "SELECT date FROM $it WHERE file_rank IN ($list)" }, emptyList()) { c ->
                while (c.next()) dates.add(c.string(0))
            }
        }
        return dates.toList()
    }

    override fun parseReport(): List<ReportRow> =
        sql.query("SELECT id_hex,crc,parser_version,status,reason FROM health_ingest ORDER BY id_hex", emptyList()) { c ->
            val out = ArrayList<ReportRow>()
            while (c.next()) out.add(ReportRow(c.string(0), c.long(1), c.long(2).toInt(), c.string(3), if (c.isNull(4)) null else c.string(4)))
            out
        }

    private fun sleepRow(c: HealthSql.Row): SleepRow {
        val a = JSONArray(c.string(11))
        val stages = List(a.length()) { i -> a.getJSONArray(i).let { SleepStageRow(it.getLong(0), it.getString(1), it.getInt(2)) } }
        val signals = JSONArray(c.string(14))
        val packets = JSONArray(c.string(15))
        fun time(i: Int): Long? = if (c.isNull(i)) null else c.long(i)
        return SleepRow(c.long(0), c.long(1), c.long(2).toInt(), c.long(3) != 0L, c.int(4), c.int(5), c.int(6), c.int(7), c.int(8), c.int(9), stages, c.long(10).toInt(),
            c.long(12) != 0L, c.int(13),
            List(signals.length()) { i -> signals.getJSONArray(i).let { SleepSignal(it.getLong(0), it.getString(1), it.getDouble(2)) } },
            List(packets.length()) { i -> packets.getJSONArray(i).let { SleepPacket(it.getLong(0), it.getInt(1), it.getString(2)) } },
            c.int(16), time(17), time(18), time(19), time(20))
    }

    /** The minute rows from date ? to date ? that the reads show: FROM and WHERE, binding the range twice unless [watchOnly]. */
    private fun minutes(watchOnly: Boolean) =
        "FROM health_minutes m WHERE date BETWEEN ? AND ? AND ${latest("health_minutes", "m", "time")} AND ${shown("health_minutes", "m", watchOnly)}"

    /** For [alias], a row of [table]: true for watch rows, and for an imported row that no watch data covers ([IMPORT_HIDDEN]). */
    private fun shown(table: String, alias: String, watchOnly: Boolean = this.watchOnly): String =
        if (watchOnly) "$alias.file_rank>=0" else "($alias.file_rank>=0 OR NOT ${IMPORT_HIDDEN.getValue(table).replace("{r}", alias)})"

    /** A derived table: its columns in insert order, its key without file_rank as SQL and per row, and a row's values. */
    private class Derived<T>(val name: String, val columns: String, val keySql: String, val key: (T) -> String, val values: (T, Long) -> Array<Any?>)

    companion object {
        const val VERSION = 11

        /**
         * file_rank of imported rows. Watch files' ranks are non-negative (HealthFileId.rank), so ingest
         * never deletes these and latest() always prefers a watch row. A migration that drops derived
         * tables must keep these rows: no raw file can rebuild them.
         */
        const val IMPORT_RANK = -1L
        private const val SLICE = 1024 * 1024
        private const val CRC_MASK = 0xffffffffL
        private const val INGEST_SEQ = "ingest_seq"
        private const val MINUTE_HOURS_UNBUILT = "minute_hours_unbuilt"
        // About 110 ms of the 3-year account's build on the host per chunk, so a file save waits at most that long.
        private const val MINUTE_HOURS_CHUNK = 60L
        private val DERIVED = listOf("health_minutes", "health_daily", "health_sleep", "health_manual", "health_workouts")
        private const val SLEEP_COLUMNS =
            "bed_time,wakeup_time,tz_offset,finished,breathing_quality,total_minutes,deep_minutes,light_minutes,rem_minutes,awake_minutes,source,stages," +
                "nap,wake_count,signals,respiration_packets,efficiency,latency_seconds,in_bed_seconds,into_bed_time,leave_bed_time"
        private val SLEEP_ADDITIONS = listOf("nap INTEGER NOT NULL DEFAULT 0", "wake_count INTEGER", "signals TEXT NOT NULL DEFAULT '[]'",
            "respiration_packets TEXT NOT NULL DEFAULT '[]'", "efficiency INTEGER", "latency_seconds INTEGER", "in_bed_seconds INTEGER",
            "into_bed_time INTEGER", "leave_bed_time INTEGER")

        // Order matters: minuteHours() reads the columns by position.
        private val MINUTE_METRICS = listOf("steps", "active_calories", "distance_m", "heart_rate", "spo2", "stress")
        private val STRESS_BANDS = listOf(0 to 25, 26 to 50, 51 to 80, 81 to 100)

        /**
         * Per local day and watch-clock hour, the totals of the minute rows forEachMinute shows (see
         * buildMinuteHours), for /health/days and 60-minute series without reading every minute.
         * Every write to health_minutes goes through writeMinutes, which keeps them current.
         */
        private val MINUTE_HOURS = "CREATE TABLE IF NOT EXISTS health_minute_hours (date TEXT NOT NULL,start INTEGER NOT NULL," +
            MINUTE_METRICS.joinToString("") { "${it}_sum INTEGER NOT NULL,${it}_count INTEGER NOT NULL,${it}_min INTEGER,${it}_max INTEGER," } +
            "relaxed INTEGER NOT NULL,mild INTEGER NOT NULL,moderate INTEGER NOT NULL,high INTEGER NOT NULL,PRIMARY KEY(date,start))"

        // Covers versions() and seen(), which would otherwise read past each row's raw BLOB.
        private const val MINUTES_DATE_INDEX = "CREATE INDEX health_minutes_date ON health_minutes(date,file_rank)"

        private const val FILES_INDEX = "CREATE INDEX IF NOT EXISTS health_files_versions ON health_files(id_hex,first_seen,crc,complete)"

        // Ids with a version in the rowid range bound to its two arguments; id_hex comes before the raw BLOB, so no overflow page is read.
        private const val ADDED = "id_hex IN (SELECT id_hex FROM health_files WHERE rowid>? AND rowid<=?)"

        /** The health_files rows versions(after, through) reads, with [sinceArgs] bound. */
        private fun since(after: Long) = "rowid<=?" + if (after == 0L) "" else " AND $ADDED"

        private fun sinceArgs(after: Long, through: Long) = (if (after == 0L) listOf(through) else listOf(through, after, through)).map(Long::toString)

        /** HealthIngest.pending()'s rules over those rows: no mark, another version count, or another parser version, bound last. */
        private fun pendingSql(after: Long) =
            "SELECT f.id_hex FROM (SELECT id_hex,COUNT(*) AS versions FROM health_files INDEXED BY health_files_versions WHERE ${since(after)} GROUP BY id_hex) f " +
                "LEFT JOIN health_ingest i ON i.id_hex=f.id_hex WHERE i.id_hex IS NULL OR i.versions<>f.versions OR i.parser_version<>?"

        // Version 11: an ingest reads the longest night from here instead of from every sleep row.
        private const val SLEEP_LENGTH_INDEX = "CREATE INDEX IF NOT EXISTS health_sleep_length ON health_sleep(wakeup_time-bed_time)"

        /** True for a row of [table] (aliased [row]) unless a higher-ranked file has a row with the same [key]. */
        private fun latest(table: String, row: String, vararg key: String): String =
            "NOT EXISTS (SELECT 1 FROM $table o WHERE " + key.joinToString("") { "o.$it=$row.$it AND " } + "o.file_rank>$row.file_rank)"

        /**
         * When watch data hides an imported row {r}; importRows skips by the same rules, sleep apart,
         * which HealthIngest.sleepWinners decides. Minutes and daily summaries give way to a day of
         * watch minutes so a day never sums both; their queries bind the range a second time for it.
         */
        private val IMPORT_HIDDEN = mapOf(
            "health_minutes" to "{r}.date IN (SELECT date FROM health_minutes WHERE file_rank>=0 AND date BETWEEN ? AND ?)",
            "health_daily" to "{r}.date IN (SELECT date FROM health_minutes WHERE file_rank>=0 AND date BETWEEN ? AND ?)",
            "health_manual" to "EXISTS (SELECT 1 FROM health_manual o WHERE o.file_rank>=0 AND o.kind={r}.kind " +
                "AND o.time BETWEEN {r}.time-{r}.time%60 AND {r}.time-{r}.time%60+59)",
            // A watch workout that started over 7 days before the imported one is not looked at; the watch records none that long.
            "health_workouts" to "EXISTS (SELECT 1 FROM health_workouts o WHERE o.file_rank>=0 AND o.start BETWEEN {r}.start-604800 AND {r}.end_time " +
                "AND (o.start={r}.start OR (o.start<{r}.end_time AND {r}.start<o.end_time)))",
        )

        private fun span(d: TreeSet<String>): Any = if (d.isEmpty()) JSONObject.NULL else JSONObject().put("from", d.first()).put("to", d.last())

        private val MINUTES = Derived<MinuteRow>("health_minutes", "time,file_rank,date,tz_offset,steps,active_calories,distance_m,heart_rate,spo2,stress",
            "time", { it.time.toString() }) { m, rank -> arrayOf(m.time, rank, m.date, m.tzOffset, m.steps, m.activeCalories, m.distanceM, m.heartRate, m.spo2, m.stress) }

        private val DAILY = Derived<DailyRow>(
            "health_daily",
            "date,file_rank,time,tz_offset,steps,active_calories,calories,resting_hr,avg_hr,min_hr,max_hr,avg_spo2,min_spo2,avg_stress,max_stress,standing_hours",
            "date", { it.date },
        ) { d, rank ->
            arrayOf(d.date, rank, d.time, d.tzOffset, d.steps, d.activeCalories, d.calories, d.restingHr, d.avgHr, d.minHr, d.maxHr, d.avgSpo2, d.minSpo2,
                d.avgStress, d.maxStress, d.standingHours)
        }

        private val SLEEP = Derived<SleepRow>(
            "health_sleep",
            "bed_time,file_rank,wakeup_time,date,tz_offset,finished,breathing_quality,total_minutes,deep_minutes,light_minutes,rem_minutes," +
                "awake_minutes,stages,source,nap,wake_count,signals,respiration_packets,efficiency,latency_seconds,in_bed_seconds,into_bed_time,leave_bed_time",
            "bed_time", { it.bedTime.toString() },
        ) { r, rank ->
            val stages = JSONArray()
            for (st in r.stages) stages.put(JSONArray().put(st.start).put(st.kind).put(st.minutes))
            val signals = JSONArray()
            for (v in r.signals) signals.put(JSONArray().put(v.time).put(v.kind).put(v.value))
            val packets = JSONArray()
            for (v in r.respirationPackets) packets.put(JSONArray().put(v.time).put(v.type).put(v.hex))
            arrayOf(
                r.bedTime, rank, r.wakeupTime, r.date, r.tzOffset, if (r.finished) 1 else 0, r.breathingQuality, r.totalMinutes, r.deepMinutes, r.lightMinutes,
                r.remMinutes, r.awakeMinutes, stages.toString(), r.source, if (r.nap) 1 else 0, r.wakeCount, signals.toString(), packets.toString(),
                r.efficiency, r.latencySeconds, r.inBedSeconds, r.intoBedTime, r.leaveBedTime,
            )
        }

        private val MANUAL = Derived<ManualRow>("health_manual", "time,kind,file_rank,date,tz_offset,value", "time||'|'||kind", { "${it.time}|${it.kind}" }) { m, rank ->
            arrayOf(m.time, m.kind, rank, m.date, m.tzOffset, m.value)
        }

        private val WORKOUTS = Derived<WorkoutRow>(
            "health_workouts", "start,file_rank,end_time,date,tz_offset,sport,active_seconds,calories,avg_hr,max_hr,min_hr,steps,distance_m",
            "start", { it.start.toString() },
        ) { w, rank -> arrayOf(w.start, rank, w.end, w.date, w.tzOffset, w.sport, w.activeSeconds, w.calories, w.avgHr, w.maxHr, w.minHr, w.steps, w.distanceM) }

        /** [v] as SQLite's quote() spells it, for the INTEGER and TEXT values derived rows hold. */
        private fun quote(v: Any?): String = when (v) {
            null -> "NULL"
            is String -> "'" + v.replace("'", "''") + "'"
            else -> v.toString()
        }

        /** A version key as hex: 8 digits for a CRC-32, more for a later version that shares one. */
        fun crcHex(crc: Long): String = "%08x".format(crc)
    }
}

/**
 * health.db's handle, opened by the first [get] under [lock]. A failed open, a broken upgrade say, is
 * kept and rethrown, so the upgrade runs once per service start instead of again on every later call.
 */
class OpenOnce<T : Any>(private val lock: Any, private val open: () -> T) {
    @Volatile private var value: T? = null
    @Volatile private var failure: Exception? = null

    fun get(): T = value ?: synchronized(lock) {
        value ?: failure?.let { throw IllegalStateException("Health database did not open", it) } ?: try {
            open().also { value = it }
        } catch (e: Exception) {
            failure = e
            throw e
        }
    }
}
