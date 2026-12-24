package ee.schimke.composeai.rccreation.bridge

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * What remote content declares through an [RcHostBridge], by name, for exactly as long as the
 * declaring call is in the composition: a declaration registers when it enters and is removed when
 * it leaves, so content that stops declaring a name (an editor deleting a node, say) leaves nothing
 * behind to be read or to catch an action. Of two calls that declare one name (a list's rows, say),
 * the latest wins, and when it leaves the one before it does again.
 *
 * Declare on the composition's thread. What is declared is snapshot state, so any thread may read
 * it, and a `snapshotFlow` over it follows the content.
 *
 * @param gate holds changes back from readers; share one between kinds that change together.
 */
@ExperimentalRcCreationApi
public class RcDeclarations<T : Any>(private val gate: RcDeclarationGate = RcDeclarationGate()) {
  // Only the composition's thread uses this; readers see [current].
  private val byName = HashMap<String, List<T>>()

  /** The latest declaration of each name, as of the last change the gate let through. */
  public var current: Map<String, T> by mutableStateOf(emptyMap())
    private set

  init {
    gate.add(this)
  }

  /** Declares [item] as [name] while this call is in the composition. */
  @Composable
  public fun Declare(name: String, item: T) {
    DisposableEffect(this, name, item) {
      change { byName[name] = byName[name].orEmpty() + item }
      onDispose {
        change {
          val rest = byName[name].orEmpty() - item
          if (rest.isEmpty()) byName.remove(name) else byName[name] = rest
        }
      }
    }
  }

  private inline fun change(block: () -> Unit) {
    if (gate.frozen) return
    block()
    if (!gate.held) publish()
  }

  internal fun publish() {
    current = byName.mapValues { it.value.last() }
  }
}

/**
 * Decides when what content declares reaches readers of [RcDeclarations]: at once, unless held.
 *
 * A host that keeps the last good document on screen after a render fails keeps the declarations
 * that document was rendered with too. Use it on the composition's thread.
 */
@ExperimentalRcCreationApi
public class RcDeclarationGate {
  private val kinds = ArrayList<RcDeclarations<*>>()

  internal var held = false
    private set

  internal var frozen = false
    private set

  internal fun add(kind: RcDeclarations<*>) {
    kinds += kind
  }

  /** Holds changes back until [release]. */
  public fun hold() {
    held = true
  }

  /** Lets every change through, those held back included. */
  public fun release() {
    held = false
    kinds.forEach { it.publish() }
  }

  /** Keeps every declaration as it is for good, through the composition's disposal. */
  public fun freeze() {
    frozen = true
  }
}
