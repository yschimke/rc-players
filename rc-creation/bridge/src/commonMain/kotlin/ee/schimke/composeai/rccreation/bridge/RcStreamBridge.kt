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
  /**
   * The handlers of the actions the content declares now, by name, each name's most recent
   * declaration last; used on the stream's thread. Two call sites may declare one name (a list's
   * rows, say): the newest runs, and when it leaves the one before it runs again.
   */
  private val handlers = HashMap<String, ArrayList<() -> Unit>>()

  @Composable
  override fun action(name: String, handler: () -> Unit): RemoteAction {
    val current = rememberUpdatedState(handler)
    DisposableEffect(name) {
      val registered = { current.value() }
      val declared = handlers.getOrPut(name) { ArrayList() }
      declared += registered
      onDispose {
        declared.remove(registered)
        if (declared.isEmpty() && handlers[name] === declared) handlers.remove(name)
      }
    }
    return hostAction(name.rs)
  }

  /**
   * Runs the handler [event] names, if the content declares one; false when it does not. What the
   * handler throws is thrown from here: the content failed.
   */
  fun dispatch(event: RcStreamEvent): Boolean {
    if (event !is RcStreamEvent.HostNamedAction) return false
    val handler = handlers[event.name]?.lastOrNull() ?: return false
    handler()
    return true
  }
}
