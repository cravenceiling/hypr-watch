package local.hyprwatch

object HealthSleepScoreTest {
    @JvmStatic
    fun main(args: Array<String>) {
        val bed = 1_767_306_600L // 22:30 UTC
        val ideal = SleepRow(bed, bed + 480 * 60, 0, true, null, 480, 96, 264, 120, 0,
            listOf(SleepStageRow(bed, "deep", 96), SleepStageRow(bed + 96 * 60, "light", 264), SleepStageRow(bed + 360 * 60, "rem", 120)), 2, wakeCount = 0)
        val previous = ideal.copy(bedTime = bed - 86400, wakeupTime = ideal.wakeupTime - 86400)
        fun expect(actual: Any?, expected: Any?) = check(actual == expected) { "expected $expected, got $actual" }
        expect(Math.floorMod(bed, 86400L), 22 * 3600L + 30 * 60)
        expect(SleepScoring.score(ideal, previous)?.total, 100)
        expect(SleepScoring.score(ideal)?.total, 96)
        expect(SleepScoring.score(ideal, previous)?.factors?.sumOf { it.points }, 100.0)
        expect(SleepScoring.score(ideal.copy(totalMinutes = 300, deepMinutes = 60, lightMinutes = 165, remMinutes = 75), previous)?.total, 84)
        expect(SleepScoring.score(ideal.copy(totalMinutes = 180, deepMinutes = 36, lightMinutes = 99, remMinutes = 45), previous)?.total, 68)
        expect(SleepScoring.score(ideal.copy(totalMinutes = 600, deepMinutes = 120, lightMinutes = 330, remMinutes = 150), previous)?.total, 97)
        expect(SleepScoring.score(ideal.copy(wakeCount = 2, awakeMinutes = 45), previous)?.total, 87)
        expect(SleepScoring.score(ideal.copy(bedTime = bed + 7200), previous)?.total, 86)
        val poor = ideal.copy(bedTime = bed - 14 * 3600 - 1800, totalMinutes = 180, deepMinutes = 9, lightMinutes = 144, remMinutes = 27,
            awakeMinutes = 65, wakeCount = 6, stages = listOf(SleepStageRow(bed, "deep", 180)))
        expect(SleepScoring.score(poor, previous)?.total, 27)
        expect(SleepScoring.score(ideal.copy(totalMinutes = 179)), null)
        expect(SleepScoring.score(ideal.copy(nap = true)), null)
        expect(SleepScoring.score(ideal.copy(finished = false)), null)
        expect(SleepScoring.score(ideal.copy(totalMinutes = null)), null)
        expect(SleepScoring.score(ideal.copy(remMinutes = 0))?.factors?.first { it.key == "rem" }?.assumed, true)
        expect(listOf(60, 61, 74, 75, 84, 85).map(SleepScoring::band), listOf("Poor", "Fair", "Fair", "Good", "Good", "Excellent"))
        val split = SleepScoring.night(listOf(ideal.copy(totalMinutes = 240), ideal.copy(bedTime = bed + 18000, totalMinutes = 240), ideal.copy(nap = true)))!!
        expect(split.totalMinutes, 480)
        expect(split.bedTime, bed)
        expect(split.wakeCount, 0)
        for ((first, second, expectedScore) in listOf(Triple(150, 200, 90), Triple(120, 120, 76))) {
            val combined = SleepScoring.night(listOf(
                ideal.copy(wakeupTime = bed + first * 60, totalMinutes = first, deepMinutes = first / 5,
                    lightMinutes = first * 55 / 100, remMinutes = first / 4),
                ideal.copy(bedTime = bed + 18000, totalMinutes = second, deepMinutes = second / 5,
                    lightMinutes = second * 55 / 100, remMinutes = second / 4),
                ideal.copy(nap = true), ideal.copy(finished = false), ideal.copy(totalMinutes = null),
            ))!!
            expect(combined.totalMinutes, first + second)
            expect(SleepScoring.score(combined, previous)?.total, expectedScore)
        }
        expect(SleepScoring.night(listOf(ideal.copy(totalMinutes = 89), ideal.copy(totalMinutes = 90))), null)
        expect(SleepScoring.night(emptyList()), null)
        val incomplete = SleepScoring.night(listOf(ideal, ideal.copy(bedTime = bed + 36000, deepMinutes = null, lightMinutes = null, remMinutes = null)))!!
        expect(SleepScoring.score(incomplete)?.factors?.filter { it.key in listOf("deep", "light", "rem") }?.all { it.assumed }, true)
        for (hour in listOf(1, 2, 3, 9, 18, 20, 22, 23)) {
            val at = bed - Math.floorMod(bed, 86400L) + hour * 3600
            val exact = SleepScoring.score(ideal.copy(bedTime = at))!!.factors.first { it.key == "bedtime" }
            val seconds = SleepScoring.score(ideal.copy(bedTime = at + 59))!!.factors.first { it.key == "bedtime" }
            expect(seconds, exact)
        }
        println("Sleep score: 35 checks passed")
    }
}
