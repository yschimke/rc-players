package ee.schimke.composeai.rcplayer.editstream

import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Ack
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Document
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Downstream
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Edits
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Hello
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Resync
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Start
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Upstream
import kotlin.random.Random

/** How a creator's end of a stream behaves; see docs/design/RC_STREAM.md. */
public data class RcStreamOptions(
  /** How many recent versions a creator keeps, to send edits from whichever one a player holds. */
  val ringSize: Int = 4,
  /** Unacknowledged messages a player may have before the creator waits and coalesces. */
  val maxInFlight: Int = 2,
  /** One-way streams: a whole document at least this often, in versions. */
  val keyframeEvery: Int = 30,
  /** How many derived edit lists to keep, by (from, to), for players on the same version. */
  val editCacheSize: Int = 16,
  /** [editsTo]'s give-up point for one derivation. */
  val maxEditDistance: Int = 2_000,
  /**
   * How versions after the first are encoded: a creator's deliberate choice, never switched per
   * version. [RcStreamEncoding.CHANGESETS] suits a layout document whose components and values keep
   * keyed ids (`rcDocumentStream`'s); a player that cannot apply them gets byte edits.
   */
  val encoding: RcStreamEncoding = RcStreamEncoding.EDITS,
)

/** How a stream encodes a version against the one a player holds (docs/design/RC_CHANGESETS.md). */
public enum class RcStreamEncoding {
  /** Byte edits ([RcEdits]): a flat diff of operations; any document. */
  EDITS,

  /** Changesets ([RcChangeset]): keyed group edits, naming the groups they change. */
  CHANGESETS,
}

/**
 * The creator's end of a stream, shared by every player of it: the newest version, the last few
 * before it (by [RcWireIndex.contentHash64]) and the edit lists already derived between them.
 * [publish] each version as it is made, and [connect] one [RcStreamSender] per player.
 *
 * Not thread-safe: a creator drives its source and senders from one thread or under one lock.
 */
public class RcStreamSource(
  public val options: RcStreamOptions = RcStreamOptions(),
  /** This stream's id; random, so a restarted creator is a new stream. */
  public val stream: Long = Random.nextLong().let { if (it == 0L) 1L else it },
) {
  private val ring = LinkedHashMap<Long, RcWireIndex>()
  private val editCache = LinkedHashMap<EditKey, ByteArray>()
  private val senders = ArrayList<RcStreamSender>()

  /** The newest version, or null before the first [publish]. */
  public var latest: RcWireIndex? = null
    private set

  /**
   * Makes [document] the newest version and returns, per connected sender, what to send it now
   * (nothing for a sender that is waiting on acks; it catches up from its next ack).
   */
  public fun publish(document: ByteArray): Map<RcStreamSender, List<Downstream>> =
    publish(RcWireIndex.of(document))

  /** [publish], for a version already indexed. */
  public fun publish(document: RcWireIndex): Map<RcStreamSender, List<Downstream>> {
    if (latest?.bytes?.contentEquals(document.bytes) == true) return emptyMap()
    latest = document
    val hash = document.contentHash64
    ring.remove(hash)
    ring[hash] = document
    while (ring.size > options.ringSize) ring.remove(ring.keys.first())
    return senders.associateWith { it.onPublished() }
  }

  /**
   * A sender for one more player. Start it with [RcStreamSender.start]. A one-way player sends no
   * [Hello], so [oneWayFeatures] says what it can apply instead.
   */
  public fun connect(
    oneWay: Boolean = false,
    oneWayFeatures: Int = RcStreamMessage.FEATURE_REMAP,
  ): RcStreamSender = RcStreamSender(this, oneWay, oneWayFeatures).also { senders += it }

  internal fun disconnect(sender: RcStreamSender) {
    senders -= sender
  }

  /** The version [hash], if it is still in the ring. */
  public fun version(hash: Long): RcWireIndex? = if (hash == 0L) null else ring[hash]

  /** The edits that make [to] from [from], derived once per pair while the pair is cached. */
  internal fun edits(
    from: RcWireIndex,
    to: RcWireIndex,
    remap: Boolean,
    changeset: Boolean = false,
  ): ByteArray {
    val key = EditKey(from.contentHash64, to.contentHash64, remap, changeset)
    editCache[key]?.let {
      editCache.remove(key)
      editCache[key] = it
      return it
    }
    val edits =
      if (changeset)
        RcChangeset.derive(from, to, remap).takeIf { it.size <= to.bytes.size }
          ?: RcEdits.whole(to.bytes)
      else from.editsTo(to, options.maxEditDistance, remap)
    editCache[key] = edits
    while (editCache.size > options.editCacheSize) editCache.remove(editCache.keys.first())
    return edits
  }

  private data class EditKey(
    val from: Long,
    val to: Long,
    val remap: Boolean,
    val changeset: Boolean,
  )
}

