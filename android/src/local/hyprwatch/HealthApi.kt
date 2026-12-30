package local.hyprwatch

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.TreeMap

/** How the newest version of one file id was ingested, for GET /health/parse-report. */
data class ReportRow(val idHex: String, val crc: Long, val parserVersion: Int, val status: String, val reason: String?)

/**
 * Totals of the minute rows forEachMinute returns for one local [date] whose watch-clock hour starts
 * at [start] (as a 60-minute series bucket starts), per metric; [stressBands] as in /health/days.
 */
class MinuteHour(
    val date: String,
    val start: Long,
    val steps: HealthApi.Stat,
    val activeCalories: HealthApi.Stat,
    val distanceM: HealthApi.Stat,
    val heartRate: HealthApi.Stat,
    val spo2: HealthApi.Stat,
    val stress: HealthApi.Stat,
    val stressBands: List<Int>,
)

/**
 * GET /api/health/{days,series,sleep,samples,workouts,parse-report}. Bad input throws
 * IllegalArgumentException, which NotesService answers with 400.
 */
class HealthApi(private val source: Source) {
    /** Date arguments are inclusive local days (YYYY-MM-DD); rows come back oldest first. */
    interface Source {
        fun dailySummaries(from: String, to: String): List<DailyRow>

        fun forEachMinute(from: String, to: String, block: (MinuteRow) -> Unit)

        /** Nights by wakeup day; at most [limit] rows. */
        fun sleepSessions(from: String, to: String, limit: Int, includeSignals: Boolean = true): List<SleepRow>

        fun manualSamples(from: String, to: String, limit: Int): List<ManualRow>

        fun workouts(from: String, to: String, limit: Int): List<WorkoutRow>

        fun parseReport(): List<ReportRow>

        /** The totals of forEachMinute's rows per day and hour; null when not kept, so the reads sum the minutes. */
        fun minuteHours(from: String, to: String): List<MinuteHour>? = null
    }

    /** [target] is the request path with its query string; null when it is not a health query. */
    fun route(method: String, target: String): JSONObject? {
        val q = target.indexOf('?')
        return if (q < 0) route(method, target, emptyMap()) else route(method, target.substring(0, q), Http.parseQuery(target.substring(q + 1)))
    }

    fun route(method: String, path: String, query: Map<String, String>): JSONObject? {
        if (method != "GET") return null
        return when (path) {
            "/api/health/days" -> days(only(query, RANGE))
            "/api/health/series" -> series(only(query, RANGE + setOf("metric", "bucket")))
            "/api/health/sleep" -> sleep(only(query, RANGE))
            "/api/health/sleep/night" -> sleepNight(only(query, setOf("date")))
            "/api/health/sleep/scores" -> sleepScores(only(query, RANGE))
            "/api/health/samples" -> samples(only(query, RANGE))
            "/api/health/workouts" -> workouts(only(query, RANGE))
            "/api/health/parse-report" -> {
                only(query, emptySet())
                report()
            }
            else -> null
        }
    }

    private fun days(q: Map<String, String>): JSONObject {
        val (from, to) = range(q)
        val minutes = TreeMap<String, DayAccumulator>()
        val hours = source.minuteHours(from, to)
        if (hours == null) source.forEachMinute(from, to) { m -> minutes.getOrPut(m.date) { DayAccumulator() }.add(m) }
        else for (h in hours) minutes.getOrPut(h.date) { DayAccumulator() }.add(h)
        val sleep = source.sleepSessions(from, to, MAX_SLEEP_SESSIONS + 1, includeSignals = false)
        if (sleep.size > MAX_SLEEP_SESSIONS) throw IllegalArgumentException(tooMany("sleep sessions", MAX_SLEEP_SESSIONS))
        val days = JSONArray()
        for (d in mergeDays(source.dailySummaries(from, to), minutes, sleep)) days.put(d)
        return JSONObject().put("days", days)
    }

