package ee.schimke.composeai.rcplayer.editstream

import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Ack
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Changeset
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Document
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Downstream
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Hello
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Resync
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Start
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Upstream
import kotlin.random.Random

/** How a creator's end of a stream behaves; see docs/design/RC_STREAM.md. */
public data class RcStreamOptions(
  /**
   * How many recent versions a creator keeps, to send a changeset from whichever one a player
   * holds.
   */
  val ringSize: Int = 4,
  /** Unacknowledged messages a player may have before the creator waits and coalesces. */
  val maxInFlight: Int = 2,
  /** One-way streams: a whole document at least this often, in versions. */
  val keyframeEvery: Int = 30,
  /** How many derived changesets to keep, by (from, to), for players on the same version. */
  val changesetCacheSize: Int = 16,
)

/**
 * The creator's end of a stream, shared by every player of it: the newest version, the last few
 * before it (by [RcWireIndex.contentHash64]) and the changesets already derived between them.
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
  private val cache = LinkedHashMap<ChangesetKey, ByteArray?>()

  /** Per version in the ring, the version before it and what the creator saw change since. */
  private val captured = HashMap<Long, Pair<Long, RcCapturedChanges>>()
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
  public fun publish(document: RcWireIndex): Map<RcStreamSender, List<Downstream>> =
    publish(document, captured = null)

  /**
   * [publish], with what the creator saw change since the version it published before
   * ([RcCapturedChanges]): a changeset from that version uses it.
   */
  public fun publish(
    document: ByteArray,
    captured: RcCapturedChanges?,
  ): Map<RcStreamSender, List<Downstream>> = publish(RcWireIndex.of(document), captured)

  /** [publish], for a version already indexed, with what the creator saw change. */
  public fun publish(
    document: RcWireIndex,
    captured: RcCapturedChanges?,
  ): Map<RcStreamSender, List<Downstream>> {
    val previous = latest
    if (previous?.bytes?.contentEquals(document.bytes) == true) return emptyMap()
    latest = document
    val hash = document.contentHash64
    ring.remove(hash)
    ring[hash] = document
    this.captured.remove(hash)
    if (previous != null && captured != null) {
      this.captured[hash] = previous.contentHash64 to captured
    }
    while (ring.size > options.ringSize) this.captured.remove(ring.keys.first().also(ring::remove))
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

  /**
   * The changeset that makes [to] from [from], derived once per pair while the pair is cached; null
   * when it would be larger than [to] itself, which is then sent whole.
   */
  internal fun changeset(from: RcWireIndex, to: RcWireIndex, remap: Boolean): ByteArray? {
    val key = ChangesetKey(from.contentHash64, to.contentHash64, remap)
    if (key in cache) {
      val cached = cache.remove(key)
      cache[key] = cached
      return cached
    }
    // What the creator saw change applies only from the version it published just before.
    val seen = captured[to.contentHash64]?.takeIf { it.first == from.contentHash64 }?.second
    // Checked before it is used: what a component writes can depend on what another wrote before
    // it (a paint carried over), so the creator can be wrong, and a one-way player cannot resync.
    val hinted =
      seen?.let { RcChangeset.derive(from, to, remap, it) }?.takeIf { makes(from, to, it) }
    val changeset =
      (hinted ?: RcChangeset.derive(from, to, remap)).takeIf { it.size <= to.bytes.size }
    cache[key] = changeset
    while (cache.size > options.changesetCacheSize) cache.remove(cache.keys.first())
    return changeset
  }

  private fun makes(from: RcWireIndex, to: RcWireIndex, changeset: ByteArray): Boolean =
    runCatching {
      RcChangeset.apply(from.bytes, changeset).contentEquals(to.bytes)
    }
    .getOrDefault(false)

  private data class ChangesetKey(val from: Long, val to: Long, val remap: Boolean)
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
  /**
   * The version the player holds, as far as this end knows: what the next changeset starts from.
   */
  private var sent: RcWireIndex? = null
  private var sinceKeyframe = 0
  private var changesetBytesSinceKeyframe = 0L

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
          changesetBytesSinceKeyframe >= next.bytes.size)
    if (base != null && !keyframeDue) {
      val remap = features and RcStreamMessage.FEATURE_REMAP != 0
      val changeset = source.changeset(base, next, remap)
      if (changeset != null) {
        sinceKeyframe++
        changesetBytesSinceKeyframe += changeset.size
        return Changeset(seq, base.contentHash64, next.contentHash64, changeset)
      }
    }
    sinceKeyframe = 0
    changesetBytesSinceKeyframe = 0
    return Document(seq, next.contentHash64, next.bytes)
  }
}
