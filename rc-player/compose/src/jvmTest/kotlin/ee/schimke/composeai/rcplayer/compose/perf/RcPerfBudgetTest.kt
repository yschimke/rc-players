package ee.schimke.composeai.rcplayer.compose.perf

import ee.schimke.composeai.rcplayer.trace.RcFrameReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Plays every fixture budget ([RcIdleBudgets]), and checks the DSL reports what it should. */
class RcPerfBudgetTest {
  @Test fun static() = RcIdleBudgets.static.assertMet()

  @Test fun digitalSeconds() = RcIdleBudgets.digitalSeconds(inLayout = false).assertMet()

  @Test fun digitalSecondsInALayout() = RcIdleBudgets.digitalSeconds(inLayout = true).assertMet()

  @Test fun digitalMinutes() = RcIdleBudgets.digitalMinutes.assertMet()

  @Test fun continuous() = RcIdleBudgets.continuous.assertMet()

  @Test fun complicationUpdate() = RcIdleBudgets.complication.assertMet()

  @Test fun wakeIn() = RcIdleBudgets.wakeIn.assertMet()

  @Test fun impulse() = RcIdleBudgets.impulse.assertMet()

  /** A budget the run breaks names every rule it broke, not just the first. */
  @Test
  fun aBrokenBudgetListsEveryViolation() {
    val violations =
      rcPerfBudget("wrong", RcIdleFixtures.secondOfMinuteBar(inLayout = false)) {
          scenario("too strict", duration = 5.seconds) {
            frames { exactly(1).perMinute() }
            quiet { after(100.milliseconds) }
            wakeReasons { only(RcFrameReason.MINUTE_TICK) }
          }
        }
        .check()
    val messages = violations.map { it.message }

    assertTrue(messages.any { it.startsWith("not quiet in 100..5000ms") }, "$messages")
    assertTrue(messages.any { it.startsWith("wake reasons [secondTick]") }, "$messages")
    // Five seconds hold no whole minute, so the minute cadence has no window to fail.
    assertEquals(2, violations.size, "$messages")
  }

  /**
   * Every frame of an impulse that draws nothing new is wasted: the cadence is what the document
   * asked for, and only the pixels say it showed nothing.
   */
  @Test
  fun anImpulseThatDrawsNothingNewWastesEveryFrameAfterTheFirst() {
    val run = RcIdleHarness.run(RcIdleFixtures.impulseFace, durationMillis = 3_000)

    assertEquals(run.renders.drop(1), run.wastedRenders, run.summary())
    assertTrue(run.wastedRenders.size > 50, run.summary())
  }

  /** A face showing its second changes a bar one pixel wide each tick: a sixtieth of the screen. */
  @Test
  fun aSecondsTickDamagesOnlyTheChangedColumn() {
    val run = RcIdleHarness.run(RcIdleFixtures.secondOfMinuteBar(false), durationMillis = 5_000)

    assertEquals(1.0, run.damage.first())
    // After the startup frame that repeats the first (the baseline in [RcIdleBudgets]).
    assertEquals(0.0, run.damage[1])
    assertEquals(setOf(1.0 / 60), run.damage.drop(2).toSet(), run.summary())
  }
}
