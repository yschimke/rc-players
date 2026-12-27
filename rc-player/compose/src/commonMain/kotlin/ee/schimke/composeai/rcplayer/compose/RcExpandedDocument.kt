package ee.schimke.composeai.rcplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import ee.schimke.composeai.rcplayer.editstream.RcIdRemap
import ee.schimke.composeai.rcplayer.editstream.RcWireIndex
import ee.schimke.composeai.rcplayer.protocol.RcDocument
import ee.schimke.composeai.rcplayer.protocol.RcDocumentCodec
import ee.schimke.composeai.rcplayer.protocol.RcExtensionOperation
import ee.schimke.composeai.rcplayer.protocol.RcOperation
import ee.schimke.composeai.rcplayer.protocol.RcWireExtensions
import ee.schimke.composeai.rcplayer.runtime.RcDocumentExpander

/**
 * [document] with the installed extensions' containers expanded by what the host now holds
 * ([RcPlayerExtension.createExpansion]), as the version after the one last returned; null when it
 * has none, and is played as it is. [source] is the version [document] is of, whose renumbering
 * says how it continues the one before.
 */
@Composable
internal fun rememberRcExpanded(
  document: () -> RcDocument,
  source: RcPreparedDocument,
): RcDocumentVersion? {
  val extensions = LocalRcPlayerExtensions.current
  if (extensions.extensions.isEmpty()) return null
  val expanded = remember(extensions) { RcExpandedDocument(extensions) }
  return expanded.show(document(), source)
}

private class RcExpandedDocument(private val extensions: RcPlayerExtensions) {
  private var document: RcDocument? = null
  private var source: RcPreparedDocument? = null
  private var expander: RcDocumentExpander? = null
  private var operations: List<RcOperation> = emptyList()
  private var version: RcDocumentVersion? = null

  fun show(document: RcDocument, source: RcPreparedDocument): RcDocumentVersion? {
    val containers =
      document.operations.mapNotNullTo(LinkedHashSet()) { operation ->
        (operation as? RcExtensionOperation)?.takeIf { it.opensContainer }?.extensionId
      }
    val expansions =
      extensions.extensions
        .filter { it.wire.id in containers }
        .mapNotNull { extension ->
          extension.createExpansion()?.let { extension.wire.id to it }
        }
        .toMap()
    if (expansions.isEmpty()) {
      expander = null
      version = null
      return null
    }
    val before = expander
    // How the ids of the last expansion moved to this one's; null when it doesn't continue it.
    var moved: RcIdRemap? = RcIdRemap.Identity
    val current =
      if (before != null && document === this.document) before
      else {
        val mapId = remapTo(source)
        if (before == null || mapId == null) {
          moved = null
          RcDocumentExpander(document, extensions = extensions.wire)
        } else {
          before.next(document, mapId).also { next ->
            val from = next.movedIds.keys.filter { it in DocumentIds }.sorted().toIntArray()
            moved = RcIdRemap.of(from, IntArray(from.size) { next.movedIds.getValue(from[it]) })
          }
        }
      }
    val next = current.expand(expansions)
    val shown = version
    if (shown == null || current !== before || next.operations != operations) {
      // The document may use an extension that is not installed here.
      val wire = RcWireExtensions.of(next.operations, extensions.wire)
      val index = RcWireIndex.of(RcDocumentCodec.encode(next, wire), wire)
      version = shown?.next(index, moved) ?: RcDocumentVersion(index)
    }
    expander = current
    this.document = document
    this.source = source
    operations = next.operations
    return version
  }

  /** How ids moved from the version last shown to [next]; null when it is not a later one of it. */
  private fun remapTo(next: RcPreparedDocument): ((Int) -> Int)? {
    val last = source ?: return null
    return if (last === next) { id -> id } else next.stateRemapFrom(last.stateBase.stateIdentity)
  }
}

private val DocumentIds = RcIdRemap.FIRST_ID until RcIdRemap.FIRST_OPERATOR
