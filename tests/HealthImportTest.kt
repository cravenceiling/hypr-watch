package local.hyprwatch

import org.json.JSONArray
import org.json.JSONObject
import kotlin.system.exitProcess

/** POST /api/health/import on real SQLite: validation, watch rows first, idempotence, dry runs and surviving re-ingest. Synthetic values only. */
object HealthImportTest {
    private var failures = 0
    private var checks = 0

    private fun eq(actual: Any?, expected: Any?, name: String) {
        checks++
        if (actual != expected) {
            failures++
            System.err.println("FAIL: $name: expected <$expected>, got <$actual>")
        }
    }

    private fun rejects(name: String, expected: String, body: JSONObject) {
        val message = try {
            HealthImport.parse(body.toString().toByteArray())
            null
        } catch (e: IllegalArgumentException) {
            e.message
        }
        eq(message, expected, name)
    }

    // 2026-01-01T00:00Z; all rows use UTC so local days are UTC days.
    private const val DAY1 = 1_767_225_600L
    private const val DAY = 86_400L

    private fun batch(dryRun: Boolean = false) = JSONObject().put("format", HealthImport.FORMAT).put("dry_run", dryRun)

    private fun minute(t: Long, steps: Int, hr: Int) = JSONObject().put("t", t).put("tz_offset", 0).put("steps", steps).put("heart_rate", hr)

    /** A finished night waking on [wakeDay] at 07:00 with 7 hours of light, deep and REM sleep. */
    private fun night(wakeDay: Long, deep: Int = 90): JSONObject {
        val wake = wakeDay + 7 * 3600
        val bed = wake - 7 * 3600
        val stages = JSONArray().put(JSONObject().put("start", bed).put("kind", "light").put("minutes", 420 - deep - 90))
            .put(JSONObject().put("start", bed + (330 - deep) * 60L).put("kind", "deep").put("minutes", deep))
            .put(JSONObject().put("start", bed + 330 * 60L).put("kind", "rem").put("minutes", 90))
        return JSONObject().put("bed_time", bed).put("wakeup_time", wake).put("tz_offset", 0).put("total_minutes", 420).put("deep_minutes", deep)
            .put("light_minutes", 420 - deep - 90).put("rem_minutes", 90).put("awake_minutes", 0).put("wake_count", 0).put("stages", stages)
    }

    private fun workout(start: Long) = JSONObject().put("start", start).put("end", start + 1800).put("tz_offset", 0).put("sport", "outdoor_walking")
        .put("active_seconds", 1800).put("calories", 120).put("avg_hr", 110).put("steps", 3000).put("distance_m", 2400)

    /** Day 1 has watch data; day 2 has none. The batch covers both. */
    private fun history(dryRun: Boolean = false, deep: Int = 90): JSONObject = batch(dryRun)
        .put("minutes", JSONArray().put(minute(DAY1 + 600, 10, 70)).put(minute(DAY1 + DAY + 600, 20, 72)).put(minute(DAY1 + DAY + 660, 30, 74)))
        .put("daily", JSONArray().put(JSONObject().put("date", "2026-01-01").put("tz_offset", 0).put("steps", 999))
            .put(JSONObject().put("date", "2026-01-02").put("tz_offset", 0).put("steps", 50).put("resting_hr", 55)))
        .put("sleep", JSONArray().put(night(DAY1)).put(night(DAY1 + DAY, deep)))
        .put("samples", JSONArray().put(JSONObject().put("t", DAY1 + 900).put("tz_offset", 0).put("kind", "spo2").put("value", 97))
            .put(JSONObject().put("t", DAY1 + DAY + 900).put("tz_offset", 0).put("kind", "heart_rate").put("value", 66)))
        .put("workouts", JSONArray().put(workout(DAY1 + 10 * 3600 + 600)).put(workout(DAY1 + DAY + 10 * 3600)))

