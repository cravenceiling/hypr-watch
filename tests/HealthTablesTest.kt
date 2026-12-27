package local.hyprwatch

import java.util.zip.CRC32

/** HealthTables-only checks on real SQLite: migrations, query plans, and how few sleep rows a pass rewrites. */
object HealthTablesTest {
    private lateinit var eq: (Any?, Any?, String) -> Unit

    fun run(eq: (Any?, Any?, String) -> Unit) {
        this.eq = eq
        migrations()
        durability()
        oversizedPersistence()
        pendingIds()
        plans()
        sleepUpdates()
        invalidVersions()
        sleepDetailsRoundTrip()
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

        // Version 5: no version counts in health_ingest, no index on health_files.
        val v5 = JdbcSql()
        val t5 = HealthTables(v5)
        t5.create()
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
        v6.exec("ALTER TABLE health_ingest DROP COLUMN seq")
        v6.exec("INSERT INTO health_ingest VALUES (?,?,?,'parsed',NULL,5,1)", sampleId, sampleCrc, HealthIngest.PARSER_VERSION)
        oldSleep(v6)
        t6.upgrade(6)
        eq(shape(v6), expected, "version 6 upgrades to the current schema")
        eq(v6.rows("SELECT id_hex,versions,seq FROM health_ingest"), listOf("$sampleId|1|0"), "marks kept, numbered 0")

        val v7 = JdbcSql()
        val t7 = HealthTables(v7)
        t7.create()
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

    private fun pendingIds() {
        val sql = JdbcSql()
        val tables = HealthTables(sql)
        tables.create()
        eq(tables.pendingIds(4), emptySet<String>(), "an empty database has no pending files")
        sql.exec(
            "INSERT INTO health_files(id_hex,crc,size,raw,first_seen,last_seen,complete) VALUES " +
                "('01000000000301',1,1,x'00',100,100,0)," +
                "('01000000000301',2,1,x'01',200,200,1)," +
                "('02000000000301',3,1,x'00',100,100,0)," +
                "('03000000000301',4,1,x'00',300,300,0)," +
                "('03000000000301',5,1,x'01',150,150,0)," +
                "('03000000000301',6,1,x'02',300,300,1)," +
                "('04000000000301',7,1,x'00',100,100,1)," +
                "('05000000000301',8,1,x'00',100,100,0)," +
                "('06000000000301',9,1,x'00',100,100,1)," +
                "('07000000000301',10,1,x'00',100,100,0)," +
                "('08000000000301',11,1,x'00',100,100,0)," +
                "('09000000000301',12,1,x'00',100,100,0)",
        )
        sql.exec(
            "INSERT INTO health_ingest(id_hex,crc,parser_version,status,ingested_at,versions) VALUES " +
                "('02000000000301',99,4,'parsed',1,1)," +
                "('03000000000301',4,4,'invalid',1,2)," +
                "('04000000000301',7,3,'parsed',1,1)," +
                "('05000000000301',8,4,'unsupported',1,1)," +
                "('06000000000301',9,4,'invalid',1,1)," +
                "('07000000000301',10,4,'parsed',1,2)," +
                "('08000000000301',11,5,'parsed',1,1)," +
                "('0a000000000301',13,3,'parsed',1,1)",
        )
        tables.oversized(HealthFileId.fromHex("09000000000301")!!.toBytes(), HealthCapture.MAX_FILE_BYTES + 1L, 1)
        tables.oversized(HealthFileId.fromHex("0b000000000301")!!.toBytes(), HealthCapture.MAX_FILE_BYTES + 1L, 1)
        tables.importRows(HealthRows(minutes = listOf(MinuteRow(60, 0, 5, null, null, null, null, null))), false)
        val expected = setOf("01000000000301", "03000000000301", "04000000000301", "07000000000301", "08000000000301", "09000000000301")
        eq(tables.pendingIds(4), expected,
            "new, grown, old-parser and mismatched-count files wait, even with no derived rows or an oversized newer version")
        eq(tables.pendingIds(4), HealthIngest.pending(tables.versions(), tables.ingested(), 4).map { it[0].idHex }.toSet(),
            "SQL matches the reference despite clock rollback, tied timestamps, different CRC, parse outcomes, imports and orphan marks")
        eq(tables.pendingIds(4, 5, 12), setOf("03000000000301", "04000000000301", "07000000000301", "08000000000301", "09000000000301"),
            "after rowid 5, only ids with a later version are looked at, with all their versions")
        eq(tables.pendingIds(4, 0, 2), setOf("01000000000301"), "versions above through are left out")
        val ingest = HealthIngest(tables)
        try {
            eq(ingest.status().getInt("pending"), 6, "status counts the pending SQL set")
        } finally { ingest.shutdown() }
        val bumped = (1..9).map { "%02x000000000301".format(it) }.toSet() - "08000000000301"
        eq(tables.pendingIds(5), bumped, "a parser change makes every other stored file pending")
        eq(tables.pendingIds(5), HealthIngest.pending(tables.versions(), tables.ingested(), 5).map { it[0].idHex }.toSet(),
            "SQL matches the reference at another parser version")
        tables.forgetIngested()
        eq(tables.pendingIds(4), (1..9).map { "%02x000000000301".format(it) }.toSet(), "forgetting marks leaves every stored id pending")
        eq(tables.pendingCount(4), 9, "the count is the size of the set")

        // Random stores, including orphan marks and tied first_seen, must give the reference's pending set.
        var mismatches = 0
        for (seed in 1..300) {
            val r = java.util.Random(seed.toLong())
            val s = JdbcSql()
            val t = HealthTables(s)
            t.create()
            val parser = 2 + r.nextInt(5)
            for (n in 0 until r.nextInt(12)) {
                val id = "%02x000000000301".format(n)
                val versions = r.nextInt(5)
                for (v in 0 until versions) {
                    s.exec("INSERT INTO health_files(id_hex,crc,size,raw,first_seen,last_seen,complete) VALUES (?,?,1,x'00',?,1,?)",
                        id, v + 1L, 100L + r.nextInt(3), r.nextInt(2))
                }
                if (r.nextInt(3) > 0) {
                    s.exec("INSERT INTO health_ingest(id_hex,crc,parser_version,status,ingested_at,versions) VALUES (?,?,?,'parsed',1,?)",
                        id, 1L + r.nextInt(5), if (r.nextBoolean()) parser else 2 + r.nextInt(5), if (r.nextBoolean()) versions else r.nextInt(6))
                }
            }
            // Every version, then a random watermark and bound, as the passes after the first read them.
            val last = t.lastSeq()
            val after = r.nextInt(last.toInt() + 1).toLong()
            for ((from, through) in listOf(0L to Long.MAX_VALUE, after to after + r.nextInt((last - after).toInt() + 2))) {
                val reference = HealthIngest.pending(t.versions(from, through), t.ingested(from, through), parser).map { it[0].idHex }.toSet()
                if (t.pendingIds(parser, from, through) != reference || t.pendingCount(parser, from, through) != reference.size) mismatches++
            }
        }
        eq(mismatches, 0, "SQL matches HealthIngest.pending() on 300 random stores, with and without a watermark")
    }

    /** Every ingest pass and /api/status poll reads versions; those reads and seen() must not touch the rows behind the raw BLOBs. */
    private fun plans() {
        val sql = JdbcSql()
        HealthTables(sql).create()
        eq(
            sql.rows("EXPLAIN QUERY PLAN SELECT id_hex,crc,first_seen,rowid FROM health_files INDEXED BY health_files_versions WHERE rowid<=?").map { it.substringAfterLast("|") },
            listOf("SCAN health_files USING COVERING INDEX health_files_versions"),
            "a full read of versions reads the covering index",
        )
        val added = "id_hex IN (SELECT id_hex FROM health_files WHERE rowid>? AND rowid<=?)"
        eq(
            sql.rows("EXPLAIN QUERY PLAN SELECT id_hex,crc,first_seen,rowid FROM health_files INDEXED BY health_files_versions WHERE rowid<=? AND $added")
                .map { it.substringAfterLast("|") },
            listOf("SEARCH health_files USING COVERING INDEX health_files_versions (id_hex=?)", "LIST SUBQUERY 1",
                "SEARCH health_files USING INTEGER PRIMARY KEY (rowid>? AND rowid<?)", "CREATE BLOOM FILTER"),
            "versions since a pass seek the new rowids, then those ids in the covering index",
        )
        eq(
            sql.rows("EXPLAIN QUERY PLAN SELECT id_hex,crc,parser_version,versions FROM health_ingest WHERE $added").map { it.substringAfterLast("|") },
            listOf("SEARCH health_ingest USING INDEX sqlite_autoindex_health_ingest_1 (id_hex=?)", "LIST SUBQUERY 1",
                "SEARCH health_files USING INTEGER PRIMARY KEY (rowid>? AND rowid<?)", "CREATE BLOOM FILTER"),
            "and the marks of only those ids",
        )
        val pendingPlan = sql.rows("EXPLAIN QUERY PLAN SELECT f.id_hex FROM (SELECT id_hex,COUNT(*) AS versions FROM health_files INDEXED BY health_files_versions WHERE rowid<=? AND $added " +
            "GROUP BY id_hex) f LEFT JOIN health_ingest i ON i.id_hex=f.id_hex WHERE i.id_hex IS NULL OR i.versions<>f.versions OR i.parser_version<>?").map { it.substringAfterLast("|") }
        eq(listOf("SEARCH health_files USING COVERING INDEX health_files_versions (id_hex=?)", "SEARCH health_files USING INTEGER PRIMARY KEY (rowid>? AND rowid<?)")
            .all { it in pendingPlan }, true, "the status count since a pass reads only those ids from the index: $pendingPlan")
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
