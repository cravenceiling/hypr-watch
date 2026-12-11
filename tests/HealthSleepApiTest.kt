package local.hyprwatch

object HealthSleepApiTest {
    @JvmStatic
    fun main(args: Array<String>) {
        val bed = 1_767_306_600L
        val row = SleepRow(bed, bed + 28800, 0, true, 88, 480, 96, 264, 120, 0,
            listOf(SleepStageRow(bed, "deep", 96), SleepStageRow(bed + 5760, "light", 264), SleepStageRow(bed + 21600, "rem", 120)), 2, wakeCount = 0,
            signals = listOf(SleepSignal(bed, "heart_rate", 58.0), SleepSignal(bed + 60, "heart_rate", 62.0), SleepSignal(bed, "spo2", 98.0)))
        val prev = row.copy(bedTime = bed - 86400, wakeupTime = row.wakeupTime - 86400)
        val nap = row.copy(bedTime = row.wakeupTime + 18000, wakeupTime = row.wakeupTime + 19800, nap = true, totalMinutes = 30)
        var rows = listOf(prev, row, nap)
        val reads = ArrayList<Boolean>()
        val source = object : HealthApi.Source {
            override fun dailySummaries(from: String, to: String) = emptyList<DailyRow>()
            override fun forEachMinute(from: String, to: String, block: (MinuteRow) -> Unit) {}
            override fun sleepSessions(from: String, to: String, limit: Int, includeSignals: Boolean): List<SleepRow> {
                reads.add(includeSignals)
                return rows.filter { it.date in from..to }.take(limit)
            }
            override fun manualSamples(from: String, to: String, limit: Int) = emptyList<ManualRow>()
            override fun workouts(from: String, to: String, limit: Int) = emptyList<WorkoutRow>()
            override fun parseReport() = emptyList<ReportRow>()
        }
        val api = HealthApi(source)
        fun get(path: String) = api.route("GET", "/api/health/$path")!!
        val detail = get("sleep/night?date=2026-01-02")
        val night = detail.getJSONObject("night")
        check(night.getJSONObject("score").getInt("total") == 100)
        check(detail.getJSONArray("naps").length() == 1)
        check(night.getInt("total_minutes") == 480)
        check(night.getJSONObject("stage_percentages").getDouble("deep") == 20.0)
        check(night.getJSONArray("stages").getJSONObject(0).getLong("end") == bed + 5760)
        check(night.getJSONObject("signals").getJSONObject("heart_rate").getDouble("avg") == 60.0)
        check(night.getJSONObject("signals").getJSONObject("spo2").getInt("min") == 98)
        check(night.getJSONArray("sessions").getJSONObject(0).getInt("breathing_quality") == 88)
        val trend = get("sleep/scores?from=2026-01-02&to=2026-01-02").getJSONArray("nights")
        check(trend.length() == 1)
        check(trend.getJSONObject(0).getJSONObject("score").getInt("total") == 100)
        check(reads.last() == false)
        check(get("sleep?from=2026-01-02&to=2026-01-02").getJSONArray("sessions").getJSONObject(0).has("signals") == false)
        check(reads.last() == false)
        val totals = get("days?from=2026-01-02&to=2026-01-02").getJSONArray("days").getJSONObject(0)
        check(totals.getInt("sleep_minutes") == 480)
        check(totals.getInt("deep_minutes") == 96)
        check(totals.getInt("light_minutes") == 264)
        check(totals.getInt("rem_minutes") == 120)
        check(totals.getInt("awake_minutes") == 0)
        get("sleep/night?date=2026-01-02")
        check(reads.last() == true)
        rows = listOf(nap)
        check(get("sleep/night?date=2026-01-02").isNull("night"))
        check(get("sleep/night?date=2026-01-02").getJSONArray("naps").length() == 1)
        rows = listOf(row.copy(totalMinutes = 120))
        check(get("sleep/night?date=2026-01-02").getJSONObject("night").isNull("score"))
        check(get("sleep/night?date=2026-01-03").isNull("night"))
        for (target in listOf("sleep/night?date=2026-02-30", "sleep/night?date=2026-01-01&from=2026-01-01", "sleep/scores?from=2026-01-02&to=2026-01-01")) {
            check(runCatching { get(target) }.exceptionOrNull() is IllegalArgumentException)
        }
        val day = HealthApi.DayAccumulator()
        for (v in listOf(0, 1, 25, 26, 50, 51, 80, 81, 100)) day.add(MinuteRow(bed, 0, null, null, null, null, null, v))
        check(day.toJson("2026-01-01").getJSONArray("stress_bands").toString() == "[3,2,2,2]")
        println("Sleep API checks passed")
    }
}