    private fun series(q: Map<String, String>): JSONObject {
        val (from, to) = range(q)
        val metric = q["metric"] ?: throw IllegalArgumentException("Missing 'metric' (steps, heart_rate, spo2 or stress)")
        if (metric !in METRICS) throw IllegalArgumentException("Invalid 'metric': use steps, heart_rate, spo2 or stress")
        val bucket = when (val b = q["bucket"]) {
            null -> 15
            "1", "5", "15", "60" -> b.toInt()
            else -> throw IllegalArgumentException("Invalid 'bucket': use 1, 5, 15 or 60 (minutes)")
        }
        val days = LocalDate.parse(to).toEpochDay() - LocalDate.parse(from).toEpochDay() + 1
        val worst = days * 1440 / bucket
        if (worst > MAX_POINTS) {
            throw IllegalArgumentException(
                "$days days at $bucket-minute buckets can return up to $worst points, more than $MAX_POINTS. Use a larger bucket or a shorter range.",
            )
        }
        val s = Series(metric, bucket)
        val hours = if (bucket == 60) source.minuteHours(from, to) else null
        if (hours == null) source.forEachMinute(from, to, s::add) else hours.forEach(s::add)
        return JSONObject().put("metric", metric).put("bucket", bucket).put("points", s.points())
    }

    private fun sleep(q: Map<String, String>): JSONObject {
        val (from, to) = range(q)
        val rows = source.sleepSessions(from, to, MAX_SLEEP_SESSIONS + 1, includeSignals = false)
        if (rows.size > MAX_SLEEP_SESSIONS) throw IllegalArgumentException(tooMany("sleep sessions", MAX_SLEEP_SESSIONS))
        val a = JSONArray()
        for (s in rows) a.put(sleepJson(s))
        return JSONObject().put("sessions", a)
    }

    private fun sleepRows(from: String, to: String, includeSignals: Boolean = false): List<SleepRow> {
        val rows = source.sleepSessions(from, to, MAX_SLEEP_SESSIONS + 1, includeSignals)
        require(rows.size <= MAX_SLEEP_SESSIONS) { tooMany("sleep sessions", MAX_SLEEP_SESSIONS) }
        return rows
    }

    private fun sleepScores(q: Map<String, String>): JSONObject {
        val (from, to) = range(q)
        val prior = LocalDate.parse(from).minusDays(1).toString()
        val days = sleepRows(prior, to).groupBy { it.date }
        val points = JSONArray()
        for ((date, rows) in days.toSortedMap()) {
            if (date < from) continue
            val night = SleepScoring.night(rows)
            val previous = SleepScoring.night(days[LocalDate.parse(date).minusDays(1).toString()] ?: emptyList())
            points.put(JSONObject().put("date", date).putOrNull("score", night?.let { scoreJson(SleepScoring.score(it, previous)) })
                .putOrNull("total_minutes", night?.totalMinutes).putOrNull("deep_minutes", night?.deepMinutes)
                .putOrNull("light_minutes", night?.lightMinutes).putOrNull("rem_minutes", night?.remMinutes)
                .putOrNull("awake_minutes", night?.awakeMinutes))
        }
        return JSONObject().put("nights", points)
    }

