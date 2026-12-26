package local.hyprwatch

import java.time.LocalDate
import java.util.zip.CRC32

/** HealthTables-only checks on real SQLite: migrations, query plans, and how few sleep rows a pass rewrites. */
object HealthTablesTest {
    private lateinit var eq: (Any?, Any?, String) -> Unit

    fun run(eq: (Any?, Any?, String) -> Unit) {
        this.eq = eq
        migrations()
        durability()
        oversizedPersistence()
        plans()
        sleepUpdates()
        invalidVersions()
        sleepDetailsRoundTrip()
        minuteHours()
    }

    private fun file(id: HealthFileId, body: ByteArray): ByteArray {
        val b = id.toBytes() + byteArrayOf(0) + body + ByteArray(4)
        val crc = CRC32()
        crc.update(b, 0, b.size - 4)
        for (i in 0 until 4) b[b.size - 4 + i] = (crc.value ushr (8 * i)).toByte()
        return b
    }

    private val sample = file(HealthFileId(1_767_222_000, 4, 3, HealthFileType.ACTIVITY, 0, HealthDetailType.DETAILS), byteArrayOf(1, 2, 3))
    private val sampleId = hexOf(sample.copyOf(7))
    private val sampleCrc = MemHealth.crcOf(sample)

    /** Columns of every table and indexes, so two databases with the same shape compare equal. */
    private fun shape(sql: JdbcSql): List<String> =
        sql.rows("SELECT type,name FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type,name").map { row ->
            val (type, name) = row.split("|")
            val pragma = if (type == "table") "table_info" else "index_info"
            "$row: " + sql.rows("PRAGMA $pragma($name)").joinToString(";")
        }