    /** Watch rows for day 1 from one file id, as ingest stores them. */
    private val watchId = HealthFileId(DAY1, 0, 3, HealthFileType.ACTIVITY, 0, HealthDetailType.DETAILS)
    private val watchRows = HealthRows(
        minutes = listOf(MinuteRow(DAY1 + 1200, 0, 5, null, null, 80, null, null)),
        daily = listOf(DailyRow("2026-01-01", DAY1, 0, 5, null, null, null, null, null, null, null, null, null, null, null)),
        sleep = listOf(SleepRow(DAY1 - 3600, DAY1 + 6 * 3600, 0, true, null, 400, 100, 200, 100, 0, emptyList(), HealthIngest.SOURCE_SLEEP)),
        manual = listOf(ManualRow(DAY1 + 900, 0, "spo2", 98)),
        workouts = listOf(WorkoutRow(DAY1 + 10 * 3600, DAY1 + 11 * 3600, 0, "free_training", 3600, 200, 120, 150, 90, null, null)),
    )

    private fun run(store: SqlHealth, body: JSONObject): JSONObject {
        val b = HealthImport.parse(body.toString().toByteArray())
        return store.tables.importRows(b.rows, b.dryRun)
    }

    private fun counts(report: JSONObject, table: String): String = report.getJSONObject(table).let {
        "${it.getInt("inserted")}/${it.getInt("updated")}/${it.getInt("unchanged")}/${it.getInt("skipped_watch")}"
    }

    private fun dump(store: SqlHealth, where: String = "1"): List<String> =
        listOf("health_minutes", "health_daily", "health_sleep", "health_manual", "health_workouts").flatMap { t -> store.sql.rows("SELECT '$t',* FROM $t WHERE $where ORDER BY 2,3") }

    @JvmStatic
    fun main(args: Array<String>) {
        validation()
        importing()
        if (failures > 0) {
            System.err.println("$failures of $checks health import checks failed")
            exitProcess(1)
        }
        println("Health import: $checks checks passed")
    }

    private fun validation() {
        rejects("format is required", "'format' must be \"${HealthImport.FORMAT}\"", JSONObject())
        rejects("unknown top-level field", "body has an unknown field 'minute'", batch().put("minute", JSONArray()))
        rejects("minutes start on a minute", "minutes[0].t must be at the start of a minute", batch().put("minutes", JSONArray().put(minute(DAY1 + 30, 1, 60))))
        rejects("a minute needs a value", "minutes[0] has no values", batch().put("minutes", JSONArray().put(JSONObject().put("t", DAY1).put("tz_offset", 0))))
        rejects("repeated keys", "minutes[1] repeats the key of an earlier item", batch().put("minutes", JSONArray().put(minute(DAY1, 1, 60)).put(minute(DAY1, 2, 61))))
        rejects("whole numbers only", "minutes[0].heart_rate must be a whole number from 1 to 250",
            batch().put("minutes", JSONArray().put(minute(DAY1, 1, 60).put("heart_rate", 60.5))))
        rejects("tz_offset is required", "daily[0].tz_offset is required", batch().put("daily", JSONArray().put(JSONObject().put("date", "2026-01-01"))))
        rejects("calendar dates", "daily[0].date is not a calendar date", batch().put("daily", JSONArray().put(JSONObject().put("date", "2026-02-30").put("tz_offset", 0))))
        rejects("stage kinds", "sleep[0].stages[0].kind must be awake, light, deep or rem",
            batch().put("sleep", JSONArray().put(night(DAY1).put("stages", JSONArray().put(JSONObject().put("start", DAY1).put("kind", "nap").put("minutes", 1))))))
        rejects("stages inside the night", "sleep[0].stages[0] must lie within the session",
            batch().put("sleep", JSONArray().put(night(DAY1).put("stages", JSONArray().put(JSONObject().put("start", DAY1).put("kind", "rem").put("minutes", 500))))))
        rejects("sample kinds", "samples[0].kind must be heart_rate, spo2 or stress",
            batch().put("samples", JSONArray().put(JSONObject().put("t", DAY1).put("tz_offset", 0).put("kind", "steps").put("value", 1))))
        rejects("sport names", "workouts[0].sport must be 1 to 40 of a-z, 0-9 and _", batch().put("workouts", JSONArray().put(workout(DAY1).put("sport", "Walk"))))
        val parsed = HealthImport.parse(night(DAY1).let { batch().put("sleep", JSONArray().put(it)) }.toString().toByteArray()).rows.sleep.single()
        eq(parsed.source to parsed.finished, HealthIngest.SOURCE_IMPORT to true, "imported nights are finished and marked as imported")
    }

