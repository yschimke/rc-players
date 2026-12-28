package ee.schimke.composeai.rcreactive.creation

import ee.schimke.composeai.rccreation.bridge.RcFlattenedDocument
import ee.schimke.composeai.rccreation.bridge.RcStreamFlattener
import ee.schimke.composeai.rccreation.compose.action.RemoteAction
import ee.schimke.composeai.rccreation.compose.layout.remoteExtensionAction
import ee.schimke.composeai.rcdata.RcDataHostAction
import ee.schimke.composeai.rcdata.creation.RemoteData
import ee.schimke.composeai.rcdata.creation.recordChanges
import ee.schimke.composeai.rcplayer.protocol.RcDocument
import ee.schimke.composeai.rcplayer.protocol.RcOperation
import ee.schimke.composeai.rcreactive.RcOptimisticUpdate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Calls the host's action [name] with [data], as `hostAction` does, and shows what [changes]
 * assigns at once. It stays until the data has the action's outcome, whatever else comes meanwhile;
 * if the host refuses the action (`RcMutationRefused`), or fails, all of it is undone.
 *
 * ```
 * var RemoteData<Talk>.votes by Talk::votes
 * var RemoteData<Talk>.voted by Talk::voted
 *
 * RemoteModifier.clickable(
 *   optimisticUpdate("vote", talk) {
 *     talk.votes = talk.votes + 1.ri
 *     talk.voted = true.rb
 *   },
 * )
 * ```
 *
 * Without a name for it, a part is `talk[Talk::votes] = …`. What it assigns has to be in the source
 * [data] is in, as the outcome of an action is. A player without `RcReactiveData` shows nothing
 * until the outcome.
 */
public fun optimisticUpdate(
  name: String,
  data: RemoteData<*>,
  changes: () -> Unit,
): RemoteAction {
  val made = data.recordChanges(changes)
  return remoteExtensionAction {
    RcOptimisticUpdate(
      name,
      id(data.partId),
      made.map { RcOptimisticUpdate.Change(id(it.data.partId), it.type, id(it.value)) },
    )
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
