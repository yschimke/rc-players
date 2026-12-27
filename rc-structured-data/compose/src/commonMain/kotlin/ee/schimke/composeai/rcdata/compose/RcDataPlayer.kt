package ee.schimke.composeai.rcdata.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import ee.schimke.composeai.rcdata.ExperimentalRcStructuredData
import ee.schimke.composeai.rcdata.RcDataEvent
import ee.schimke.composeai.rcdata.RcDataException
import ee.schimke.composeai.rcdata.RcDataExpansion
import ee.schimke.composeai.rcdata.RcDataFormat
import ee.schimke.composeai.rcdata.RcDataHostAction
import ee.schimke.composeai.rcdata.RcDataNode
import ee.schimke.composeai.rcdata.RcDataParts
import ee.schimke.composeai.rcdata.RcDataScalar
import ee.schimke.composeai.rcdata.RcDataSource
import ee.schimke.composeai.rcdata.RcDataType
import ee.schimke.composeai.rcdata.RcDataValue
import ee.schimke.composeai.rcdata.RcDataWrite
import ee.schimke.composeai.rcdata.RcJson
import ee.schimke.composeai.rcdata.RcProtobuf
import ee.schimke.composeai.rcdata.RcStructuredData
import ee.schimke.composeai.rcdata.RcXml
import ee.schimke.composeai.rcdata.readOr
import ee.schimke.composeai.rcdata.set
import ee.schimke.composeai.rcplayer.compose.LocalRcPlayerExtensions
import ee.schimke.composeai.rcplayer.compose.RcComposePlayer
import ee.schimke.composeai.rcplayer.compose.RcExtensionSession
import ee.schimke.composeai.rcplayer.compose.RcPlayerExtension
import ee.schimke.composeai.rcplayer.compose.RcPlayerExtensions
import ee.schimke.composeai.rcplayer.compose.RcPlayerTheme
import ee.schimke.composeai.rcplayer.protocol.RcDocument
import ee.schimke.composeai.rcplayer.protocol.RcDocumentCodec
import ee.schimke.composeai.rcplayer.protocol.RcExtensionOperation
import ee.schimke.composeai.rcplayer.protocol.RcWireExtension
import ee.schimke.composeai.rcplayer.protocol.RcWireExtensions
import ee.schimke.composeai.rcplayer.runtime.RcExtensionExpansion
import ee.schimke.composeai.rcplayer.runtime.RcExtensionValues
import ee.schimke.composeai.rcplayer.runtime.RcPlayerEvent
import ee.schimke.composeai.rcplayer.runtime.RcPlayerState

/**
 * A document that uses `RcStructuredData`'s operations, and the data it shows. Hand it to
 * [RcDataPlayer] and call [update] with each new value: everything the document reads from it
 * changes, and what it does not keeps its state.
 */
@Stable
@ExperimentalRcStructuredData
public class RcDataDocument(
  bytes: ByteArray,
  data: Map<String, ByteArray> = emptyMap(),
  formats: List<RcDataFormat> = Formats,
) {
  internal val document: RcDocument =
    RcDocumentCodec.decode(bytes, RcWireExtensions(RcStructuredData))

  private class Source(val format: RcDataFormat, initial: RcDataNode?) {
    var data by mutableStateOf(initial)
  }

  private val sources: Map<String, Source> = buildMap {
    for (source in document.operations) {
      if (source !is RcDataSource) continue
      val held = this[source.name]
      if (held != null) {
        if (held.format.id == source.format) continue
        throw RcDataException("The source \"${source.name}\" is declared in two formats")
      }
      val format =
        formats.firstOrNull { it.id == source.format }
          ?: throw RcDataException("No format \"${source.format}\" for \"${source.name}\"")
      put(
        source.name,
        Source(format, source.initial.takeIf { it.isNotEmpty() }?.let(format::parse)),
      )
    }
  }

  init {
    data.forEach { (source, value) -> update(source, value) }
  }

  /** The sources the document reads: each one's name and its format's id. */
  public val sourceFormats: Map<String, String>
    get() = sources.mapValues { it.value.format.id }

  /**
   * The current value of [source], with the document's own writes; null while it has none, and for
   * a source the document does not read. Compose observes it.
   */
  public fun data(source: String): RcDataNode? = sources[source]?.data

  /**
   * Replaces the value of [source] by [bytes], in the format the document declares for it. One the
   * document does not read is ignored, as the player ignores a named value it does not declare.
   */
  public fun update(source: String, bytes: ByteArray) {
    val held = sources[source] ?: return
    held.data = held.format.parse(bytes)
  }

  /** Replaces the value of [source] by [data], which may be a host's own kind of [RcDataNode]. */
  public fun update(source: String, data: RcDataNode?) {
    sources[source]?.data = data
  }

  public companion object {
    /** The formats a document's sources may be in unless it is given others. */
    public val Formats: List<RcDataFormat> = listOf(RcJson, RcProtobuf, RcXml)
  }
}