    private fun sleepNight(q: Map<String, String>): JSONObject {
        val date = date(q, "date")
        val day = date.toString()
        val rows = sleepRows(date.minusDays(1).toString(), day, includeSignals = true)
        val today = rows.filter { it.date == day }
        val sessions = today.filter { !it.nap }.sortedBy { it.bedTime }
        val naps = JSONArray(today.filter { it.nap }.map(::sleepJson))
        if (sessions.isEmpty()) return JSONObject().put("date", day).put("night", JSONObject.NULL).put("naps", naps)
        val main = SleepScoring.night(sessions)
        val previous = SleepScoring.night(rows.filter { it.date == date.minusDays(1).toString() })
        val bed = sessions.first().bedTime
        val wake = sessions.maxOf { it.wakeupTime }
        val signals = sessions.flatMap { it.signals }.toMutableList()
        val missingKinds = listOf("heart_rate", "spo2").filter { kind -> signals.none { it.kind == kind } }
        if (missingKinds.isNotEmpty()) source.forEachMinute(HealthIngest.localDate(bed, sessions.first().tzOffset), day) { m ->
            if (sessions.any { m.time >= it.bedTime && m.time < it.wakeupTime }) {
                if ("heart_rate" in missingKinds) m.heartRate?.let { signals.add(SleepSignal(m.time, "heart_rate", it.toDouble())) }
                if ("spo2" in missingKinds) m.spo2?.let { signals.add(SleepSignal(m.time, "spo2", it.toDouble())) }
            }
        }
        val stages = sessions.flatMap { it.stages }.sortedBy { it.start }
        val totals = JSONObject()
        var tracked = 0
        for (kind in listOf("deep", "light", "rem", "awake")) {
            val value = sum(sessions) { when (kind) { "deep" -> it.deepMinutes; "light" -> it.lightMinutes; "rem" -> it.remMinutes; else -> it.awakeMinutes } }
                ?: stages.filter { it.kind == kind }.takeIf { it.isNotEmpty() }?.sumOf { it.minutes }
            totals.putOrNull(kind, value)
            tracked += value ?: 0
        }
        val percentages = JSONObject()
        for (kind in listOf("deep", "light", "rem", "awake")) percentages.putOrNull(kind,
            if (totals.isNull(kind) || tracked == 0) null else Math.round(totals.getInt(kind) * 1000.0 / tracked) / 10.0)
        val series = JSONObject()
        for (kind in listOf("heart_rate", "spo2", "hrv", "snore")) {
            val values = signals.filter { it.kind == kind }.distinctBy { it.time }.sortedBy { it.time }
            series.put(kind, JSONObject().put("points", JSONArray(values.map { JSONObject().put("t", it.time).put("value", it.value) }))
                .putOrNull("min", values.minOfOrNull { it.value }).putOrNull("max", values.maxOfOrNull { it.value })
                .putOrNull("avg", values.takeIf { it.isNotEmpty() }?.let { Math.round(it.map { v -> v.value }.average() * 10) / 10.0 }))
        }
        val night = JSONObject().put("bed_time", bed).put("wakeup_time", wake).put("tz_offset", sessions.first().tzOffset)
            .put("finished", sessions.all { it.finished }).putOrNull("total_minutes", sum(sessions) { it.totalMinutes })
            .put("stage_totals", totals).put("stage_percentages", percentages)
            .put("wake_count", sessions.sumOf { it.wakeCount ?: it.stages.withIndex().count { (i, st) -> st.kind == "awake" && i > 0 && it.stages[i - 1].kind != "awake" } })
            .putOrNull("score", main?.let { scoreJson(SleepScoring.score(it, previous)) })
            .put("stages", JSONArray(stages.map { JSONObject().put("start", it.start).put("end", it.start + it.minutes * 60L).put("kind", it.kind).put("minutes", it.minutes) }))
            .put("signals", series).put("sessions", JSONArray(sessions.map(::sleepJson)))
        return JSONObject().put("date", day).put("night", night).put("naps", naps)
    }

    private fun scoreJson(score: SleepScore?): JSONObject? = score?.let {
        JSONObject().put("total", it.total).put("band", it.band).put("table_version", 1).put("sleep_minutes", it.sleepMinutes).put("duration_multiplier", it.durationMultiplier)
            .put("factors", JSONArray(it.factors.map { f -> JSONObject().put("key", f.key).put("points", f.points)
                .putOrNull("value", f.value).put("assumed", f.assumed).put("contribution", f.points * it.durationMultiplier) }))
    }

    private fun samples(q: Map<String, String>): JSONObject {
        val (from, to) = range(q)
        val rows = source.manualSamples(from, to, MAX_SAMPLES + 1)
        if (rows.size > MAX_SAMPLES) throw IllegalArgumentException(tooMany("samples", MAX_SAMPLES))
        val a = JSONArray()
        for (s in rows) a.put(JSONObject().put("t", s.time).put("kind", s.kind).put("value", s.value))
        return JSONObject().put("samples", a)
    }