/**
 * The creator's end of a stream for one player: what to send it, given what it said. Every method
 * returns the messages to send now, in order. [onUpstream] takes [Hello], [Ack] and [Resync];
 * `Display` and `Event` are for the creator itself and change nothing here.
 */
public class RcStreamSender
internal constructor(
  private val source: RcStreamSource,
  /** No upstream will be read: keyframes instead of resyncs, and no waiting on acks. */
  public val oneWay: Boolean,
  oneWayFeatures: Int,
) {
  private var started = false
  private var greeted = false
  private var features = if (oneWay) oneWayFeatures else 0
  private var seq = 0L
  private var ackedSeq = 0L
  /** The version the player holds, as far as this end knows: what the next edits start from. */
  private var sent: RcWireIndex? = null
  private var sinceKeyframe = 0
  private var editBytesSinceKeyframe = 0L

  /** The messages that open the stream: [Start], and for a one-way stream the newest version. */
  public fun start(): List<Downstream> {
    started = true
    val start = Start(source.stream, oneWay)
    return if (oneWay) listOf(start) + sendLatest() else listOf(start)
  }

  /** What to send after [message] from the player. */
  public fun onUpstream(message: Upstream): List<Downstream> {
    if (!started || oneWay) return emptyList()
    when (message) {
      is Hello -> {
        greeted = true
        features = message.features
        sent = if (message.stream == source.stream) source.version(message.held) else null
        ackedSeq = seq
      }
      is Ack -> if (message.seq > ackedSeq) ackedSeq = minOf(message.seq, seq)
      is Resync -> {
        if (!greeted) return emptyList()
        // A failed replay may mean the version itself is bad on that player: send it whole.
        sent =
          if (message.reason == RcStreamMessage.RESYNC_REPLAY_FAILED) null
          else source.version(message.held)
        ackedSeq = seq
      }
      else -> return emptyList()
    }
    return sendLatest()
  }

  /** Stops sending to this player; the source forgets it. */
  public fun close() {
    source.disconnect(this)
  }

  internal fun onPublished(): List<Downstream> =
    if (!started || (!oneWay && !greeted)) emptyList() else sendLatest()

  private fun sendLatest(): List<Downstream> {
    val next = source.latest ?: return emptyList()
    if (!oneWay && seq - ackedSeq >= source.options.maxInFlight) return emptyList()
    val base = sent
    if (base != null && base.contentHash64 == next.contentHash64) return emptyList()
    val message = message(base, next)
    sent = next
    return listOf(message)
  }

  private fun message(base: RcWireIndex?, next: RcWireIndex): Downstream {
    seq++
    val keyframeDue =
      oneWay &&
        (sinceKeyframe + 1 >= source.options.keyframeEvery ||
          editBytesSinceKeyframe >= next.bytes.size)
    if (base != null && !keyframeDue) {
      val remap = features and RcStreamMessage.FEATURE_REMAP != 0
      val changeset =
        source.options.encoding == RcStreamEncoding.CHANGESETS &&
          features and RcStreamMessage.FEATURE_CHANGESET != 0
      val edits = source.edits(base, next, remap, changeset)
      if (!RcEdits.isWhole(edits)) {
        sinceKeyframe++
        editBytesSinceKeyframe += edits.size
        return Edits(seq, base.contentHash64, next.contentHash64, edits)
      }
    }
    sinceKeyframe = 0
    editBytesSinceKeyframe = 0
    return Document(seq, next.contentHash64, next.bytes)
  }
}
