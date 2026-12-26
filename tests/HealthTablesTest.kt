package local.hyprwatch

import java.util.zip.CRC32

/** HealthTables-only checks on real SQLite: migrations, query plans, and which sleep rows a pass reads and rewrites. */
object HealthTablesTest {
    private lateinit var eq: (Any?, Any?, String) -> Unit

    fun run(eq: (Any?, Any?, String) -> Unit) {
        this.eq = eq
        migrations()
        durability()
        oversizedPersistence()
        plans()
        sleepUpdates()
        sleepChains()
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
        v8.exec("DROP INDEX health_sleep_length")
        v8.exec("INSERT INTO health_minutes(time,file_rank,date,tz_offset,steps) VALUES (60,-1,'1970-01-01',0,5),(60,7,'1970-01-01',0,6),(120,-1,'1970-01-01',0,7)")
        v8.exec("INSERT INTO health_sleep(bed_time,file_rank,wakeup_time,date,tz_offset,finished,stages,source,win) VALUES (1,-1,2,'1970-01-01',0,1,'[]',0,1)")
        val before = v8.rows("SELECT * FROM health_minutes ORDER BY time,file_rank") + v8.rows("SELECT * FROM health_sleep")
        t8.upgrade(8)
        eq(shape(v8), expected, "version 8 upgrades to the current schema")
        eq(v8.rows("SELECT * FROM health_minutes ORDER BY time,file_rank") + v8.rows("SELECT * FROM health_sleep"), before, "every row survives, imported ones too")

        // Version 9: no index of night lengths.
        val v9 = JdbcSql()
        val t9 = HealthTables(v9)
        t9.create()
        v9.exec("DROP INDEX health_sleep_length")
        v9.exec("INSERT INTO health_sleep(bed_time,file_rank,wakeup_time,date,tz_offset,finished,stages,source,win) VALUES (1,7,2,'1970-01-01',0,1,'[]',2,1)")
        t9.upgrade(9)
        eq(shape(v9), expected, "version 9 upgrades to the current schema")
        eq(v9.rows("SELECT bed_time,file_rank,win FROM health_sleep"), listOf("1|7|1"), "sleep rows and their picks survive")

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
        eq(plan("SELECT wakeup_time-bed_time FROM health_sleep ORDER BY wakeup_time-bed_time DESC LIMIT 1"), listOf("SCAN health_sleep USING COVERING INDEX health_sleep_length"), "the longest night is one index entry")
        eq(plan("SELECT * FROM health_sleep WHERE bed_time BETWEEN 1 AND 2 AND (bed_time>=1 OR wakeup_time>=1) ORDER BY bed_time"),
            listOf("SEARCH health_sleep USING INDEX sqlite_autoindex_health_sleep_1 (bed_time>? AND bed_time<?)"), "an ingest reads the nights near its file by bed time")
    }

    /**
     * An ingest re-picks only the nights chained by overlap to the file it changed. The picks must
     * equal one pass over every row however far the chain reaches, so a change at one end of a
     * week of overlapping records flips the other end.
     */
    private fun sleepChains() {
        val base = 1_767_225_600L
        val h = 3600L
        val ids = List(12) { HealthFileId(base - 86_400 + it * 60L, 4, 2, HealthFileType.ACTIVITY, 8, HealthDetailType.DETAILS) }
        val fileOf = ids.withIndex().associate { (n, id) -> id.rank to "$n" } + (HealthTables.IMPORT_RANK to "import")
        fun night(bed: Long, wake: Long, finished: Boolean = true, source: Int = HealthIngest.SOURCE_SLEEP) =
            SleepRow(bed, wake, 0, finished, null, null, null, null, null, null, emptyList(), source)
        fun put(t: HealthTables, n: Int, nights: List<SleepRow>) =
            t.replace(ids[n].toHex(), IngestMark(n.toLong(), HealthIngest.PARSER_VERSION, 1), HealthRows(sleep = nights), IngestOutcome("parsed", null), 0)
        fun rows(sql: JdbcSql) = sql.rows("SELECT file_rank,bed_time,wakeup_time,finished,source,win FROM health_sleep").map { r ->
            val v = r.split("|").map { it.toLong() }
            SleepCandidate(v[0], v[1], v[2], v[3] != 0L, v[4].toInt()) to (v[5] != 0L)
        }
        fun label(c: SleepCandidate) = "${c.bedTime - base}s/${fileOf.getValue(c.fileRank)}"
        // Winners as "bed seconds after base/file", stored and from one pass over every row.
        fun stored(sql: JdbcSql) = rows(sql).filter { it.second }.map { it.first }.sortedWith(compareBy({ it.bedTime }, { it.fileRank })).map(::label)
        fun onePass(sql: JdbcSql) = HealthIngest.sleepWinners(rows(sql).map { it.first }).sortedWith(compareBy({ it.bedTime }, { it.fileRank })).map(::label)

        // 31 records in one file, each 10 h from bed, 4 h after the last: each is the same night as its
        // neighbours only, so the picks alternate along 5 days.
        val chain = SqlHealth()
        put(chain.tables, 1, List(31) { night(base + it * 4 * h, base + it * 4 * h + 10 * h) })
        val even = listOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 72, 80, 88, 96, 104, 112, 120).map { "${it * h}s/1" }
        val odd = listOf(4, 12, 20, 28, 36, 44, 52, 60, 68, 76, 84, 92, 100, 108, 116).map { "${it * h}s/1" }
        eq(stored(chain.sql), even, "a chain of overlapping records: every other one shows")
        put(chain.tables, 2, listOf(night(base - h, base + 9 * h)))
        eq(stored(chain.sql), listOf("${-h}s/2") + odd, "a higher-ranked first night flips every pick to the far end, 5 days on")
        put(chain.tables, 2, emptyList())
        eq(stored(chain.sql), even, "and dropping it flips them back")

