package ee.schimke.composeai.rcwidget.wear.live

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProduceStateScope
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * What widget content is still waiting for. Each [WaitFor] whose condition is false holds the first
 * frame; the host sends it once nothing holds it and the composition has settled, or when the
 * widget's [RcLivePolicy] budget runs out, whichever is first.
 *
 * A subscription ([collectAsWidgetState]) holds the frame again at every wake, until its first
 * value after that wake: a parked session's collectors are stopped, so what they last showed may be
 * stale, and the value a fresh subscription delivers first (a `DataStore`'s current data) is the one
 * worth waiting for. Later values are ordinary changes and are never waited for.
 *
 * Content never names a time: the budget is the library's, because it is a power decision.
 */
public class RcWidgetReadiness internal constructor() {
  private val holdCount = MutableStateFlow(0)
  private val subscriptions = LinkedHashSet<Subscription>()
  private var awake = false

  /** How many holds are on the frame now. */
  public val holds: StateFlow<Int> = holdCount.asStateFlow()

  internal fun hold() {
    holdCount.update { it + 1 }
  }

  internal fun release() {
    holdCount.update { it - 1 }
  }

  /** The session wakes: every subscription waits for its first value again. Before collectors restart. */
  internal fun wake() =
    synchronized(this) {
      awake = true
      subscriptions.forEach { it.await() }
    }

  /** The session parks: its collectors stop, so nothing they were waiting for will come. */
  internal fun park() =
    synchronized(this) {
      awake = false
      subscriptions.forEach { it.cancel() }
    }

  /**
   * One flow's collection in the content. Remembered, so it joins when the content enters the
   * composition and leaves with it.
   */
  internal inner class Subscription(private val rearm: Boolean) : RememberObserver {
    private var waiting = false

    fun await() {
      if (rearm && !waiting) {
        waiting = true
        hold()
      }
    }

    fun cancel() {
      if (waiting) {
        waiting = false
        release()
      }
    }

    /** A value arrived: the first since the wake releases the hold, later ones do nothing. */
    fun arrived() = synchronized(this@RcWidgetReadiness) { cancel() }

    override fun onRemembered() =
      synchronized(this@RcWidgetReadiness) {
        subscriptions += this
        // Composed while awake: the first subscription waits as a wake's would.
        if (awake) {
          waiting = true
          hold()
        }
      }

    override fun onForgotten() = leave()

    override fun onAbandoned() = leave()

    private fun leave() =
      synchronized(this@RcWidgetReadiness) {
        subscriptions -= this
        cancel()
      }
  }
}

/**
 * The readiness of the widget session composing this content, or null outside one (an app's own
 * preview), where [WaitFor] does nothing.
 */
public val LocalRcWidgetReadiness: ProvidableCompositionLocal<RcWidgetReadiness?> =
  staticCompositionLocalOf {
    null
  }

/**
 * Holds the widget's first frame while [ready] is false, as `BackHandler(enabled)` holds back: works
 * with whatever loading state the content already has.
 *
 * ```
 * val ui by state.collectAsStateWithLifecycle()
 * WaitFor(ui !is UiState.Loading)
 * ```
 */
@Composable
public fun WaitFor(ready: Boolean) {
  val readiness = LocalRcWidgetReadiness.current ?: return
  if (!ready) {
    DisposableEffect(readiness) {
      readiness.hold()
      onDispose { readiness.release() }
    }
  }
}

/**
 * [collectAsStateWithLifecycle] that holds the widget's frame ([WaitFor]) until this subscription's
 * first value, at the first composition and again at every wake: a `DataStore`'s `data`, say, whose
 * read is I/O. Only the first value after each wake is waited for. Collection follows the widget
 * session's lifecycle, so it stops while the session is parked, and the state keeps the last value
 * meanwhile.
 *
 * A flow with no current value (a `SharedFlow` without replay) may never emit on a wake; the
 * policy's budget bounds the wait.
 */
@Composable
public fun <T> Flow<T>.collectAsWidgetState(
  initial: T,
  minActiveState: Lifecycle.State = Lifecycle.State.STARTED,
): State<T> {
  val readiness = LocalRcWidgetReadiness.current
  // One subscription and one state per call site, as `collectAsStateWithLifecycle` keeps: a new
  // flow instance restarts the collector, not the wait or the value shown. A collector active
  // while parked is never restarted by a wake, so it has nothing to wait for.
  val subscription =
    remember(readiness) {
      readiness?.Subscription(rearm = minActiveState.isAtLeast(Lifecycle.State.STARTED))
    }
  val owner = LocalLifecycleOwner.current
  val state = remember { mutableStateOf(initial) }
  LaunchedEffect(this, owner, minActiveState, subscription) {
    owner.repeatOnLifecycle(minActiveState) {
      collect { value ->
        state.value = value
        if (subscription != null) {
          // Applied before the hold is released, so the recomposer already has the change as
          // pending work: a settle waits for it to be composed, not just for the hold.
          Snapshot.sendApplyNotifications()
          subscription.arrived()
        }
      }
    }
  }
  return state
}

/**
 * [produceState] that holds the widget's first frame ([WaitFor]) until [producer] first sets a value
 * or returns. It runs once per composition, not per wake: a parked session keeps what it produced.
 * For data that should be read fresh at each wake, use [collectAsWidgetState].
 */
@Composable
public fun <T> produceWidgetState(
  initial: T,
  vararg keys: Any?,
  producer: suspend ProduceStateScope<T>.() -> Unit,
): State<T> {
  var produced by remember(*keys) { mutableStateOf(false) }
  val state =
    produceState(initial, *keys) {
      val outer = this
      val scope =
        object : ProduceStateScope<T> by outer {
          override var value: T
            get() = outer.value
            set(next) {
              outer.value = next
              produced = true
            }
        }
      try {
        scope.producer()
      } finally {
        produced = true
      }
    }
  WaitFor(produced)
  return state
}
