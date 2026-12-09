package ee.schimke.composeai.rcplayer.editstream

/**
 * A message on one link of an RC stream room (docs/design/RC_STREAM_ROOMS.md): who is in the room,
 * which documents they offer, who follows which, and the RC stream messages of each document.
 *
 * Every message is one binary frame: a `u8` type, then its fields, encoded as RC stream messages
 * are ([RcStreamMessage]). Room types are `0xC1` and up, apart from the stream's own. Unknown types
 * are ignored, so a link may add messages.
 */
public sealed class RcRoomMessage {
  /** This message as one frame: a type byte, then its fields. */
  public fun encode(): ByteArray = RcStreamWriter().also { write(it) }.toByteArray()

  internal abstract fun write(out: RcStreamWriter)

  /**
   * [peer] is in the room, reached through the link this came over, described by [meta] (its name,
   * its kind of client). A node sends its own first on a new link, then one for every peer it
   * reaches through its other links.
   */
  public data class Join(
    val peer: Long,
    val meta: Map<String, String> = emptyMap(),
    val version: Int = PROTOCOL_VERSION,
  ) : RcRoomMessage() {
    override fun write(out: RcStreamWriter) {
      out.u8(JOIN)
      out.varint(version.toLong())
      out.u64(peer)
      out.meta(meta)
    }
  }

  /**
   * [peer] left the room, for [reason] ([LEFT] or [LOST]): every document it offered is gone, and a
   * player following one is sent [RcStreamMessage.End] with [RcStreamMessage.END_GONE].
   */
  public data class Leave(val peer: Long, val reason: Int = LEFT) : RcRoomMessage() {
    override fun write(out: RcStreamWriter) {
      out.u8(LEAVE)
      out.u64(peer)
      out.varint(reason.toLong())
    }
  }

  /** [peer] offers a document, its [document] (a number of its own), described by [meta]. */
  public data class Offer(
    val peer: Long,
    val document: Long,
    val meta: Map<String, String> = emptyMap(),
  ) : RcRoomMessage() {
    override fun write(out: RcStreamWriter) {
      out.u8(OFFER)
      out.u64(peer)
      out.varint(document)
      out.meta(meta)
    }
  }

  /** [peer] no longer offers [document]: its stream ended. */
  public data class Withdraw(val peer: Long, val document: Long) : RcRoomMessage() {
    override fun write(out: RcStreamWriter) {
      out.u8(WITHDRAW)
      out.u64(peer)
      out.varint(document)
    }
  }

  /**
   * The sender follows [peer]'s [document]: the other end starts a stream for it, and its `Start`
   * comes back as a [Frame]. With [oneWay] the sender sends nothing upstream.
   */
  public data class Subscribe(val peer: Long, val document: Long, val oneWay: Boolean = false) :
    RcRoomMessage() {
    override fun write(out: RcStreamWriter) {
      out.u8(SUBSCRIBE)
      out.u64(peer)
      out.varint(document)
      out.varint(if (oneWay) 1 else 0)
    }
  }

  /** The sender stops following [peer]'s [document]. */
  public data class Unsubscribe(val peer: Long, val document: Long) : RcRoomMessage() {
    override fun write(out: RcStreamWriter) {
      out.u8(UNSUBSCRIBE)
      out.u64(peer)
      out.varint(document)
    }
  }

  /**
   * An RC stream [message] ([RcStreamMessage], as it encodes) of [peer]'s [document]. Downstream
   * messages travel away from [peer], upstream ones toward it. [from] is the peer whose player sent
   * an upstream `Display` or `Event`, so the creator knows who; 0 when it is the link's other end
   * itself.
   */
  public class Frame(
    public val peer: Long,
    public val document: Long,
    public val message: ByteArray,
    public val from: Long = 0L,
  ) : RcRoomMessage() {
    override fun write(out: RcStreamWriter) {
      out.u8(FRAME)
      out.u64(peer)
      out.varint(document)
      out.u64(from)
      out.bytes(message)
    }

    override fun equals(other: Any?): Boolean =
      other is Frame &&
        peer == other.peer &&
        document == other.document &&
        from == other.from &&
        message.contentEquals(other.message)

    override fun hashCode(): Int =
      ((peer.hashCode() * 31 + document.hashCode()) * 31 + from.hashCode()) * 31 +
        message.contentHashCode()

    override fun toString(): String =
      "Frame(peer=${RcStreamMessage.hex(peer)}, document=$document, " +
        "from=${RcStreamMessage.hex(from)}, ${message.size} bytes)"
  }

  public companion object {
    /** The room protocol's version. */
    public const val PROTOCOL_VERSION: Int = 1

    /** [Leave.reason]: the peer left. */
    public const val LEFT: Int = 0

    /** [Leave.reason]: the link to the peer dropped. */
    public const val LOST: Int = 1

    internal const val JOIN = 0xC1
    internal const val LEAVE = 0xC2
    internal const val OFFER = 0xC3
    internal const val WITHDRAW = 0xC4
    internal const val SUBSCRIBE = 0xC5
    internal const val UNSUBSCRIBE = 0xC6
    internal const val FRAME = 0xC7

    /**
     * The message in [frame], or null for a type this version does not know (which a link ignores).
     * Throws [IllegalArgumentException] on a malformed frame.
     */
    public fun decode(frame: ByteArray): RcRoomMessage? {
      val r = RcStreamReader(frame)
      return when (r.u8()) {
        JOIN -> {
          val version = r.varint().toInt()
          Join(r.u64(), r.meta(), version)
        }
        LEAVE -> Leave(r.u64(), r.varint().toInt())
        OFFER -> Offer(r.u64(), r.varint(), r.meta())
        WITHDRAW -> Withdraw(r.u64(), r.varint())
        SUBSCRIBE -> Subscribe(r.u64(), r.varint(), (r.varint() and 1L) != 0L)
        UNSUBSCRIBE -> Unsubscribe(r.u64(), r.varint())
        FRAME -> {
          val peer = r.u64()
          val document = r.varint()
          val from = r.u64()
          Frame(peer, document, r.bytes(), from)
        }
        else -> null
      }
    }
  }
}

internal fun RcStreamWriter.meta(meta: Map<String, String>) {
  varint(meta.size.toLong())
  for ((key, value) in meta) {
    string(key)
    string(value)
  }
}

internal fun RcStreamReader.meta(): Map<String, String> {
  val meta = LinkedHashMap<String, String>()
  repeat(count(2)) { meta[string()] = string() }
  return meta
}
