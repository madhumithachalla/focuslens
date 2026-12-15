package com.focuslens

import org.junit.Assert.assertTrue
import org.junit.Test

class DoomScrollModelTest {

    private fun x(streak: Long, reels: Int = 0, minutes: Long = 0, late: Boolean = false, breaks: Int = 0) =
        DoomScrollModel.features(streak, reels, minutes, late, breaks)

    private val prior = doubleArrayOf(-3.0, 4.0, 1.0, 1.0, 0.8, -0.5)

    @Test
    fun shortRunIsLowRisk() {
        assertTrue(DoomScrollModel.risk(prior, x(streak = 5)) < DoomScrollModel.NUDGE_AT)
    }

    @Test
    fun thirtyMinuteRunReachesBreakLevel() {
        assertTrue(DoomScrollModel.risk(prior, x(streak = 30, reels = 10, minutes = 60)) >= DoomScrollModel.BREAK_AT)
    }

    @Test
    fun riskRisesWithStreak() {
        val short = DoomScrollModel.risk(prior, x(streak = 10))
        val long = DoomScrollModel.risk(prior, x(streak = 25))
        assertTrue(long > short)
    }

    @Test
    fun fitMovesTowardLabelsTheUserGave() {
        // Every nudge at a 12 minute run was answered by leaving the app: those nudges were right,
        // so risk at that point should go up after fitting.
        val samples = (1..20).map { x(streak = 12) to 1.0 } + (1..20).map { x(streak = 2) to 0.0 }
        val fitted = DoomScrollModel.fit(samples)
        assertTrue(DoomScrollModel.risk(fitted, x(streak = 12)) > DoomScrollModel.risk(prior, x(streak = 12)))
    }
}
