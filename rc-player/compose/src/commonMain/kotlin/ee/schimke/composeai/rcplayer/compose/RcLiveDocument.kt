package ee.schimke.composeai.rcplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import ee.schimke.composeai.rcplayer.editstream.RcEdits
import ee.schimke.composeai.rcplayer.editstream.RcIdRemap
import ee.schimke.composeai.rcplayer.editstream.RcWireIndex
import ee.schimke.composeai.rcplayer.editstream.applyEdits
import ee.schimke.composeai.rcplayer.protocol.RcBooleanConstant
import ee.schimke.composeai.rcplayer.protocol.RcColorConstant
import ee.schimke.composeai.rcplayer.protocol.RcFloatConstant
import ee.schimke.composeai.rcplayer.protocol.RcIntegerConstant
import ee.schimke.composeai.rcplayer.protocol.RcLongConstant
import ee.schimke.composeai.rcplayer.protocol.RcOperation
import ee.schimke.composeai.rcplayer.protocol.RcSystemVariables
import ee.schimke.composeai.rcplayer.protocol.RcTextData
import ee.schimke.composeai.rcplayer.runtime.RcNamedValue
import ee.schimke.composeai.rcplayer.runtime.RcPlayerEvent
import ee.schimke.composeai.rcplayer.runtime.RcPlayerState
import kotlin.reflect.KClass

/**
 * A document that changes: the first version's bytes, then edit lists (`rc-player-edit-stream`'s
 * encoding, which `rc-player-edit`'s `RcEditEncoder` writes) that each turn the current version
 * into the next. Hand it to [RcComposePlayer] and call [applyEdits] as edits arrive.
 *
 * An update costs what changed, not the document. The edits are replayed onto the bytes already
 * held ([RcWireIndex.applyEdits]): only the operations they insert or patch are decoded, and every
 * other operation is the same decoded instance as before. The next [RcPreparedDocument] takes over
 * the previous one's decoded inline images and fonts wherever the bytes are unchanged, and the
 * player keeps its loaded URL images by URL rather than by id, so an image whose id a renumbering
 * moved is neither fetched again nor swapped for another for a frame. See
 * docs/design/RC_EDIT_STREAM.md.
 *
 * [applyEdits] and [replace] may be called from any thread; the player picks up the new version in
 * its next composition.
 */
@Stable
@ExperimentalRcPlayerApi
public class RcLiveDocument internal constructor(private var index: RcWireIndex) {
  public constructor(bytes: ByteArray) : this(RcWireIndex.of(bytes))

  /**
   * The structure the player shows: the current version, or the last version before a run of
   * versions that changed only values ([values]).
   */
  internal var shown: RcPreparedDocument by
    mutableStateOf(RcPreparedDocument(index.document(), previous = null))
    private set

  /**
   * The value declarations the versions since [shown] changed, the latest of each, or null when
   * [shown] is the current version. The player writes them into the state it already has
   * ([RcPlayerState.redeclare]), so only what reads them recomposes.
   */
  internal var values: RcValueChanges? by mutableStateOf(null)
    private set

  /** [shown] with [values] applied: built on first read, for a caller that wants the document. */
  private var current: RcPreparedDocument? = null

  /** The current version, prepared. */
  public val prepared: RcPreparedDocument
    get() {
      if (values == null) return shown
      return current ?: RcPreparedDocument(index.document(), previous = shown).also { current = it }
    }

  /** The current version's bytes, exactly as the sender wrote them. */
  public val bytes: ByteArray
    get() = index.bytes

  /** The current version's content hash, as edit lists name the document they make. */
  public val contentHash: Int
    get() = index.contentHash

  /**
   * Turns the current version into the next by [edits]. Throws, leaving the current version as it
   * was, when the edits are not for it (a sender and receiver out of step): send a whole document
   * then.
   */
  public fun applyEdits(edits: ByteArray) {
    val next = index.applyEdits(edits)
    update(next, RcEdits.remapOf(edits))
  }

  /** Replaces the current version by [bytes], still reusing whatever images and fonts it can. */
  public fun replace(bytes: ByteArray) {
    update(RcWireIndex.of(bytes), continues = null)
  }

  /**
   * Shows [next], a version already replayed (a stream's receiver did it). [continues] is how it
   * renumbered the current version's ids, or null when it is not a version of the same stream.
   */
  internal fun show(next: RcWireIndex, continues: RcIdRemap?) {
    update(next, continues)
  }

