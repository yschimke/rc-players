package ee.schimke.composeai.rcreactive.creation

import ee.schimke.composeai.rccreation.bridge.RcFlattenedDocument
import ee.schimke.composeai.rccreation.bridge.RcStreamFlattener
import ee.schimke.composeai.rccreation.compose.action.RemoteAction
import ee.schimke.composeai.rccreation.compose.layout.remoteExtensionAction
import ee.schimke.composeai.rccreation.compose.state.RemoteBoolean
import ee.schimke.composeai.rccreation.compose.state.RemoteFloat
import ee.schimke.composeai.rccreation.compose.state.RemoteInt
import ee.schimke.composeai.rccreation.compose.state.RemoteString
import ee.schimke.composeai.rccreation.compose.state.RemoteValue
import ee.schimke.composeai.rcdata.RcDataHostAction
import ee.schimke.composeai.rcdata.RcDataType
import ee.schimke.composeai.rcdata.creation.RemoteData
import ee.schimke.composeai.rcplayer.protocol.RcDocument
import ee.schimke.composeai.rcplayer.protocol.RcOperation
import ee.schimke.composeai.rcreactive.RcOptimisticUpdate
import kotlin.jvm.JvmName
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Calls the host's action [name] with [data], as `hostAction` does, and shows what [changes] sets
 * at once. It stays until the data has the action's outcome, whatever else comes meanwhile; if the
 * host refuses the action (`RcMutationRefused`), or fails, all of it is undone.
 *
 * ```
 * val RemoteData<Talk>.votes by Talk::votes
 * val RemoteData<Talk>.voted by Talk::voted
 *
 * RemoteModifier.clickable(
 *   optimisticUpdate("vote", talk) {
 *     talk.votes set talk.votes.value + 1.ri
 *     talk.voted set true.rb
 *   },
 * )
 * ```
 *
 * What it sets has to be in the source [data] is in, as the outcome of an action is. A player
 * without `RcReactiveData` shows nothing until the outcome.
 */
public fun optimisticUpdate(
  name: String,
  data: RemoteData<*>,
  changes: OptimisticChanges.() -> Unit,
): RemoteAction {
  val made = OptimisticChanges().apply(changes).made.toList()
  return remoteExtensionAction {
    RcOptimisticUpdate(
      name,
      id(data.partId),
      made.map { RcOptimisticUpdate.Change(id(it.data.partId), it.type, id(it.value)) },
    )
  }
}

/** What an [optimisticUpdate] shows meanwhile. The values are those of when it runs. */
public class OptimisticChanges internal constructor() {
  internal class Change(val data: RemoteData<*>, val type: RcDataType, val value: RemoteValue<*>)

  internal val made = ArrayList<Change>()

  @JvmName("setText")
  public infix fun RemoteData<String>.set(value: RemoteString) {
    made += Change(this, RcDataType.Text, value)
  }

  @JvmName("setInt")
  public infix fun RemoteData<Int>.set(value: RemoteInt) {
    made += Change(this, RcDataType.Integer, value)
  }

  @JvmName("setBoolean")
  public infix fun RemoteData<Boolean>.set(value: RemoteBoolean) {
    made += Change(this, RcDataType.Boolean, value)
  }

  @JvmName("setFloat")
  public infix fun RemoteData<Float>.set(value: RemoteFloat) {
    made += Change(this, RcDataType.Float, value)
  }

  @JvmName("setDouble")
  public infix fun RemoteData<Double>.set(value: RemoteFloat) {
    made += Change(this, RcDataType.Float, value)
  }
}

/** Makes each optimistic update the host action it is, for a player that can't undo one. */
internal class OptimisticUpdateFlattener : RcStreamFlattener {
  override val changes: Flow<*> = flowOf(Unit)

  /** The last version's, so an equal one is the same instance in the next. */
  private var made = emptyMap<RcOperation, RcOperation>()

  override fun flatten(document: RcDocument, moved: ((Int) -> Int)?): RcFlattenedDocument {
    val now = HashMap<RcOperation, RcOperation>()
    val operations =
      document.operations.map { operation ->
        if (operation !is RcOptimisticUpdate) operation
        else
          now.getOrPut(operation) {
            made[operation] ?: RcDataHostAction(operation.name, operation.refId)
          }
      }
    made = now
    return RcFlattenedDocument(
      if (now.isEmpty()) document else RcDocument(document.header, operations),
      emptyMap(),
    )
  }
}
