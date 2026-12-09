package ee.schimke.composeai.rccreation.bridge

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import ee.schimke.composeai.rccreation.compose.action.RemoteAction
import ee.schimke.composeai.rccreation.compose.action.hostAction
import ee.schimke.composeai.rccreation.compose.state.rs
import ee.schimke.composeai.rcplayer.editstream.RcStreamEvent

/**
 * The bridge content writes through in a stream: a document for another process, as
 * [RcDocumentBridge] writes, except that an action's handler is kept, by name, and runs when a
 * player of the stream reports that action ([dispatch]). So `bridge.action("save") { … }` in
 * streamed content is called back when the player's user taps it, on the composition's thread.
 */
@OptIn(ExperimentalRcCreationApi::class)
internal class RcStreamBridge : RcHostBridge by RcDocumentBridge {
  /** The handlers of the actions the content declares now, by name; used on the stream's thread. */
  private val handlers = HashMap<String, () -> Unit>()

  @Composable
  override fun action(name: String, handler: () -> Unit): RemoteAction {
    val current = rememberUpdatedState(handler)
    DisposableEffect(name) {
      val registered = { current.value() }
      handlers[name] = registered
      onDispose { if (handlers[name] === registered) handlers.remove(name) }
    }
    return hostAction(name.rs)
  }

  /** Runs the handler [event] names, if the content declares one; false when it does not. */
  fun dispatch(event: RcStreamEvent): Boolean {
    if (event !is RcStreamEvent.HostNamedAction) return false
    val handler = handlers[event.name] ?: return false
    handler()
    return true
  }
}