    private fun importing() {
        val store = SqlHealth()
        store.add(byteArrayOf(*watchId.toBytes(), 1, 2, 3, 4), 1)
        val ingest = HealthIngest(store) { HealthParseResult.Unsupported(watchId, "test") }
        ingest.runNow()
        // Day 1's watch rows, stored under the file id as ingest would.
        store.tables.replace(watchId.toHex(), store.tables.ingested().getValue(watchId.toHex()), watchRows, IngestOutcome("parsed", null), 2)
        val watchBefore = dump(store)

        val dry = run(store, history(dryRun = true))
        eq(dump(store), watchBefore, "a dry run writes nothing")
        eq(listOf("minutes", "daily", "sleep", "samples", "workouts").map { counts(dry, it) }, listOf("3/0/0/0", "1/0/0/1", "1/0/0/1", "1/0/0/1", "1/0/0/1"),
            "day 1 meets watch data in every table but minutes, which are kept; day 2 is new")
        eq(dry.getJSONObject("minutes").getInt("hidden_watch"), 1, "the kept minute of day 1 is reported as hidden")
        eq(dry.getJSONObject("minutes").getJSONObject("hidden_dates").getString("from"), "2026-01-01", "dates whose minutes the watch's hide")
        eq(dry.getJSONObject("daily").getJSONObject("dates").toString(), "{\"from\":\"2026-01-02\",\"to\":\"2026-01-02\"}", "dates the import would write")
        eq(dry.getJSONObject("daily").getJSONObject("skipped_dates").getString("from"), "2026-01-01", "dates skipped for watch data")

        val first = run(store, history())
        eq(first.toString(), dry.toString(), "the import does what its dry run reported")
        eq(dump(store, "file_rank>=0"), watchBefore, "watch rows are untouched")
        val imported = dump(store)
        val again = run(store, history())
        eq(listOf("minutes", "daily", "sleep", "samples", "workouts").map { counts(again, it) }, listOf("0/0/3/0", "0/0/1/1", "0/0/1/1", "0/0/1/1", "0/0/1/1"),
            "the same batch again changes nothing")
        eq(dump(store), imported, "rows after a repeated import")
        eq(counts(run(store, history(deep = 100)), "sleep"), "0/1/0/1", "a changed night rewrites only the imported row")
        eq(store.tables.sleepSessions("2026-01-02", "2026-01-02", 10).single().deepMinutes, 100, "the rewritten night reads back")

        val api = HealthApi(store)
        val days = api.route("GET", "/api/health/days?from=2026-01-01&to=2026-01-02")!!.getJSONArray("days")
        eq(days.getJSONObject(0).getInt("steps"), 5, "day 1 shows the watch's summary and minutes only")
        eq(days.getJSONObject(1).getInt("steps") to days.getJSONObject(1).getInt("resting_hr"), 50 to 55, "day 2 shows the imported summary")
        val night = api.route("GET", "/api/health/sleep/night?date=2026-01-02")!!.getJSONObject("night")
        eq(night.getJSONArray("stages").length(), 3, "the imported night has its hypnogram")
        eq(night.isNull("score"), false, "the imported night is scored")

        // The Health Connect export reads the watch's rows only.
        val export = HealthTables(store.sql, watchOnly = true)
        eq(export.exportDates(null), listOf("2026-01-01"), "days with only imported rows are never exported")
        val exported = ArrayList<MinuteRow>()
        export.forEachMinute("2026-01-01", "2026-01-02") { exported.add(it) }
        eq(exported.map { it.steps }, listOf(5), "exported minutes")
        eq(listOf(export.dailySummaries("2026-01-02", "2026-01-02"), export.sleepSessions("2026-01-02", "2026-01-02", 10),
            export.manualSamples("2026-01-02", "2026-01-02", 10), export.workouts("2026-01-02", "2026-01-02", 10)).map { it.size }, listOf(0, 0, 0, 0),
            "no imported summary, night, sample or workout is exported")

        // Watch data that arrives after an import wins on read.
        val later = HealthFileId(DAY1 + DAY, 0, 3, HealthFileType.ACTIVITY, 0, HealthDetailType.DETAILS)
        val unfinished = SleepRow(DAY1 + DAY - 3 * 3600, DAY1 + DAY + 5 * 3600, 0, false, null, 300, null, null, null, null, emptyList(), HealthIngest.SOURCE_SLEEP_STAGES)
        store.tables.replace(later.toHex(), IngestMark(1, HealthIngest.PARSER_VERSION, 1),
            HealthRows(minutes = listOf(MinuteRow(DAY1 + DAY + 1200, 0, 7, null, null, 90, null, null)), sleep = listOf(unfinished),
                manual = listOf(ManualRow(DAY1 + DAY + 920, 0, "heart_rate", 70)),
                workouts = listOf(WorkoutRow(DAY1 + DAY + 10 * 3600 + 300, DAY1 + DAY + 11 * 3600, 0, "free_training", 3300, 200, 120, 150, 90, null, null))),
            IngestOutcome("parsed", null), 3)
        val minutes = ArrayList<MinuteRow>()
        store.tables.forEachMinute("2026-01-02", "2026-01-02") { minutes.add(it) }
        eq(minutes.map { it.steps }, listOf(7), "a day with watch minutes hides every imported minute of that day")
        eq(store.tables.dailySummaries("2026-01-02", "2026-01-02"), emptyList<DailyRow>(), "watch minutes hide the imported daily summary")
        eq(api.route("GET", "/api/health/days?from=2026-01-02&to=2026-01-02")!!.getJSONArray("days").getJSONObject(0).getInt("steps"), 7,
            "the day sums the watch's minutes only")
        eq(store.tables.sleepSessions("2026-01-02", "2026-01-02", 10).map { it.source }, listOf(HealthIngest.SOURCE_SLEEP_STAGES), "a watch night, even unfinished, beats an imported one")
        eq(store.tables.manualSamples("2026-01-02", "2026-01-02", 10).map { it.value }, listOf(70), "a watch sample in the same minute hides the imported one")
        eq(store.tables.workouts("2026-01-02", "2026-01-02", 10).map { it.sport }, listOf("free_training"), "an overlapping watch workout hides the imported one")

        // Re-ingest at a new parser version, which an app update's restart runs: every watch file's rows are replaced, imported rows stay.
        ingest.shutdown()
        store.tables.forgetIngested()
        HealthIngest(store) { HealthParseResult.Unsupported(watchId, "test") }.runNow()
        eq(store.sql.rows("SELECT COUNT(*) FROM health_minutes WHERE file_rank=${HealthTables.IMPORT_RANK}"), listOf("3"), "imported minutes survive a re-ingest")
        eq(store.sql.rows("SELECT COUNT(*) FROM health_sleep WHERE file_rank=${HealthTables.IMPORT_RANK}"), listOf("1"), "imported nights survive a re-ingest")
        eq(store.sql.rows("SELECT COUNT(*) FROM health_minutes WHERE file_rank=${watchId.rank}"), listOf("0"), "the re-ingested file's own rows were replaced")

        // Undo: only imported rows in the range go, watch rows stay.
        val watchRowsNow = dump(store, "file_rank>=0")
        eq(store.tables.deleteImported("2026-01-02", "2026-01-02", dryRun = true).toMap(),
            mapOf("minutes" to 2L, "daily" to 1L, "sleep" to 1L, "samples" to 1L, "workouts" to 1L), "a dry undo counts day 2's imported rows")
        eq(dump(store, "file_rank<0").size, 7, "a dry undo deletes nothing")
        eq(store.tables.deleteImported("2026-01-02", "2026-01-02", dryRun = false).getInt("minutes"), 2, "undo deletes day 2's imported minutes")
        eq(dump(store, "file_rank<0").size, 1, "day 1's kept minute stays")
        eq(dump(store, "file_rank>=0"), watchRowsNow, "undo leaves watch rows alone")
        store.tables.deleteImported("2026-01-01", "2026-01-01", dryRun = false)
        eq(dump(store, "file_rank<0"), emptyList<String>(), "nothing imported remains")
    }
}