    private fun migrations() {
        val fresh = JdbcSql()
        HealthTables(fresh).create()
        val expected = shape(fresh)

        // Version 9: no hour totals; the upgrade builds them from the minutes already stored.
        val v9 = SqlHealth()
        v9.sql.exec("DROP TABLE health_minute_hours")
        v9.sql.exec("INSERT INTO health_minutes(time,file_rank,date,tz_offset,steps,heart_rate) VALUES (3600,-1,'1970-01-01',0,5,60),(3600,7,'1970-01-01',0,6,70),(90000,-1,'1970-01-02',0,7,80)")
        v9.tables.upgrade(9)
        eq(shape(v9.sql), expected, "version 9 upgrades to the current schema")
        eq(HealthApi(v9).route("GET", "/api/health/series?metric=heart_rate&from=1970-01-01&to=1970-01-02&bucket=60")!!.getJSONArray("points").toString(),
            "[{\"t\":3600,\"value\":70},{\"t\":90000,\"value\":80}]", "the totals hold the minutes stored before, the watch row over the imported one")

        // Version 5: no version counts in health_ingest, no index on health_files.
        val v5 = JdbcSql()
        val t5 = HealthTables(v5)
        t5.create()
        v5.exec("DROP TABLE health_minute_hours")
        v5.exec("DROP INDEX health_files_versions")
        v5.exec("DROP TABLE health_ingest")
        v5.exec(
            "CREATE TABLE health_ingest (id_hex TEXT PRIMARY KEY,crc INTEGER NOT NULL,parser_version INTEGER NOT NULL,status TEXT NOT NULL," +
                "reason TEXT,ingested_at INTEGER NOT NULL)",
        )
        t5.save(sample.copyOf(7), sampleCrc, sample, true, 1_000)
        v5.exec("INSERT INTO health_ingest VALUES (?,?,?,'parsed',NULL,5)", sampleId, sampleCrc, HealthIngest.PARSER_VERSION)
        oldSleep(v5)
        t5.upgrade(5)
        eq(shape(v5), expected, "version 5 upgrades to the current schema")
        eq(v5.rows("SELECT id_hex,crc,status,versions FROM health_ingest"), listOf("$sampleId|$sampleCrc|parsed|0"), "marks kept without a version count")
        eq(HealthIngest.pending(t5.versions(), t5.ingested(), HealthIngest.PARSER_VERSION).map { it.size }, listOf(1), "so each id is ingested once more")

        // Version 6: no ingest numbers, so marks from before count as ingested before every export.
        val v6 = JdbcSql()
        val t6 = HealthTables(v6)
        t6.create()
        v6.exec("DROP TABLE health_minute_hours")
        v6.exec("ALTER TABLE health_ingest DROP COLUMN seq")
        v6.exec("INSERT INTO health_ingest VALUES (?,?,?,'parsed',NULL,5,1)", sampleId, sampleCrc, HealthIngest.PARSER_VERSION)
        oldSleep(v6)
        t6.upgrade(6)
        eq(shape(v6), expected, "version 6 upgrades to the current schema")
        eq(v6.rows("SELECT id_hex,versions,seq FROM health_ingest"), listOf("$sampleId|1|0"), "marks kept, numbered 0")

        val v7 = JdbcSql()
        val t7 = HealthTables(v7)
        t7.create()
        v7.exec("DROP TABLE health_minute_hours")
        t7.save(sample.copyOf(7), sampleCrc, sample, true, 1000)
        v7.exec("INSERT INTO settings VALUES ('profile','kept')")
        v7.exec("INSERT INTO health_sleep(bed_time,file_rank,wakeup_time,date,tz_offset,finished,breathing_quality,stages,source) VALUES (1,1,2,'2026-01-01',0,1,88,'[]',2)")
        oldSleep(v7)
        t7.upgrade(7)
        eq(shape(v7), expected, "version 7 upgrades to the current schema")
        eq(v7.rows("SELECT breathing_quality,nap,signals FROM health_sleep"), listOf("88|0|[]"), "existing sleep survives migration")
        eq(t7.raw(sampleId, sampleCrc)?.toList(), sample.toList(), "migration retains historical raw files")
        eq(t7.setting("profile"), "kept", "migration retains settings")

        // Version 8: the minutes' date index without file_rank; imported rows (file_rank -1) and watch rows stay.
        val v8 = JdbcSql()
        val t8 = HealthTables(v8)
        t8.create()
        v8.exec("DROP TABLE health_minute_hours")
        v8.exec("DROP INDEX health_minutes_date")
        v8.exec("CREATE INDEX health_minutes_date ON health_minutes(date)")
        v8.exec("INSERT INTO health_minutes(time,file_rank,date,tz_offset,steps) VALUES (60,-1,'1970-01-01',0,5),(60,7,'1970-01-01',0,6),(120,-1,'1970-01-01',0,7)")
        v8.exec("INSERT INTO health_sleep(bed_time,file_rank,wakeup_time,date,tz_offset,finished,stages,source,win) VALUES (1,-1,2,'1970-01-01',0,1,'[]',0,1)")
        val before = v8.rows("SELECT * FROM health_minutes ORDER BY time,file_rank") + v8.rows("SELECT * FROM health_sleep")
        t8.upgrade(8)
        eq(shape(v8), expected, "version 8 upgrades to the current schema")
        eq(v8.rows("SELECT * FROM health_minutes ORDER BY time,file_rank") + v8.rows("SELECT * FROM health_sleep"), before, "every row survives, imported ones too")

        // Version 1: one copy per id, CRC-32 in the file's last 4 bytes, and a made-up profile.
        val v1 = JdbcSql()
        v1.exec(
            "CREATE TABLE health_files (id BLOB PRIMARY KEY,id_hex TEXT NOT NULL UNIQUE,size INTEGER NOT NULL,raw BLOB NOT NULL," +
                "first_seen INTEGER NOT NULL,last_seen INTEGER NOT NULL)",
        )
        v1.exec("CREATE TABLE settings (key TEXT PRIMARY KEY,value TEXT NOT NULL)")
        v1.exec("INSERT INTO health_files VALUES (?,?,?,?,7,9)", sample.copyOf(7), sampleId, sample.size, sample)
        v1.exec("INSERT INTO settings VALUES ('user_info','{}'),('unlock_sync_minutes','30')")
        val t1 = HealthTables(v1)
        t1.upgrade(1)
        eq(shape(v1), expected, "version 1 upgrades to the current schema")
        eq(v1.rows("SELECT id_hex,crc,size,first_seen,last_seen,complete FROM health_files"), listOf("$sampleId|$sampleCrc|${sample.size}|7|9|0"), "file kept with its CRC")
        eq(v1.rows("SELECT key FROM settings"), listOf("unlock_sync_minutes"), "made-up profile removed")
        eq(t1.raw(sampleId, sampleCrc)?.toList(), sample.toList(), "raw bytes intact")
    }

