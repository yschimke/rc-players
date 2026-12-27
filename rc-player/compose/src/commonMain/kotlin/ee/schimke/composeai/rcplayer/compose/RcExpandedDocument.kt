package ee.schimke.composeai.rcplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import ee.schimke.composeai.rcplayer.editstream.RcChangeset
import ee.schimke.composeai.rcplayer.editstream.RcWireIndex
import ee.schimke.composeai.rcplayer.protocol.RcDocument
import ee.schimke.composeai.rcplayer.protocol.RcDocumentCodec
import ee.schimke.composeai.rcplayer.protocol.RcExtensionOperation
import ee.schimke.composeai.rcplayer.protocol.RcOperation
import ee.schimke.composeai.rcplayer.runtime.RcDocumentExpander

/**
 * [document] with the installed extensions' containers expanded by what the host now holds
 * ([RcPlayerExtension.createExpansion]), as the version after the one last returned; null when it
 * has none, and is played as it is. Documents of one [lineage] continue each other.
 */
@Composable
internal fun rememberRcExpanded(
  document: () -> RcDocument,
  lineage: RcLineage,
): RcDocumentVersion? {
  val extensions = LocalRcPlayerExtensions.current
  if (extensions.extensions.isEmpty()) return null
  val expanded = remember(extensions) { RcExpandedDocument(extensions) }
  return expanded.show(document(), lineage)
}

private class RcExpandedDocument(private val extensions: RcPlayerExtensions) {
  private var source: RcDocument? = null
  private var lineage: RcLineage? = null
  private var expander: RcDocumentExpander? = null
  private var operations: List<RcOperation> = emptyList()
  private var version: RcDocumentVersion? = null

  fun show(document: RcDocument, lineage: RcLineage): RcDocumentVersion? {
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
    val sameSource = document === source
    if (!sameSource || expander == null) expander = RcDocumentExpander(document)
    val next = expander!!.expand(expansions)
    val shown = version
    if (shown != null && sameSource && next.operations == operations) return shown
    val index = RcWireIndex.of(RcDocumentCodec.encode(next), extensions.wire)
    version =
      when {
        shown == null -> RcDocumentVersion(index)
        lineage !== this.lineage -> shown.next(index, continues = null)
        else -> {
          // One document's expander keeps every id's meaning. Another version's gives out its own.
          val changeset = RcChangeset.derive(shown.index, index, remap = !sameSource)
          shown.next(index, RcChangeset.remapOf(changeset))
        }
      }
    source = document
    this.lineage = lineage
    operations = next.operations
    return version
  }
}