    private fun workouts(q: Map<String, String>): JSONObject {
        val (from, to) = range(q)
        val rows = source.workouts(from, to, MAX_WORKOUTS + 1)
        if (rows.size > MAX_WORKOUTS) throw IllegalArgumentException(tooMany("workouts", MAX_WORKOUTS))
        val a = JSONArray()
        for (w in rows) {
            a.put(
                JSONObject().put("start", w.start).put("end", w.end).put("tz_offset", w.tzOffset).put("sport", w.sport)
                    .putOrNull("active_seconds", w.activeSeconds).putOrNull("calories", w.calories).putOrNull("avg_hr", w.avgHr).putOrNull("max_hr", w.maxHr)
                    .putOrNull("min_hr", w.minHr).putOrNull("steps", w.steps).putOrNull("distance_m", w.distanceM),
            )
        }
        return JSONObject().put("workouts", a)
    }

    private fun report(): JSONObject {
        val a = JSONArray()
        for (r in source.parseReport()) {
            val id = HealthFileId.fromHex(r.idHex)
            a.put(
                JSONObject().put("id", r.idHex).put("crc32", "%08x".format(r.crc))
                    .putOrNull("type", id?.type?.name?.lowercase())
                    .putOrNull("subtype", id?.let { it.knownSubtype?.name?.lowercase() ?: "0x%02x".format(it.subtype) })
                    .putOrNull("detail", id?.detailType?.name?.lowercase())
                    .putOrNull("version", id?.version)
                    .put("status", r.status).putOrNull("reason", r.reason).put("parser_version", r.parserVersion),
            )
        }
        return JSONObject().put("parser_version", HealthIngest.PARSER_VERSION).put("files", a)
    }

    /** Sums and extremes over one local day of minute samples; every field stays null until a sample has it. */
    class DayAccumulator {
        private val steps = Stat()
        private val activeCalories = Stat()
        private val distance = Stat()
        private val hr = Stat()
        private val spo2 = Stat()
        private val stress = Stat()
        private val stressBands = IntArray(4)

        fun add(m: MinuteRow) {
            steps.add(m.steps)
            activeCalories.add(m.activeCalories)
            distance.add(m.distanceM)
            hr.add(m.heartRate)
            spo2.add(m.spo2)
            stress.add(m.stress)
            m.stress?.takeIf { it in 0..100 }?.let { stressBands[when { it <= 25 -> 0; it <= 50 -> 1; it <= 80 -> 2; else -> 3 }]++ }
        }

        fun add(h: MinuteHour) {
            steps.add(h.steps)
            activeCalories.add(h.activeCalories)
            distance.add(h.distanceM)
            hr.add(h.heartRate)
            spo2.add(h.spo2)
            stress.add(h.stress)
            for (i in 0..3) stressBands[i] += h.stressBands[i]
        }

        fun toJson(date: String): JSONObject = dayJson(date).putOrNull("steps", steps.sum()).putOrNull("active_calories", activeCalories.sum())
            .putOrNull("distance_m", distance.sum())
            .putOrNull("avg_hr", hr.avg()).putOrNull("min_hr", hr.min).putOrNull("max_hr", hr.max)
            .putOrNull("avg_spo2", spo2.avg()).putOrNull("min_spo2", spo2.min)
            .putOrNull("avg_stress", stress.avg()).putOrNull("max_stress", stress.max).put("stress_bands", JSONArray(stressBands.toList()))
    }

    /** Sum, count and extremes of one metric's non-null values. */
    class Stat(var total: Long = 0, var count: Int = 0, var min: Int? = null, var max: Int? = null) {
        fun add(v: Int?) {
            if (v == null) return
            total += v
            count++
            min = minOf(min ?: v, v)
            max = maxOf(max ?: v, v)
        }

        fun add(s: Stat) {
            total += s.total
            count += s.count
            s.min?.let { min = minOf(min ?: it, it) }
            s.max?.let { max = maxOf(max ?: it, it) }
        }

