package ee.schimke.composeai.rcwidget.wear.live

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How long a live widget may wait for its content, how long it stays awake, and how often it may
 * push.
 *
 * @property firstFrameBudget How long a host request waits for content that holds its first frame
 *   ([WaitFor]) before sending what it has. Applies only when there is no current or saved
 *   document to send at once.
 * @property requestWindow How long a session stays warm after a host request, so a late load can
 *   still be pushed. The process is only sure to run while the host is bound, so keep this short.
 * @property updateSettleBudget How long an update ([RcWearWidgetUpdates.update]) waits for held
 *   content. The caller (a worker, a receiver) keeps the process awake for it.
 * @property frameBudget Frames a session may run per wake. Content that never goes idle (an
 *   infinite transition, a `withFrameNanos` loop) is rendered as it stands once it is spent. Motion
 *   belongs in the document, not in recompositions.
 * @property minPushInterval The shortest time between two pushes to one widget; a change sooner is
 *   held and folded into one push.
 * @property maxSessions Retained compositions kept in memory; the least recently used beyond it is
 *   disposed, keeping its saved document.
 */
public class RcLivePolicy(
  public val firstFrameBudget: Duration = 250.milliseconds,
  public val requestWindow: Duration = 2.seconds,
  public val updateSettleBudget: Duration = 2.seconds,
  public val frameBudget: Int = 30,
  public val minPushInterval: Duration = 1.seconds,
  public val maxSessions: Int = 4,
) {
  init {
    require(frameBudget > 0) { "frameBudget must be positive" }
    require(maxSessions > 0) { "maxSessions must be positive" }
  }
}
