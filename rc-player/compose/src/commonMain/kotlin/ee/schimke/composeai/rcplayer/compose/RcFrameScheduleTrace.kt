package ee.schimke.composeai.rcplayer.compose

import ee.schimke.composeai.rcplayer.trace.RcFrameReason
import ee.schimke.composeai.rcplayer.trace.RcTrace
import ee.schimke.composeai.rcplayer.trace.RcTraceCategory

/**
 * What the player's frame scheduling tells a trace: why it woke, why it drew, and what it plans
 * next. See `docs/design/RC_IDLE_BENCHMARKS.md` §2.
 *
 * - [wake] is called as a scheduling loop **resumes** (a `delay` returned, a frame callback ran, a
 *   host value arrived), before the loop decides whether to ask for a frame, so a wake that draws
 *   nothing is still on the timeline as an `rc:wake/<reason>` instant.
 * - [cause] records why the next frame will happen without claiming a wake: a loop that bumps an
 *   invalidation after its own frame causes a second frame, but did not wake the CPU again.
 * - [frame] marks each document frame (`RcPlayerState.beginFrame`) with the pending reason, then
 *   clears it to [RcFrameReason.EXTERNAL]: a frame no loop asked for says so.
 *
 * Every method returns at once unless [RcTrace.isEnabled] says something listens to
 * [RcTraceCategory.FRAME]. With nothing listening the player pays one call per wake or frame, and
 * an R8 rule folding that call (`rc-player/trace/rc-player-no-trace.pro`) removes even that. The
 * reason is a `const` string and the instant names are precomputed, so nothing allocates either
 * way.
 */
internal class RcFrameScheduleTrace {
  private var pendingReason: String = RcFrameReason.FIRST
  private var frameId: Long = 0L
  private var lastClockReads: Long = -1L
  private var lastNextWake: Long = Long.MIN_VALUE

  fun wake(reason: String) {
    if (!RcTrace.isEnabled(RcTraceCategory.FRAME)) return
    pendingReason = reason
    RcTrace.instant(RcTraceCategory.FRAME, RcFrameReason.wakeName(reason))
  }

  fun cause(reason: String) {
    if (!RcTrace.isEnabled(RcTraceCategory.FRAME)) return
    pendingReason = reason
  }

  /** A host value arrived: the event a settle time is measured from, and a wake. */
  fun namedValueArrived() {
    if (!RcTrace.isEnabled(RcTraceCategory.FRAME)) return
    RcTrace.instant(RcTraceCategory.FRAME, NAMED_VALUE_EVENT)
    wake(RcFrameReason.NAMED_VALUE)
  }

  fun frame(epochMillis: Long) {
    if (!RcTrace.isEnabled(RcTraceCategory.FRAME)) return
    frameId += 1
    RcTrace.frame(pendingReason, epochMillis, frameId)
    pendingReason = RcFrameReason.EXTERNAL
  }

  /** The player's clock-read classification: 0 none, 1 every second, 2 continuous. */
  fun clockReads(value: Int) {
    if (!RcTrace.isEnabled(RcTraceCategory.FRAME)) return
    if (value.toLong() == lastClockReads) return
    lastClockReads = value.toLong()
    RcTrace.counter(RcTraceCategory.FRAME, CLOCK_READS, value.toLong())
  }

  /** When the player next means to wake; [Long.MAX_VALUE] when only an external event will. */
  fun nextWake(epochMillis: Long) {
    if (!RcTrace.isEnabled(RcTraceCategory.FRAME)) return
    if (epochMillis == lastNextWake) return
    lastNextWake = epochMillis
    RcTrace.counter(RcTraceCategory.FRAME, NEXT_WAKE, epochMillis)
  }

  companion object {
    const val NAMED_VALUE_EVENT: String = "rc:event/namedValue"
    const val CLOCK_READS: String = "rc:clockReads"
    const val NEXT_WAKE: String = "rc:nextWakeEpochMillis"
  }
}