  /**
   * Each version the edits make continues the one before: the player keeps what the document's
   * actions changed (see [RcPlayerState.carryFrom]). A [replace] starts afresh.
   */
  private fun update(next: RcWireIndex, continues: RcIdRemap?) {
    val document = next.document()
    val changed =
      if (continues?.isIdentity == true) {
        valueOnlyChanges(index, next) { id ->
          id in RcIdRemap.FIRST_ID until RcIdRemap.FIRST_OPERATOR &&
            id !in RcSystemVariables.ALL &&
            id !in shown.namedVariableIds
        }
      } else null
    current = null
    if (changed != null) {
      // Only values: the player keeps its structure and state and takes the new values.
      if (changed.isNotEmpty()) values = (values ?: RcValueChanges(emptyMap())).plus(changed)
      index = next
      return
    }
    val previous = shown
    shown =
      RcPreparedDocument(document, previous = previous).also {
        it.continues = continues
        if (continues != null) {
          it.lineage = previous.lineage
          it.inheritKeys(previous, continues)
          if (continues.isIdentity && previous.stateSeed.continuesInPlace(it.stateSeed)) {
            it.stateBase = previous.stateBase
          }
        }
      }
    values = null
    index = next
  }

  public companion object {
    /** A live document starting from an edit list that is a whole document ([RcEdits.whole]). */
    public fun fromEdits(edits: ByteArray): RcLiveDocument {
      require(RcEdits.isWhole(edits)) { "The first edits of a stream must be a whole document" }
      return RcLiveDocument(edits.copyOfRange(1, edits.size))
    }
  }
}

/**
 * Plays a [document] that changes by edits: each version is played as [RcComposePlayer] plays a
 * prepared document, with what the versions share carried from one to the next (see
 * [RcLiveDocument]).
 */
@Composable
@ExperimentalRcPlayerApi
public fun RcComposePlayer(
  document: RcLiveDocument,
  modifier: Modifier = Modifier,
  theme: RcPlayerTheme = RcPlayerTheme.System,
  namedValues: SnapshotStateMap<String, RcNamedValue> = rememberRcNamedValues(),
  onEvent: (RcPlayerEvent) -> Unit = {},
  typefaces: RcTypefaceLoader = RcTypefaceLoader.Default,
  systemColors: (name: String) -> Color? = rememberRcPlatformSystemColors(),
  customComponents: RcCustomComponentRegistry = RcCustomComponentRegistry.Empty,
) {
  RcComposePlayerResolved(
    document.shown,
    modifier,
    theme.resolve(),
    namedValues,
    onEvent,
    typefaces,
    systemColors,
    customComponents,
    valueChanges = document.values,
  )
}

/** Value declarations a run of versions changed, the latest of each by its id and kind. */
internal class RcValueChanges(val declarations: Map<Pair<KClass<*>, Int>, RcOperation>) {
  fun plus(more: List<RcOperation>): RcValueChanges =
    RcValueChanges(declarations + more.associateBy { it::class to valueId(it)!! })
}

/**
 * The value declarations [next] changes, when they are all it changes: the same operations in the
 * same order, each differing one a value declaration ([valueId]) of the same id and kind. Null when
 * anything else changed, or a changed id is one [redeclarable] refuses.
 */
internal fun valueOnlyChanges(
  previous: RcWireIndex,
  next: RcWireIndex,
  redeclarable: (id: Int) -> Boolean,
): List<RcOperation>? {
  if (previous.operationCount != next.operationCount) return null
  val changed = ArrayList<RcOperation>()
  for (i in 0 until next.operationCount) {
    if (sameBytes(previous, next, i)) continue
    if (i == 0) return null
    val before = previous.operation(i)
    val after = next.operation(i)
    val id = valueId(after) ?: return null
    if (before::class != after::class || valueId(before) != id || !redeclarable(id)) return null
    changed += after
  }
  return changed
}

private fun sameBytes(a: RcWireIndex, b: RcWireIndex, i: Int): Boolean {
  val from = a.start(i)
  val length = a.end(i) - from
  if (b.end(i) - b.start(i) != length) return false
  val to = b.start(i)
  for (k in 0 until length) if (a.bytes[from + k] != b.bytes[to + k]) return false
  return true
}

/** The id a value declaration declares, or null for any other operation. */
internal fun valueId(operation: RcOperation): Int? =
  when (operation) {
    is RcFloatConstant -> operation.id
    is RcIntegerConstant -> operation.id
    is RcColorConstant -> operation.id
    is RcTextData -> operation.id
    is RcBooleanConstant -> operation.id
    is RcLongConstant -> operation.id
    else -> null
  }