        fun sum(): Long? = if (count == 0) null else total

        fun avg(): Long? = if (count == 0) null else Math.round(total.toDouble() / count)
    }

    /** Minute samples bucketed on the watch's local clock: steps summed, other metrics averaged to one decimal. */
    class Series(private val metric: String, bucketMinutes: Int) {
        private val seconds = bucketMinutes * 60L
        private val buckets = TreeMap<Long, LongArray>()

        fun add(m: MinuteRow) {
            val v = when (metric) {
                "steps" -> m.steps
                "heart_rate" -> m.heartRate
                "spo2" -> m.spo2
                else -> m.stress
            } ?: return
            add(m.time - Math.floorMod(m.time + m.tzOffset, seconds), v.toLong(), 1)
        }

        /** Only for 60-minute buckets: each hour adds its totals to the bucket its minutes fall in. */
        fun add(h: MinuteHour) {
            val s = when (metric) {
                "steps" -> h.steps
                "heart_rate" -> h.heartRate
                "spo2" -> h.spo2
                else -> h.stress
            }
            if (s.count > 0) add(h.start, s.total, s.count)
        }

        private fun add(start: Long, sum: Long, count: Int) {
            // A timezone change can repeat local hours, so the range alone does not bound the bucket count.
            val acc = buckets.getOrPut(start) {
                if (buckets.size >= MAX_POINTS) throw IllegalArgumentException("More than $MAX_POINTS points in this range. Use a larger bucket or a shorter range.")
                LongArray(2)
            }
            acc[0] += sum
            acc[1] += count
        }

        fun points(): JSONArray {
            val a = JSONArray()
            for ((t, acc) in buckets) {
                val value: Any = if (metric == "steps") acc[0] else Math.round(acc[0] * 10.0 / acc[1]) / 10.0
                a.put(JSONObject().put("t", t).put("value", value))
            }
            return a
        }
    }

