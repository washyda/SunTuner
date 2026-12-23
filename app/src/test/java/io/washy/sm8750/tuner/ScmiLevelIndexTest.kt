package io.washy.sm8750.tuner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ScmiLevelIndexTest {
    // Venice PDP DESCRIBE_LEVELS replay with simulated frequencies and voltages.
    private val reverse = checkNotNull(javaClass.getResource("/scmi-venice-simulated.csv"))
        .readText().trim().lines()

    private fun report(current: List<String>, baseline: List<String> = reverse): String = """
        BOOT 11111111-2222-3333-4444-555555555555
        STATE CDT_WRITTEN
        CDT_DISK slt_enabled
        CDT_KEY7 1
        CDT_HAS_BACKUP 1
        CDT_PLATFORM v5
        BOOT_CDT applied
        BOOT_PLATFORM_INFO v5
        APNS_SLOT unknown
        ONLINE 0-7
        BASELINE_SOURCE persisted
        TOPOLOGY 1:0:0-2 2:3:3-5 0:6:6-7
        PLAN_MODEL SM8950
        BEGIN baseline
    """.trimIndent() + "\n" + (baseline + "BEGIN current" + current + "END").joinToString("\n")

    private fun firstDomain(vararg indices: Int): List<String> =
        indices.mapIndexed { i, value -> reverse[i].substringBeforeLast(',') + "," + value } + reverse.drop(4)

    @Test
    fun preservesQueryOrderAndVoltageAcrossIndexDirections() {
        val plan = parsePlan(report(reverse))
        assertEquals(plan.current, plan.baseline)
        for (domain in plan.current.groupBy { it.domain }.values) {
            assertEquals(listOf(0, 1, 2, 3), domain.map { it.index })
            assertEquals(listOf(680, 720, 760, 800), domain.map { it.millivolts })
        }
        val mixed = parsePlan(report(firstDomain(0, 1, 2, 3)))
        assertEquals(plan.current, mixed.current)
        assertEquals(plan.current, mixed.baseline)
    }

    @Test
    fun rejectsBrokenIndicesAndDiscardsInvalidBaselines() {
        for (rows in listOf(
            firstDomain(3, 2, 2, 0),
            firstDomain(3, 1, 2, 0),
            firstDomain(4, 3, 2, 1),
            firstDomain(0, 1, 3, 2),
            firstDomain(3, 2, 1),
            reverse.map { it.replace("0,1,2000000,", "0,0,2000000,") },
        )) {
            assertThrows(IllegalArgumentException::class.java) { parsePlan(report(rows)) }
            assertEquals(BaselineSource.NONE, parsePlan(report(reverse, rows)).baselineSource)
        }
    }
}