    private fun oldSleep(sql: JdbcSql) {
        for (column in listOf("nap", "wake_count", "signals", "respiration_packets", "efficiency", "latency_seconds", "in_bed_seconds", "into_bed_time", "leave_bed_time")) {
            sql.exec("ALTER TABLE health_sleep DROP COLUMN $column")
        }
        sql.exec("ALTER TABLE health_sleep RENAME COLUMN breathing_quality TO quality")
    }

    /** A file is acked, and the watch deletes it, once its commit returns: that commit must survive a power cut. */
    private fun durability() {
        val dir = java.nio.file.Files.createTempDirectory("health-db")
        val sql = JdbcSql(java.sql.DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("health.db")))
        // As Android opens a WAL database on many builds.
        eq(sql.rows("PRAGMA journal_mode=WAL"), listOf("wal"), "write-ahead log")
        sql.exec("PRAGMA synchronous=NORMAL")
        HealthTables(sql).configure()
        eq(sql.rows("PRAGMA synchronous"), listOf("2"), "configure syncs each commit (FULL)")
        sql.conn.close()
        dir.toFile().deleteRecursively()
    }

    private fun oversizedPersistence() {
        val dir = java.nio.file.Files.createTempDirectory("health-oversized")
        val database = dir.resolve("health.db")
        try {
            repeat(3) { attempt ->
                val sql = JdbcSql(java.sql.DriverManager.getConnection("jdbc:sqlite:$database"))
                try {
                    val tables = HealthTables(sql)
                    if (attempt == 0) tables.create()
                    val files = object : HealthCapture.Files {
                        override fun oversized() = tables.oversized()
                        override fun oversized(id: ByteArray, size: Long, at: Long) = tables.oversized(id, size, at)
                        override fun seen(ids: List<ByteArray>, at: Long) = tables.seen(ids, at)
                        override fun save(id: ByteArray, crc: Long, data: ByteArray, complete: Boolean, at: Long) = tables.save(id, crc, data, complete, at)
                    }
                    val sent = ArrayList<String>()
                    val capture = HealthCapture(files, { cmd, _ -> sent.add(HealthCapture.hex(cmd)) }, WatchTimer { _, _ -> {} }, {}, { 123L })
                    repeat(2) { pass ->
                        val done = capture.sync()
                        capture.onList(1, ByteArray(0))
                        capture.onList(2, sample.copyOf(7))
                        if (attempt == 0 && pass == 0) {
                            val data = sample.copyOf(7) + ByteArray(HealthCapture.MAX_FILE_BYTES - 6)
                            fun chunk(index: Int, body: ByteArray) = byteArrayOf(2, 0, index.toByte(), 0) + body
                            capture.onChunk(chunk(1, data.copyOfRange(0, 3)))
                            capture.onChunk(chunk(2, data.copyOfRange(3, data.size)))
                        }
                        eq(done.get().getInt("completed"), 1, "oversized file counts once on pass $attempt/$pass")
                        eq(done.get().getJSONArray("skipped").getString(0), "1 health file on the watch is too large to fetch and was left there", "one oversize warning survives database reopen")
                    }
                    eq(sent.count { it.startsWith("08081003") }, if (attempt == 0) 1 else 0, "oversized file is not requested after another sync or restart")
                    eq(sent.any { it.startsWith("08081005") }, false, "oversized file is never acknowledged")
                    val record = org.json.JSONObject(tables.setting("oversized_files")!!).getJSONObject(sampleId)
                    eq(record.getLong("size"), HealthCapture.MAX_FILE_BYTES + 1L, "oversized record keeps the arriving file's observed size")
                    eq(record.getLong("seen_at"), 123L, "oversized record keeps its observation time")
                } finally {
                    sql.conn.close()
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * A damaged file is keyed by the CRC-32 of all its bytes, and two damaged files can share it (the
     * same bit flipped in their own CRCs). Different bytes are a second version under the next key,
     * never folded into the first, so capture never acks a file whose bytes were not stored.
     */
    private fun invalidVersions() {
        val sql = JdbcSql()
        val t = HealthTables(sql)
        t.create()
        val id = sample.copyOf(7)
        fun damaged(body: ByteArray): ByteArray = file(HealthFileId.fromHex(sampleId)!!, body).also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        val one = damaged(byteArrayOf(1, 2, 3))
        val two = damaged(byteArrayOf(9, 8, 7, 6, 5, 4))
        val crc = CRC32().also { it.update(one) }.value
        eq(CRC32().also { it.update(two) }.value, crc, "two damaged files share the CRC-32 of all their bytes")
        eq(HealthTables.crcHex(crc), "5643ef8a", "that CRC-32")
        eq(t.save(id, crc, one, false, 1), true, "the first is a new version")
        eq(t.save(id, crc, two, false, 2), true, "different bytes with the same CRC-32: another new version")
        eq(t.save(id, crc, two, true, 3), false, "the same bytes again are the same version")
        eq(
            sql.rows("SELECT crc,size,first_seen,last_seen,complete FROM health_files ORDER BY crc"),
            listOf("$crc|${one.size}|1|1|0", "${crc + (1L shl 32)}|${two.size}|2|3|1"),
            "the second under the CRC-32 plus 2^32, seen again and complete",
        )
        eq(t.raw(sampleId, crc)?.toList(), one.toList(), "each keeps its own bytes")
        eq(t.raw(sampleId, crc + (1L shl 32))?.toList(), two.toList(), "byte for byte")
        val versions = t.list().getJSONObject(0).getJSONArray("versions")
        eq(List(versions.length()) { versions.getJSONObject(it).getString("crc32") }, listOf("5643ef8a", "15643ef8a"), "listed by key")
    }

    /** /api/status runs versions() on every poll; it and seen() must not touch the rows behind the raw BLOBs. */
    private fun plans() {
        val sql = JdbcSql()
        HealthTables(sql).create()
        eq(
            sql.rows("EXPLAIN QUERY PLAN SELECT id_hex,crc,first_seen,rowid FROM health_files INDEXED BY health_files_versions").map { it.substringAfterLast("|") },
            listOf("SCAN health_files USING COVERING INDEX health_files_versions"),
            "versions() reads the covering index",
        )
        eq(
            sql.rows("EXPLAIN QUERY PLAN SELECT rowid FROM health_files WHERE id_hex='x' AND complete=1 ORDER BY first_seen DESC LIMIT 1").map { it.substringAfterLast("|") },
            listOf("SEARCH health_files USING COVERING INDEX health_files_versions (id_hex=?)"),
            "seen() finds the newest complete version in the index",
        )
        fun plan(q: String) = sql.rows("EXPLAIN QUERY PLAN $q").map { it.substringAfterLast("|") }
        eq(plan("SELECT DISTINCT date FROM health_minutes WHERE file_rank>=0 AND date BETWEEN 'a' AND 'b'"),
            listOf("SEARCH health_minutes USING COVERING INDEX health_minutes_date (date>? AND date<?)"), "watch days of minutes come from the index alone")
        for (t in listOf("health_minutes", "health_sleep", "health_manual", "health_workouts")) {
            eq(plan("SELECT * FROM $t WHERE +file_rank=-1 AND date BETWEEN 'a' AND 'b'").single().contains("USING INDEX ${t}_date (date>? AND date<?)"), true,
                "imported rows of $t are found by day, not by walking every imported row")
        }
        eq(plan("SELECT * FROM health_daily WHERE +file_rank=-1 AND date BETWEEN 'a' AND 'b'").single().contains("(date>? AND date<?)"), true,
            "imported daily rows are found by day")
    }

    /**
     * /health/days and 60-minute series read the hour totals; the same reads summing every minute must
     * answer the same, byte for byte, after each kind of write: overlapping files whose winner moves a
     * minute to another day, imports hidden and shown by watch days, re-ingests and deleted imports.
     */
    private fun minuteHours() {
        val store = SqlHealth()
        val totals = HealthApi(store)
        val minutes = HealthApi(object : HealthApi.Source by store.tables {
            override fun minuteHours(from: String, to: String): List<MinuteHour>? = null
        })
        val day1 = 1_767_225_600L // 2026-01-01T00:00Z
        val day = 86_400L
        val ranges = listOf("2025-12-30" to "2026-01-08") + (0..8L).map { LocalDate.of(2025, 12, 31).plusDays(it).toString().let { d -> d to d } }
        fun same(step: String) {
            for ((from, to) in ranges) {
                val paths = listOf("/api/health/days?from=$from&to=$to") +
                    listOf("steps", "heart_rate", "spo2", "stress").map { "/api/health/series?metric=$it&from=$from&to=$to&bucket=60" }
                for (path in paths) eq(totals.route("GET", path).toString(), minutes.route("GET", path).toString(), "$step: $path")
            }
        }
        val stress = listOf(0, 25, 26, 50, 51, 80, 81, 100, 120, null)
        fun minute(t: Long, tz: Int, i: Int, shift: Int = 0) = MinuteRow(t, tz, if (i % 5 == 0) null else i % 7 + shift, i % 4, if (i % 6 == 0) null else i % 13,
            if (i % 11 == 0) null else 60 + i % 40 + shift, if (i % 3 == 0) null else 90 + i % 9, stress[i % stress.size])
        fun ingest(id: HealthFileId, rows: List<MinuteRow>) =
            store.tables.replace(id.toHex(), IngestMark(1, HealthIngest.PARSER_VERSION, 1), HealthRows(minutes = rows), IngestOutcome("parsed", null), 1)
        fun import(vararg rows: MinuteRow) = store.tables.importRows(HealthRows(minutes = rows.toList()), dryRun = false)
        val a = HealthFileId(day1, 0, 3, HealthFileType.ACTIVITY, 0, HealthDetailType.DETAILS)
        val b = HealthFileId(day1 + day, 22, 3, HealthFileType.ACTIVITY, 0, HealthDetailType.DETAILS)
        val c = HealthFileId(day1 + 4 * day, 0, 3, HealthFileType.ACTIVITY, 0, HealthDetailType.DETAILS)

        // A: every 10 minutes from 22:00 on Dec 31 to 02:00 on Jan 2, UTC.
        ingest(a, (0..168).map { minute(day1 - 7200 + it * 600L, 0, it) })
        same("one file")
        // B ranks above A and shares its times from 20:00 on Jan 1 at UTC+5:30, so those minutes move to Jan 2 and their hours start at :30.
        ingest(b, (0..60).map { minute(day1 + 20 * 3600 + it * 600L, 19_800, it, shift = 3) })
        same("an overlapping file wins minutes onto the next day")
        // Imported: hidden on Jan 1 (a watch day) and under A's minute; shown on Jan 5, and an all-null minute shown on Jan 6.
        import(MinuteRow(day1 + 300, 0, 1, null, null, 50, null, null), MinuteRow(day1 + 600, 0, 2, null, null, 51, null, null),
            MinuteRow(day1 + 4 * day + 600, 0, 10, null, null, 70, null, null), MinuteRow(day1 + 4 * day + 1200, 0, 20, null, null, 72, null, 30),
            MinuteRow(day1 + 5 * day + 600, 0, null, null, null, null, null, null))
        same("imported minutes")
        val days = totals.route("GET", "/api/health/days?from=2026-01-05&to=2026-01-06")!!.getJSONArray("days")
        eq(days.getJSONObject(0).let { listOf(it.get("date"), it.get("steps"), it.get("avg_hr"), it.get("min_hr"), it.get("max_hr"), it.get("stress_bands").toString()) },
            listOf("2026-01-05", 30L, 71L, 70, 72, "[0,1,0,0]"), "an imported day's totals")
        eq(days.getJSONObject(1).let { listOf(it.get("date"), it.isNull("steps"), it.isNull("avg_hr")) }, listOf("2026-01-06", true, true), "a day of empty minutes is still a day")
        eq(totals.route("GET", "/api/health/series?metric=steps&from=2026-01-05&to=2026-01-06&bucket=60")!!.getJSONArray("points").toString(),
            "[{\"t\":${day1 + 4 * day},\"value\":30}]", "an imported hour")
        eq(store.tables.minuteHours("2026-01-01", "2026-01-01")!!.size, 20, "Jan 1 is read from its hour totals, 20 of them since B took its last 4 hours")

        ingest(a, (0..168 step 2).map { minute(day1 - 7200 + it * 600L, 0, it, shift = 1) })
        same("a re-ingest with fewer, changed minutes")
        ingest(c, listOf(minute(day1 + 4 * day + 3600, 0, 1)))
        same("a watch file hides the imported day")
        import(MinuteRow(day1 + 4 * day + 1200, 3600, 25, null, null, 75, null, 30), MinuteRow(day1 + 6 * day, 0, 4, null, null, 60, null, null))
        same("an imported minute moves to another day and offset")
        // Jan 2 to 6: the hidden Jan 5 minutes and the shown, empty Jan 6 one; Jan 1's and Jan 7's stay.
        store.tables.deleteImported("2026-01-02", "2026-01-06", dryRun = true)
        same("a dry-run delete")
        store.tables.deleteImported("2026-01-02", "2026-01-06", dryRun = false)
        same("deleted imports")
        ingest(c, emptyList())
        ingest(b, emptyList())
        same("files that lost their minutes")
        eq(store.sql.rows("SELECT date,count(*) FROM health_minute_hours GROUP BY date"),
            listOf("2025-12-31|2", "2026-01-01|24", "2026-01-02|3", "2026-01-07|1"), "no totals left for days without minutes")
    }

    private fun sleepDetailsRoundTrip() {
        val store = SqlHealth()
        val row = SleepRow(1000, 4600, -18000, true, 88, 45, 15, 20, 10, 15,
            listOf(SleepStageRow(1000, "light", 20)), 2, nap = true, wakeCount = 2,
            signals = listOf(SleepSignal(1060, "heart_rate", 59.0), SleepSignal(1120, "spo2", 98.0), SleepSignal(1180, "snore", 34.0)),
            respirationPackets = listOf(SleepPacket(1234567890000, 10, "010203")), efficiency = 90,
            latencySeconds = 600, inBedSeconds = 4200, intoBedTime = 400, leaveBedTime = 4600)
        store.tables.replace(sampleId, IngestMark(sampleCrc, HealthIngest.PARSER_VERSION, 1), HealthRows(sleep = listOf(row)), IngestOutcome("parsed", null), 1)
        eq(store.tables.sleepSessions(row.date, row.date, 10), listOf(row), "sleep samples, nap, breathing metadata and undecoded packets survive SQLite round trip")
        store.sql.exec("UPDATE health_sleep SET signals='invalid JSON',respiration_packets='invalid JSON'")
        eq(store.tables.sleepSessions(row.date, row.date, 10, includeSignals = false),
            listOf(row.copy(signals = emptyList(), respirationPackets = emptyList())), "range reads never parse assist JSON")
    }

    /** A new sleep file rewrites only the rows whose win flag changes. */
    private fun sleepUpdates() {
        val store = SqlHealth()
        store.sql.exec("CREATE TEMP TABLE sleep_updates (bed_time INTEGER)")
        store.sql.exec("CREATE TEMP TRIGGER sleep_updated AFTER UPDATE ON health_sleep BEGIN INSERT INTO sleep_updates VALUES (old.bed_time); END")
        val wake = 1_767_247_200L
        fun night(bed: Long, total: Int) = SleepSession(bed, wake, 3600, true, null, null, total, null, null, null, null, emptyList(), false)
        val sleepId = HealthFileId(wake - 36_000, 4, 2, HealthFileType.ACTIVITY, 8, HealthDetailType.DETAILS)
        val stagesId = HealthFileId(wake - 36_000, 4, 2, HealthFileType.ACTIVITY, 3, HealthDetailType.DETAILS)
        val given = HashMap<String, HealthParseResult>()
        fun add(id: HealthFileId, n: Int, vararg nights: SleepSession) {
            val raw = file(id, byteArrayOf(n.toByte()))
            given[hexOf(raw)] = HealthParseResult.Parsed(id, HealthData.Sleep(nights.toList()))
            store.add(raw, n.toLong())
        }
        val ingest = HealthIngest(store) { given.getValue(hexOf(it)) }
        // Bed times of the rows each pass updated.
        fun updates(): List<String> = store.sql.rows("SELECT bed_time FROM sleep_updates ORDER BY bed_time").also { store.sql.exec("DELETE FROM sleep_updates") }
        val bedSleep = wake - 8 * 3600
        val bedStages = bedSleep + 120

        add(stagesId, 1, night(bedStages, 470))
        ingest.runNow { 1 }
        eq(updates(), listOf("$bedStages"), "the only night is marked the winner")
        add(sleepId, 2, night(bedSleep, 480))
        ingest.runNow { 2 }
        eq(updates(), listOf("$bedSleep", "$bedStages"), "SLEEP takes the night: exactly the two rows whose flag changes")
        add(sleepId, 3)
        ingest.runNow { 3 }
        eq(updates(), listOf("$bedStages"), "SLEEP drops the night: only SLEEP_STAGES' row changes back")
        add(stagesId, 4, night(bedStages, 471))
        ingest.runNow { 4 }
        eq(updates(), listOf("$bedStages"), "a replaced winner: only its new row is marked")
        ingest.shutdown()
    }
}