        // The imported night is the same night only as the watch record that loses (see sleepWinners()).
        val imported = SqlHealth()
        imported.tables.importRows(HealthRows(sleep = listOf(night(base + 850, base + 1850, source = HealthIngest.SOURCE_IMPORT))), dryRun = false)
        put(imported.tables, 1, listOf(night(base, base + 1000)))
        eq(stored(imported.sql), listOf("0s/1", "850s/import"), "an imported night beside a watch night shows")
        put(imported.tables, 2, listOf(night(base + 400, base + 1400, finished = false)))
        eq(stored(imported.sql), listOf("0s/1"), "a losing watch record of the imported night hides it")
        put(imported.tables, 2, emptyList())
        eq(stored(imported.sql), listOf("0s/1", "850s/import"), "without that record it shows again")

        // A record that wakes before its bed time and one of no length.
        val degenerate = SqlHealth()
        put(degenerate.tables, 1, listOf(night(base, base + 8 * h)))
        put(degenerate.tables, 2, listOf(night(base, base)))
        put(degenerate.tables, 3, listOf(night(base + 4 * h, base + 3 * h)))
        eq(stored(degenerate.sql), listOf("0s/2", "${4 * h}s/3"), "a record of no length takes its bed time's night; one that wakes early is its own night")
        put(degenerate.tables, 4, listOf(night(base + 4 * h, base + 5 * h)))
        eq(stored(degenerate.sql), listOf("0s/2", "${4 * h}s/4"), "a night with the early waker's bed time that overlaps the first night beats both")

        // Random histories on a half-hour grid, so bed times repeat: chains of nights and naps, files
        // rewritten, emptied and imported over, each pass checked against one pass over every row.
        val random = java.util.Random(10)
        var mismatch: String? = null
        var passes = 0
        repeat(300) { history ->
            val s = SqlHealth()
            val days = 1 + random.nextInt(20)
            val files = 1 + random.nextInt(ids.size)
            fun nights(source: Int?): List<SleepRow> {
                var bed = base + random.nextInt(days * 48) * 1800L
                return List(if (random.nextInt(8) == 0) 20 + random.nextInt(30) else random.nextInt(6)) {
                    val length = when (random.nextInt(40)) {
                        in 0..3 -> 0L
                        // Up to 5 days, past the first read's 2 days of margin.
                        4 -> 1800L * (48 + random.nextInt(193))
                        in 5..8 -> -1800L * (1 + random.nextInt(4))
                        in 9..12 -> 1800L * (1 + random.nextInt(3))
                        else -> 1800L * (4 + random.nextInt(24))
                    }
                    night(bed, bed + length, random.nextInt(4) != 0, source ?: (1 + random.nextInt(2))).also {
                        // The next record starts within this one more often than not, so chains run on.
                        bed += 1800L * random.nextInt(maxOf(2L, length * 3 / 2 / 1800).toInt())
                    }
                }
            }
            repeat(40) { step ->
                when (random.nextInt(12)) {
                    0 -> s.tables.importRows(HealthRows(sleep = nights(HealthIngest.SOURCE_IMPORT)), dryRun = false)
                    1 -> s.tables.deleteImported("2025-01-01", "2027-01-01", dryRun = false)
                    else -> put(s.tables, random.nextInt(files), nights(null))
                }
                passes++
                if (mismatch == null && stored(s.sql) != onePass(s.sql)) mismatch = "history $history step $step: ${stored(s.sql)} vs ${onePass(s.sql)}"
            }
        }
        eq(mismatch, null, "$passes random passes pick what one pass over every row picks")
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
