package ee.schimke.composeai.rcplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import ee.schimke.composeai.rcplayer.editstream.RcChangeset
import ee.schimke.composeai.rcplayer.editstream.RcIdRemap
import ee.schimke.composeai.rcplayer.editstream.RcSlotTable
import ee.schimke.composeai.rcplayer.editstream.RcWireIndex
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
 * A document that changes: the first version's bytes, then changesets (`rc-player-edit-stream`'s
 * [RcChangeset]) that each turn the current version into the next. Hand it to [RcComposePlayer] and
 * call [applyChangeset] as they arrive.
 *
 * An update costs what changed, not the document. A changeset is applied in place to the version
 * held, kept as an [RcSlotTable]: only the operations it inserts or rewrites are decoded, and every
 * other operation is the same decoded instance as before. The next [RcPreparedDocument] takes over
 * the previous one's decoded inline images and fonts wherever the bytes are unchanged, and the
 * player keeps its loaded URL images by URL rather than by id, so an image whose id a renumbering
 * moved is neither fetched again nor swapped for another for a frame. See docs/design/RC_STREAM.md.
 *
 * [applyChangeset] and [replace] may be called from one thread at a time; the player picks up the
 * new version in its next composition.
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

  /** The current version's content hash, as a changeset names the document it makes. */
  public val contentHash: Int
    get() = index.contentHash

  /** The current version as a slot table, kept while changesets arrive. */
  private var table: RcSlotTable? = null

  /**
   * Turns the current version into the next by [changeset]. Throws, leaving the current version as
   * it was, when the changeset is not for it (a sender and receiver out of step): send a whole
   * document then.
   */
  public fun applyChangeset(changeset: ByteArray) {
    val held = table ?: RcSlotTable.of(index)
    val next =
      try {
        held.apply(changeset)
        held.index()
      } catch (e: RuntimeException) {
        // Part applied, perhaps: the table is no longer the current version.
        table = null
        throw e
      }
    update(next, RcChangeset.remapOf(changeset))
    table = held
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
   * Each version a changeset makes continues the one before: the player keeps what the document's
   * actions changed (see [RcPlayerState.carryFrom]). A [replace] starts afresh.
   */
  private fun update(next: RcWireIndex, continues: RcIdRemap?) {
    table = null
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
          // A version that gains or loses its layout tree changes how the player observes
          // values (per value for a tree, whole for a canvas), so it takes a state of its own.
          if (
            continues.isIdentity &&
              (previous.layout != null) == (it.layout != null) &&
              previous.stateSeed.continuesInPlace(it.stateSeed)
          ) {
            it.stateBase = previous.stateBase
          }
        }
      }
    values = null
    index = next
  }
}

/**
 * Plays a [document] that changes by changesets: each version is played as [RcComposePlayer] plays
 * a prepared document, with what the versions share carried from one to the next (see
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
  RcComposePlayer(
    document,
    RcVersionTransition.None,
    modifier,
    theme,
    namedValues,
    onEvent,
    typefaces,
    systemColors,
    customComponents,
  )
}

/**
 * Plays a [document] that changes by changesets, moving between versions that change its structure
 * by [transition]: a cross-fade in which the components both versions have morph from where they
 * were to where they are (see [RcVersionTransition]). A creator that recomposes, say a presentation
 * whose current slide is state, gets each change animated, forwards or back, without writing a
 * transition of its own.
 */
@Composable
@ExperimentalRcPlayerApi
public fun RcComposePlayer(
  document: RcLiveDocument,
  transition: RcVersionTransition,
  modifier: Modifier = Modifier,
  theme: RcPlayerTheme = RcPlayerTheme.System,
  namedValues: SnapshotStateMap<String, RcNamedValue> = rememberRcNamedValues(),
  onEvent: (RcPlayerEvent) -> Unit = {},
  typefaces: RcTypefaceLoader = RcTypefaceLoader.Default,
  systemColors: (name: String) -> Color? = rememberRcPlatformSystemColors(),
  customComponents: RcCustomComponentRegistry = RcCustomComponentRegistry.Empty,
) {
  val shown = document.shown
  RcVersionTransitionHost(shown, transition, modifier) { version, versionModifier ->
    RcComposePlayerResolved(
      version,
      versionModifier,
      theme.resolve(),
      namedValues,
      onEvent,
      typefaces,
      systemColors,
      customComponents,
      // Values changed since [shown] belong to it; a version leaving has none still to take.
      valueChanges = if (version === shown) document.values else null,
    )
  }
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
