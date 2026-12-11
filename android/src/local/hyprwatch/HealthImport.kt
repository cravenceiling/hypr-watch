package local.hyprwatch

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeParseException

/**
 * The body of POST /api/health/import: health history from another app, in the shapes the read
 * routes return (see API.md). Validation is strict and names the bad item, so a converter's mistake
 * fails the whole batch instead of storing rows the reads would misplace.
 */
object HealthImport {
    const val FORMAT = "hypr-watch-health-import/1"
    const val MAX_ROWS = 200_000

    class Batch(val rows: HealthRows, val dryRun: Boolean)

    fun parse(raw: ByteArray): Batch {
        val body = try {
            JSONObject(String(raw, Charsets.UTF_8))
        } catch (e: JSONException) {
            throw IllegalArgumentException("Invalid JSON")
        }
        Item(body, "body").only("format", "dry_run", "minutes", "daily", "sleep", "samples", "workouts")
        require(body.opt("format") == FORMAT) { "'format' must be \"$FORMAT\"" }
        val dryRun = body.opt("dry_run") ?: false
        require(dryRun is Boolean) { "'dry_run' must be true or false" }
        val rows = HealthRows(
            minutes = list(body, "minutes", { it.time }, ::minute),
            daily = list(body, "daily", { it.date }, ::daily),
            sleep = list(body, "sleep", { it.bedTime }, ::sleep),
            manual = list(body, "samples", { it.time to it.kind }, ::sample),
            workouts = list(body, "workouts", { it.start }, ::workout),
        )
        val total = rows.minutes.size + rows.daily.size + rows.sleep.size + rows.manual.size + rows.workouts.size
        require(total <= MAX_ROWS) { "The batch has $total rows; send at most $MAX_ROWS per request" }
        return Batch(rows, dryRun)
    }

    private fun <T> list(body: JSONObject, name: String, key: (T) -> Any, read: (Item) -> T): List<T> {
        val v = body.opt(name) ?: return emptyList()
        require(v is JSONArray) { "'$name' must be an array" }
        val seen = HashSet<Any>()
        return List(v.length()) { i ->
            val where = "$name[$i]"
            val o = v.opt(i)
            require(o is JSONObject) { "$where must be an object" }
            read(Item(o, where)).also { require(seen.add(key(it))) { "$where repeats the key of an earlier item" } }
        }
    }

    private fun minute(it: Item): MinuteRow {
        it.only("t", "tz_offset", "steps", "active_calories", "distance_m", "heart_rate", "spo2", "stress")
        val t = it.time("t")
        require(t % 60 == 0L) { "${it.where}.t must be at the start of a minute" }
        val m = MinuteRow(t, it.tz(), it.count("steps"), it.count("active_calories"), it.count("distance_m"), it.int("heart_rate", HEART),
            it.int("spo2", SPO2), it.int("stress", STRESS))
        require(listOf(m.steps, m.activeCalories, m.distanceM, m.heartRate, m.spo2, m.stress).any { v -> v != null }) { "${it.where} has no values" }
        return m
    }