/**
 * The player's half of structured data, over the host's [data]: installed in
 * [LocalRcPlayerExtensions] it makes any player of the document follow it, as [RcDataPlayer] does.
 * [onEvent] hears what the document did with the data.
 */
@ExperimentalRcStructuredData
public class RcDataExtension(
  private val data: RcDataDocument,
  private val onEvent: (RcDataEvent) -> Unit = {},
) : RcPlayerExtension {
  override val wire: RcWireExtension
    get() = RcStructuredData

  override fun createExpansion(): RcExtensionExpansion = RcDataExpansion(data::data)

  override fun createSession(document: RcDocument, state: RcPlayerState): RcExtensionSession =
    RcDataSession(document, data, onEvent)
}

private class RcDataSession(
  document: RcDocument,
  private val data: RcDataDocument,
  private val onEvent: (RcDataEvent) -> Unit,
) : RcExtensionSession {
  private val parts = RcDataParts().also { document.operations.forEach(it::add) }

  override fun evaluate(operation: RcExtensionOperation, values: RcExtensionValues) {
    if (operation !is RcDataValue) return
    val part = parts[operation.refId]
    val value = part?.node(data.data(part.source)).readOr(operation.fallback, operation.type)
    when (operation.type) {
      RcDataType.Text ->
        values.setText(operation.id, (value as? RcDataScalar.Text)?.value.orEmpty())
      RcDataType.Float -> values.setFloat(operation.id, (value as? RcDataScalar.Float)?.value ?: 0f)
      else ->
        values.setInteger(
          operation.id,
          when (value) {
            is RcDataScalar.Integer -> value.value
            is RcDataScalar.Boolean -> if (value.value) 1 else 0
            else -> 0
          },
        )
    }
  }

  override fun perform(operation: RcExtensionOperation, values: RcExtensionValues) {
    when (operation) {
      is RcDataWrite -> {
        val part = parts[operation.refId] ?: return
        val state = values.state
        val id = operation.valueId
        val value =
          when (operation.type) {
            RcDataType.Text -> RcDataScalar.Text(state.text(id).orEmpty())
            RcDataType.Float -> RcDataScalar.Float(state.float(id) ?: 0f)
            RcDataType.Boolean -> RcDataScalar.Boolean((state.integer(id) ?: 0) != 0)
            else -> RcDataScalar.Integer(state.integer(id) ?: 0)
          }
        // Null where the element it is in has gone.
        val next = data.data(part.source)?.set(part.path, value) ?: return
        data.update(part.source, next)
        onEvent(RcDataEvent.Write(part.source, part.path, value, next))
      }
      is RcDataHostAction -> {
        val part = parts[operation.refId] ?: return
        val held = part.node(data.data(part.source))
        onEvent(RcDataEvent.Action(operation.name, part.source, part.path, held))
      }
      else -> Unit
    }
  }
}

/**
 * Plays [document]: [RcComposePlayer] with an [RcDataExtension] installed beside whatever
 * [LocalRcPlayerExtensions] has. This is the opt-in.
 *
 * [onDataEvent] hears what the document did with its data: a value it wrote, which is already in
 * [RcDataDocument.data], or a part of the data it called the host with. [onEvent] hears every other
 * event.
 */
@Composable
@ExperimentalRcStructuredData
public fun RcDataPlayer(
  document: RcDataDocument,
  modifier: Modifier = Modifier,
  theme: RcPlayerTheme = RcPlayerTheme.System,
  onEvent: (RcPlayerEvent) -> Unit = {},
  onDataEvent: (RcDataEvent) -> Unit = {},
) {
  val latestOnDataEvent by rememberUpdatedState(onDataEvent)
  val installed = LocalRcPlayerExtensions.current
  val extensions =
    remember(document, installed) {
      RcPlayerExtensions(
        // Not the one of a player this document is embedded in, which has other data.
        installed.extensions.filter { it.wire !== RcStructuredData } +
          RcDataExtension(document) { latestOnDataEvent(it) },
      )
    }
  CompositionLocalProvider(LocalRcPlayerExtensions provides extensions) {
    RcComposePlayer(document.document, modifier, theme, onEvent = onEvent)
  }
}
