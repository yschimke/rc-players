package ee.schimke.composeai.rccreation.livesample

import ee.schimke.composeai.rccreation.bridge.RcLiveRows
import kotlinx.coroutines.CoroutineScope

/** One session of the conference. */
data class Session(
  val id: Int,
  val title: String,
  val room: String,
  val votes: Int,
  val live: Boolean,
)

/** What the server needs of its database. */
interface SessionStore {
  /**
   * The live sessions of [room], or of every room when null. The subscription is a child of
   * [scope]: it ends with it, and fails it when the connection is lost.
   */
  fun sessions(scope: CoroutineScope, room: String?): LiveSessions
}

/** A subscription's rows, and the write its cards offer. */
class LiveSessions(val rows: RcLiveRows<Int, Session>, val vote: (id: Int) -> Unit)