    companion object {
        const val MAX_DAYS = 400
        const val MAX_POINTS = 40_000
        const val MAX_SAMPLES = 50_000
        const val MAX_SLEEP_SESSIONS = 2_000
        const val MAX_WORKOUTS = 5_000

        private val RANGE = setOf("from", "to")
        private val METRICS = setOf("steps", "heart_rate", "spo2", "stress")
        private val DATE = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

        private fun only(q: Map<String, String>, allowed: Set<String>): Map<String, String> {
            val extra = q.keys.firstOrNull { it !in allowed }
            if (extra != null) throw IllegalArgumentException("Unknown query parameter '$extra'")
            return q
        }

        /** Validated inclusive range as ISO dates. */
        fun range(q: Map<String, String>): Pair<String, String> {
            val from = date(q, "from")
            val to = date(q, "to")
            if (to.isBefore(from)) throw IllegalArgumentException("'to' ($to) is before 'from' ($from)")
            val days = to.toEpochDay() - from.toEpochDay() + 1
            if (days > MAX_DAYS) throw IllegalArgumentException("The range covers $days days; at most $MAX_DAYS are allowed")
            return from.toString() to to.toString()
        }

        private fun date(q: Map<String, String>, name: String): LocalDate {
            val v = q[name] ?: throw IllegalArgumentException("Missing '$name' (YYYY-MM-DD)")
            if (!v.matches(DATE)) throw IllegalArgumentException("Invalid '$name': use YYYY-MM-DD")
            return try {
                LocalDate.parse(v)
            } catch (e: DateTimeParseException) {
                throw IllegalArgumentException("Invalid '$name': $v is not a calendar date")
            }
        }

        private fun tooMany(what: String, max: Int) = "More than $max $what in this range. Use a shorter range."

        /**
         * One object per day that has any data. Daily summary values win field by field, except the
         * averages; gaps come from minute samples, and sleep totals from the nights that ended that day.
         */
        fun mergeDays(summaries: List<DailyRow>, minutes: Map<String, DayAccumulator>, sleep: List<SleepRow>): List<JSONObject> {
            val byDate = summaries.associateBy { it.date }
            val nights = sleep.filter { !it.nap }.groupBy { it.date }
            val dates = (byDate.keys + minutes.keys + nights.keys).toSortedSet()
            return dates.map { date ->
                val j = minutes[date]?.toJson(date) ?: dayJson(date)
                byDate[date]?.let { s ->
                    j.over("steps", s.steps).over("active_calories", s.activeCalories).over("calories", s.calories)
                        .over("resting_hr", s.restingHr).over("min_hr", s.minHr).over("max_hr", s.maxHr)
                        .over("min_spo2", s.minSpo2).over("max_stress", s.maxStress).over("standing_hours", s.standingHours)
                    // On a Redmi Watch 5 Active the summary's "average" HR was below the minute mean on
                    // complete days (once below the day's minimum) and its "average" stress was the last
                    // reading, so the minute mean wins and the summary only fills a day without one.
                    j.under("avg_hr", s.avgHr).under("avg_spo2", s.avgSpo2).under("avg_stress", s.avgStress)
                }
                nights[date]?.let { n ->
                    j.putOrNull("sleep_minutes", sum(n) { it.totalMinutes }).putOrNull("deep_minutes", sum(n) { it.deepMinutes })
                        .putOrNull("light_minutes", sum(n) { it.lightMinutes }).putOrNull("rem_minutes", sum(n) { it.remMinutes })
                        .putOrNull("awake_minutes", sum(n) { it.awakeMinutes })
                }
                j
            }
        }

        private fun sum(rows: List<SleepRow>, f: (SleepRow) -> Int?): Int? = rows.mapNotNull(f).takeIf { it.isNotEmpty() }?.sum()

        private val DAY_FIELDS = listOf(
            "steps", "active_calories", "calories", "distance_m", "resting_hr", "avg_hr", "min_hr", "max_hr", "avg_spo2", "min_spo2",
            "avg_stress", "max_stress", "standing_hours", "sleep_minutes", "deep_minutes", "light_minutes", "rem_minutes", "awake_minutes",
        )

        private fun dayJson(date: String): JSONObject {
            val j = JSONObject().put("date", date)
            for (f in DAY_FIELDS) j.put(f, JSONObject.NULL)
            return j.put("stress_bands", JSONArray(listOf(0, 0, 0, 0)))
        }

        fun sleepJson(s: SleepRow): JSONObject {
            val stages = JSONArray()
            for (st in s.stages) stages.put(JSONObject().put("start", st.start).put("kind", st.kind).put("minutes", st.minutes))
            return JSONObject().put("bed_time", s.bedTime).put("wakeup_time", s.wakeupTime).put("tz_offset", s.tzOffset).put("finished", s.finished)
                .putOrNull("total_minutes", s.totalMinutes).putOrNull("deep_minutes", s.deepMinutes).putOrNull("light_minutes", s.lightMinutes)
                .putOrNull("rem_minutes", s.remMinutes).putOrNull("awake_minutes", s.awakeMinutes).putOrNull("breathing_quality", s.breathingQuality).put("nap", s.nap).put("stages", stages)
                .putOrNull("wake_count", s.wakeCount).putOrNull("efficiency", s.efficiency).putOrNull("latency_seconds", s.latencySeconds)
                .putOrNull("in_bed_seconds", s.inBedSeconds).putOrNull("into_bed_time", s.intoBedTime).putOrNull("leave_bed_time", s.leaveBedTime)

        }

        /** JSONObject.put drops the key for a Kotlin null; the API spells missing values as JSON null. */
        private fun JSONObject.putOrNull(key: String, v: Any?): JSONObject = put(key, v ?: JSONObject.NULL)

        private fun JSONObject.over(key: String, v: Any?): JSONObject = if (v == null) this else put(key, v)

        private fun JSONObject.under(key: String, v: Any?): JSONObject = if (v == null || !isNull(key)) this else put(key, v)
    }
}
