package local.hyprwatch

import kotlin.math.abs

/** Points before the duration multiplier, with the input used to choose them. */
data class SleepScoreFactor(val key: String, val points: Double, val value: Double?, val assumed: Boolean = false)
data class SleepScore(val total: Int, val band: String, val durationMultiplier: Double, val factors: List<SleepScoreFactor>, val sleepMinutes: Int)

/** Deterministic scoring with Poor, Fair, Good and Excellent bands. */
object SleepScoring {
    fun score(session: SleepRow, previous: SleepRow? = null): SleepScore? {
        val total = session.totalMinutes ?: return null
        if (!session.finished || session.nap || total < 180) return null
        val deep = session.deepMinutes?.takeIf { it > 0 }?.toDouble() ?: total * 0.3
        val light = session.lightMinutes?.takeIf { it > 0 }?.toDouble() ?: total * 0.5
        val rem = session.remMinutes?.takeIf { it > 0 }?.toDouble() ?: maxOf(0.0, total - deep - light)
        fun ratio(minutes: Double) = (minutes * 100 / total).toInt().toDouble()
        val dp = ratio(deep)
        val lp = ratio(light)
        val rp = ratio(rem)
        val hour = Math.floorMod(session.bedTime + session.tzOffset, 86400L) / 60 / 60.0
        val wakes = session.wakeCount ?: session.stages.withIndex().count { (i, st) -> st.kind == "awake" && i > 0 && session.stages[i - 1].kind != "awake" }
        val wake = session.awakeMinutes ?: session.stages.filter { it.kind == "awake" }.sumOf { it.minutes }
        val last = session.stages.maxByOrNull { it.start }?.kind
        val deviation = previous?.let { abs(session.bedTime - it.bedTime - 86400) / 60.0 }
        val regularity = deviation ?: 41.0
        val factors = listOf(
            SleepScoreFactor("deep", when { dp <= 5 -> 20.0; dp <= 10 -> 22.0; dp <= 25 -> 24.0; dp <= 35 -> 22.0; else -> 20.0 }, dp, (session.deepMinutes ?: 0) <= 0),
            SleepScoreFactor("light", when { lp <= 50 -> 10.0; lp <= 60 -> 12.0; else -> 10.0 }, lp, (session.lightMinutes ?: 0) <= 0),
            SleepScoreFactor("rem", when { rp <= 10 -> 20.0; rp <= 20 -> 22.0; rp <= 25 -> 24.0; rp <= 35 -> 22.0; else -> 20.0 }, rp, (session.remMinutes ?: 0) <= 0),
            SleepScoreFactor("bedtime", when { hour <= 1 -> 13.0; hour <= 2 -> 10.0; hour <= 3 -> 7.0; hour <= 9 -> 4.0; hour <= 18 -> 14.0; hour <= 20 -> 16.0; hour <= 22 -> 17.0; hour <= 23 -> 19.0; else -> 16.0 }, hour),
            SleepScoreFactor("wake_count", when (wakes) { 0 -> 7.0; 1 -> 4.0; 2 -> 0.0; 3 -> -4.0; 4 -> -6.0; 5 -> -8.0; else -> -10.0 }, wakes.toDouble(), session.wakeCount == null),
            SleepScoreFactor("last_stage", when (last) { "deep" -> 2.5; "rem" -> 4.5; else -> 3.5 }, when (last) { "deep" -> 2.0; "rem" -> 4.0; "light" -> 3.0; "awake" -> 5.0; else -> null }, last == null),
            SleepScoreFactor("regularity", when { regularity <= 25 -> 9.5; regularity <= 30 -> 8.5; regularity <= 35 -> 7.5; regularity <= 40 -> 6.5; regularity <= 45 -> 5.5; regularity <= 50 -> 4.5; regularity <= 55 -> 3.5; regularity <= 60 -> 2.5; else -> 1.5 }, deviation, previous == null),
            SleepScoreFactor("awake", when { wake <= 30 -> 0.0; wake <= 40 -> -4.0; wake <= 50 -> -6.0; wake <= 60 -> -8.0; else -> -10.0 }, wake.toDouble(), session.awakeMinutes == null),
        )
        val multiplier = when { total < 420 -> 1.0 - (420 - total) / 750.0; total <= 540 -> 1.0; total <= 600 -> 0.97; total <= 720 -> 0.94; else -> 0.91 }
        val value = (multiplier * factors.sumOf { it.points }).toInt().coerceIn(0, 100)
        return SleepScore(value, band(value), multiplier, factors, total)
    }

    fun band(score: Int): String = when { score < 61 -> "Poor"; score < 75 -> "Fair"; score < 85 -> "Good"; else -> "Excellent" }

    /** A night can be split by a wake gap; the duration threshold applies to its combined sleep. */
    fun night(sessions: List<SleepRow>): SleepRow? {
        val rows = sessions.filter { !it.nap && it.finished && (it.totalMinutes ?: 0) > 0 }.sortedBy { it.bedTime }
        if (rows.sumOf { it.totalMinutes!! } < 180) return null
        fun sum(f: (SleepRow) -> Int?): Int? = rows.mapNotNull(f).takeIf { it.size == rows.size }?.sum()
        return rows.first().copy(wakeupTime = rows.last().wakeupTime, totalMinutes = sum { it.totalMinutes },
            deepMinutes = sum { it.deepMinutes }, lightMinutes = sum { it.lightMinutes }, remMinutes = sum { it.remMinutes },
            awakeMinutes = sum { it.awakeMinutes }, wakeCount = if (rows.all { it.wakeCount != null }) rows.sumOf { it.wakeCount!! } else null,
            stages = rows.flatMap { it.stages }.sortedBy { it.start }, signals = rows.flatMap { it.signals }.sortedBy { it.time })
    }
}