    private fun daily(it: Item): DailyRow {
        it.only("date", "tz_offset", "steps", "active_calories", "calories", "resting_hr", "avg_hr", "min_hr", "max_hr", "avg_spo2", "min_spo2",
            "avg_stress", "max_stress", "standing_hours")
        val v = it.j.opt("date")
        val date = try {
            require(v is String && v.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")))
            LocalDate.parse(v)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("${it.where}.date must be YYYY-MM-DD")
        } catch (e: DateTimeParseException) {
            throw IllegalArgumentException("${it.where}.date is not a calendar date")
        }
        val tz = it.tz()
        // The local midnight that starts the day, as the watch's daily summaries are stamped.
        return DailyRow(date.toString(), date.toEpochDay() * 86_400 - tz, tz, it.count("steps"), it.count("active_calories"), it.count("calories"),
            it.int("resting_hr", HEART), it.int("avg_hr", HEART), it.int("min_hr", HEART), it.int("max_hr", HEART), it.int("avg_spo2", SPO2),
            it.int("min_spo2", SPO2), it.int("avg_stress", STRESS), it.int("max_stress", STRESS), it.int("standing_hours", 0..24))
    }

    private fun sleep(it: Item): SleepRow {
        it.only("bed_time", "wakeup_time", "tz_offset", "finished", "nap", "total_minutes", "deep_minutes", "light_minutes", "rem_minutes",
            "awake_minutes", "breathing_quality", "wake_count", "efficiency", "latency_seconds", "in_bed_seconds", "into_bed_time", "leave_bed_time", "stages")
        val bed = it.time("bed_time")
        val wake = it.time("wakeup_time")
        require(wake > bed && wake - bed <= 86_400) { "${it.where} must end after it starts and last at most 24 hours" }
        val minutes = 0..1440
        val a = it.j.opt("stages") ?: JSONArray()
        require(a is JSONArray) { "${it.where}.stages must be an array" }
        val stages = List(a.length()) { i ->
            val o = a.opt(i)
            val s = Item(o as? JSONObject ?: throw IllegalArgumentException("${it.where}.stages[$i] must be an object"), "${it.where}.stages[$i]")
            s.only("start", "kind", "minutes")
            val kind = s.j.opt("kind")
            require(kind in STAGES) { "${s.where}.kind must be awake, light, deep or rem" }
            val row = SleepStageRow(s.time("start"), kind as String, s.int("minutes", minutes, required = true)!!)
            require(row.start >= bed && row.start + row.minutes * 60L <= wake) { "${s.where} must lie within the session" }
            row
        }.sortedBy { it.start }
        return SleepRow(bed, wake, it.tz(), it.bool("finished", true), it.int("breathing_quality", 0..100), it.int("total_minutes", minutes),
            it.int("deep_minutes", minutes), it.int("light_minutes", minutes), it.int("rem_minutes", minutes), it.int("awake_minutes", minutes),
            stages, HealthIngest.SOURCE_IMPORT, nap = it.bool("nap", false), wakeCount = it.int("wake_count", 0..1440),
            efficiency = it.int("efficiency", 0..100), latencySeconds = it.long("latency_seconds", 0L..86_400L), inBedSeconds = it.long("in_bed_seconds", 0L..86_400L),
            intoBedTime = it.long("into_bed_time", TIMES), leaveBedTime = it.long("leave_bed_time", TIMES))
    }

    private fun sample(it: Item): ManualRow {
        it.only("t", "tz_offset", "kind", "value")
        val kind = it.j.opt("kind")
        val range = when (kind) {
            "heart_rate" -> HEART
            "spo2" -> SPO2
            "stress" -> STRESS
            else -> throw IllegalArgumentException("${it.where}.kind must be heart_rate, spo2 or stress")
        }
        return ManualRow(it.time("t"), it.tz(), kind as String, it.int("value", range, required = true)!!)
    }

    private fun workout(it: Item): WorkoutRow {
        it.only("start", "end", "tz_offset", "sport", "active_seconds", "calories", "avg_hr", "max_hr", "min_hr", "steps", "distance_m")
        val start = it.time("start")
        val end = it.time("end")
        require(end >= start && end - start <= 7 * 86_400) { "${it.where} must end after it starts and last at most 7 days" }
        val sport = it.j.opt("sport")
        require(sport is String && sport.matches(Regex("[a-z0-9_]{1,40}"))) { "${it.where}.sport must be 1 to 40 of a-z, 0-9 and _" }
        return WorkoutRow(start, end, it.tz(), sport, it.count("active_seconds"), it.count("calories"), it.int("avg_hr", HEART), it.int("max_hr", HEART),
            it.int("min_hr", HEART), it.count("steps"), it.count("distance_m"))
    }

    private class Item(val j: JSONObject, val where: String) {
        fun only(vararg names: String) {
            val extra = j.keys().asSequence().firstOrNull { it !in names }
            require(extra == null) { "$where has an unknown field '$extra'" }
        }

        fun long(name: String, range: LongRange, required: Boolean = false): Long? {
            val v = j.opt(name)
            if (v == null || v == JSONObject.NULL) {
                require(!required) { "$where.$name is required" }
                return null
            }
            // org.json reads whole numbers as Int or Long and anything else as Double or BigDecimal.
            require((v is Int || v is Long) && (v as Number).toLong() in range) { "$where.$name must be a whole number from ${range.first} to ${range.last}" }
            return (v as Number).toLong()
        }

        fun int(name: String, range: IntRange, required: Boolean = false): Int? = long(name, range.first.toLong()..range.last.toLong(), required)?.toInt()

        fun count(name: String): Int? = int(name, 0..Int.MAX_VALUE)

        fun time(name: String): Long = long(name, TIMES, required = true)!!

        fun tz(): Int = int("tz_offset", -14 * 3600..14 * 3600, required = true)!!

        fun bool(name: String, default: Boolean): Boolean {
            val v = j.opt(name) ?: return default
            require(v is Boolean) { "$where.$name must be true or false" }
            return v
        }
    }

    private val TIMES = 946_684_800L..4_102_444_800L
    private val HEART = 1..250
    private val SPO2 = 1..100
    private val STRESS = 0..100
    private val STAGES = setOf("awake", "light", "deep", "rem")
}
