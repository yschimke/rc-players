package ee.schimke.composeai.rcwidget.wear.live

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.ProduceStateScope
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onEach

/**
 * What widget content is still waiting for. Each [WaitFor] whose condition is false holds the first
 * frame; the host sends it once nothing holds it and the composition has settled, or when the
 * widget's [RcLivePolicy] budget runs out, whichever is first.
 *
 * Content never names a time: the budget is the library's, because it is a power decision.
 */
public class RcWidgetReadiness internal constructor() {
  private val holdCount = MutableStateFlow(0)

  /** How many [WaitFor]s hold the frame now. */
  public val holds: StateFlow<Int> = holdCount.asStateFlow()

  internal fun hold() {
    holdCount.value += 1
  }

  internal fun release() {
    holdCount.value -= 1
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
 * [collectAsStateWithLifecycle] that holds the widget's first frame ([WaitFor]) until the flow's
 * first value: a `DataStore`'s `data`, say, whose first read is file I/O. Collection follows the
 * widget session's lifecycle, so it stops while the session is parked.
 */
@Composable
public fun <T> Flow<T>.collectAsWidgetState(
  initial: T,
  minActiveState: Lifecycle.State = Lifecycle.State.STARTED,
): State<T> {
  var received by remember(this) { mutableStateOf(false) }
  val tracked = remember(this) { onEach { received = true } }
  val state = tracked.collectAsStateWithLifecycle(initial, minActiveState = minActiveState)
  WaitFor(received)
  return state
}

/**
 * [produceState] that holds the widget's first frame ([WaitFor]) until [producer] first sets a value
 * or returns.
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
