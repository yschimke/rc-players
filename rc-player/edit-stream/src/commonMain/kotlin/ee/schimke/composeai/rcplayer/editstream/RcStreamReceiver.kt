package ee.schimke.composeai.rcplayer.editstream

import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Ack
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Document
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Downstream
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Edits
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.End
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Hello
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Resync
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Start
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Upstream
import ee.schimke.composeai.rcplayer.protocol.RcWireLimits

/**
 * A player's end of a stream (docs/design/RC_STREAM.md): it holds one version, applies what the
 * creator sends when it can, and otherwise says what it holds so the creator can send what fits.
 *
 * [receive] returns the new version, if the message made one, and what to send back. The player
 * shows the version, then sends [ack] for it. A player that lost its version (evicted, restarted)
 * calls [forget] and sends what it returns.
 *
 * Not thread-safe: one receiver per stream, driven by one consumer.
 */
public class RcStreamReceiver(
  /**
   * What this player can apply: [RcStreamMessage.FEATURE_REMAP] and
   * [RcStreamMessage.FEATURE_CHANGESET]. Which of them the creator uses is its own choice.
   */
  public val features: Int = RcStreamMessage.FEATURE_REMAP or RcStreamMessage.FEATURE_CHANGESET,
  private val limits: RcWireLimits = RcWireLimits(),
) {
  /** What one message did. */
  public class Update
  internal constructor(
    /** The version the message made, or null when it made none. */
    public val version: RcWireIndex?,
    /** The message's sequence number, for [ack]; 0 when it made no version. */
    public val seq: Long,
    /** What to send the creator now. */
    public val upstream: List<Upstream>,
    /** True when the creator ended the stream. */
    public val ended: Boolean = false,
    /**
     * How [version] continues the version before it in the same stream: the edits' id moves, or
     * [RcIdRemap.Identity] for a whole document resent. Null when it continues nothing (the
     * stream's first version), so a player starts its runtime state afresh rather than carrying it.
     */
    public val remap: RcIdRemap? = null,
    /**
     * For a version a changeset made: the keys of the groups it changed ([RcSlotTable.apply]),
     * innermost first. Every other group is as it was. Null when the version came another way
     * (whole, or byte edits), which says nothing about what changed.
     */
    public val changes: RcChangesetResult? = null,
  )

  /** The version this player holds, or null. */
  public var current: RcWireIndex? = null
    private set

  /** The stream [current] came from, or 0. */
  public var stream: Long = 0L
    private set

  private var oneWay = false

  /** [current] as a slot table, kept while changesets arrive; null until one does. */
  private var table: RcSlotTable? = null
  private var lastSeq = 0L
  /** The `held` of the last [Resync] sent: further misses send no more until something lands. */
  private var resyncSentFor: Long? = null

  /** Applies [message]. Never throws for a bad message: it is answered with a [Resync]. */
  public fun receive(message: Downstream): Update =
    when (message) {
      is Start -> start(message)
      is Document -> document(message)
      is Edits -> edits(message)
      is End -> Update(null, 0, emptyList(), ended = true)
    }

  /** The [Ack] for [update]'s version, to send once it is on screen; null if it made none. */
  public fun ack(update: Update): Ack? =
    update.version?.let { if (oneWay) null else Ack(update.seq, it.contentHash64) }

  /** Drops the version held, and returns what to tell the creator so it sends a whole one. */
  public fun forget(): List<Upstream> {
    current = null
    table = null
    return resync(RcStreamMessage.RESYNC_LOST_STATE)
  }

  private fun start(message: Start): Update {
    if (message.stream != stream) {
      // Another stream: what this player holds is not a version of it. Keep showing it until the
      // new stream's first document arrives, but name nothing.
      stream = message.stream
      heldFromStream = false
    }
    // Each connection's sender numbers its messages from 1.
    lastSeq = 0
    oneWay = message.oneWay
    resyncSentFor = null
    val held = if (heldFromStream) current?.contentHash64 ?: 0L else 0L
    return Update(null, 0, if (oneWay) emptyList() else listOf(Hello(stream, held, features)))
  }

  /** Whether [current] is a version of [stream] rather than of an earlier one. */
  private var heldFromStream = false

  private fun document(message: Document): Update {
    if (message.seq <= lastSeq) return Update(null, 0, emptyList())
    val next =
      try {
        RcWireIndex.of(message.bytes, limits).also { it.document() }
      } catch (e: RuntimeException) {
        return Update(null, 0, resync(RcStreamMessage.RESYNC_DOCUMENT_REJECTED))
      }
    if (next.contentHash64 != message.to) {
      return Update(null, 0, resync(RcStreamMessage.RESYNC_DOCUMENT_REJECTED))
    }
    return landed(next, message.seq, if (continues()) RcIdRemap.Identity else null)
  }

  /** Whether the version held is one of this stream's, so the next one continues it. */
  private fun continues(): Boolean = heldFromStream && current != null

  private fun edits(message: Edits): Update {
    if (message.seq <= lastSeq) return Update(null, 0, emptyList())
    val base = current?.takeIf { heldFromStream && it.contentHash64 == message.from }
    if (base == null) {
      lastSeq = message.seq
      return Update(null, 0, resync(RcStreamMessage.RESYNC_UNKNOWN_FROM))
    }
    if (RcChangeset.isChangeset(message.edits)) return changeset(message, base)
    val next =
      try {
        // Decoded here, where a failure is answered, rather than where the player shows it. The
        // index keeps what it decoded, so the player decodes nothing twice.
        base
          .applyEdits(message.edits)
          .takeIf { it.contentHash64 == message.to }
          ?.also {
            it.document()
          }
      } catch (e: RuntimeException) {
        // A malformed list throws whatever the reader hit first; any of it means "not `to`".
        null
      }
    if (next == null) {
      lastSeq = message.seq
      return Update(null, 0, resync(RcStreamMessage.RESYNC_REPLAY_FAILED))
    }
    return landed(next, message.seq, RcEdits.remapOf(message.edits))
  }

  /** [message]'s changeset, applied to the table [base] is held as. */
  private fun changeset(message: Edits, base: RcWireIndex): Update {
    val held = table ?: RcSlotTable.of(base)
    val applied =
      try {
        val changes = held.apply(message.edits)
        // Only what the changeset wrote is decoded: every other operation is [base]'s instance.
        val next = held.index().also { it.document() }
        if (next.contentHash64 == message.to) next to changes else null
      } catch (e: RuntimeException) {
        null
      }
    if (applied == null) {
      // Part applied, perhaps: the table is no longer [base].
      table = null
      lastSeq = message.seq
      return Update(null, 0, resync(RcStreamMessage.RESYNC_REPLAY_FAILED))
    }
    val update = landed(applied.first, message.seq, RcChangeset.remapOf(message.edits))
    table = held
    return Update(
      update.version,
      update.seq,
      update.upstream,
      remap = update.remap,
      changes = applied.second,
    )
  }

  private fun landed(next: RcWireIndex, seq: Long, remap: RcIdRemap?): Update {
    table = null
    current = next
    heldFromStream = true
    lastSeq = seq
    resyncSentFor = null
    return Update(next, seq, emptyList(), remap = remap)
  }

  private fun resync(reason: Int): List<Upstream> {
    if (oneWay) return emptyList()
    val held = current?.takeIf { heldFromStream }?.contentHash64 ?: 0L
    // One resync per miss: the creator answers it once, and the messages it already sent behind
    // the miss would each ask again.
    if (resyncSentFor == held && reason != RcStreamMessage.RESYNC_LOST_STATE) return emptyList()
    resyncSentFor = held
    return listOf(Resync(held, reason))
  }
}
