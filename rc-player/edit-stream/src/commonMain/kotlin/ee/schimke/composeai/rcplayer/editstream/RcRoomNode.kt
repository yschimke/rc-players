package ee.schimke.composeai.rcplayer.editstream

import ee.schimke.composeai.rcplayer.editstream.RcRoomMessage.Frame
import ee.schimke.composeai.rcplayer.editstream.RcRoomMessage.Join
import ee.schimke.composeai.rcplayer.editstream.RcRoomMessage.Leave
import ee.schimke.composeai.rcplayer.editstream.RcRoomMessage.Offer
import ee.schimke.composeai.rcplayer.editstream.RcRoomMessage.Subscribe
import ee.schimke.composeai.rcplayer.editstream.RcRoomMessage.Unsubscribe
import ee.schimke.composeai.rcplayer.editstream.RcRoomMessage.Withdraw
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Display
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Downstream
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Event
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Start
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Upstream
import kotlin.random.Random

/**
 * One peer of an RC stream room (docs/design/RC_STREAM_ROOMS.md): it creates documents others play
 * ([offer]), plays documents others create ([subscribe]), and relays between its links, so any
 * number of peers join and leave through it.
 *
 * Peers are joined by [Link]s into a tree: two peers on one link, or clients on a hub's links. A
 * peer offers documents and follows any other's, whichever side of a link it is on. A node that
 * reaches a document through one link and is asked for it on another relays it: it follows the
 * document once, and serves each link from its own copy ([RcStreamSource]), so every hop is an
 * ordinary RC stream with its own acks and resyncs. `Display` and `Event` from a player travel on
 * to the document's creator, with who sent them ([RcRoomMessage.Frame.from]).
 *
 * Nothing here is tied to a transport: a link takes the frames that arrived ([Link.receive]) and
 * gives those to send ([Link.take]), one binary message each. What happened for the node's own use
 * (a peer joined, a version arrived, a player tapped) is in [takeEvents].
 *
 * Not thread-safe: drive a node from one thread or under one lock.
 */
public class RcRoomNode(
  /** This peer's id in the room: random, so peers need no one to number them. */
  public val peer: Long = randomId(),
  /** What this peer says about itself in its [Join] (a name, a kind of client). */
  public val meta: Map<String, String> = emptyMap(),
  private val options: RcStreamOptions = RcStreamOptions(),
  /** What this peer's players can apply: [RcStreamMessage.FEATURE_REMAP], or 0. */
  private val features: Int = RcStreamMessage.FEATURE_REMAP,
  /** Whether a version is decoded before it is taken (see [RcStreamReceiver]). */
  private val decode: Boolean = true,
) {
  /** A document in the room: its creator, and its number there. */
  public data class Key(val peer: Long, val document: Long) {
    override fun toString(): String = "${RcStreamMessage.hex(peer)}/$document"
  }

  /** Something that happened in the room, for the node's own use. */
  public sealed class RoomEvent {
    /** [peer] is in the room, described by [meta]. */
    public data class Joined(val peer: Long, val meta: Map<String, String>) : RoomEvent()

    /** [peer] left ([RcRoomMessage.LEFT]) or was lost ([RcRoomMessage.LOST]). */
    public data class Left(val peer: Long, val reason: Int) : RoomEvent()

    /** Another peer offers a document, described by [meta]. */
    public data class Offered(val key: Key, val meta: Map<String, String>) : RoomEvent()

    /** A document is no longer offered. */
    public data class Withdrawn(val key: Key) : RoomEvent()

    /** A document this node plays has a new version, [Subscription.current]. */
    public class Version(
      public val subscription: Subscription,
      public val update: RcStreamReceiver.Update,
    ) : RoomEvent()

    /** A document this node plays ended for good, for [reason] ([RcStreamMessage.END_DONE] …). */
    public data class Ended(val subscription: Subscription, val reason: Int) : RoomEvent()

    /** A player of one of this node's documents, [from], did something: a host action. */
    public data class PlayerEvent(
      val document: LocalDocument,
      val from: Long,
      val event: RcStreamEvent,
    ) : RoomEvent()

    /** A player of one of this node's documents, [from], shows it on [display]. */
    public data class PlayerDisplay(
      val document: LocalDocument,
      val from: Long,
      val display: Display,
    ) : RoomEvent()
  }

  private val links = ArrayList<Link>()
  /** The link each other peer is reached through. */
  private val route = HashMap<Long, Link>()
  private val peerMeta = LinkedHashMap<Long, Map<String, String>>()
  private val documentMeta = LinkedHashMap<Key, Map<String, String>>()
  private val local = LinkedHashMap<Long, LocalDocument>()
  private val inbound = HashMap<Key, Inbound>()
  private val events = ArrayList<RoomEvent>()
  private var nextDocument = 1L
  private var left = false

  /** The other peers in the room, with what each said about itself. */
  public val peers: Map<Long, Map<String, String>>
    get() = peerMeta

  /** Every document offered in the room, this node's own too, with what describes it. */
  public val documents: Map<Key, Map<String, String>>
    get() = documentMeta

  /** What happened since the last call, in order. */
  public fun takeEvents(): List<RoomEvent> = events.toList().also { events.clear() }

  /**
   * A new link to another node. It opens with this peer's [Join], then every peer and document this
   * node knows, so a peer that joins late learns the room at once.
   */
  public fun link(): Link {
    check(!left) { "This peer left the room" }
    val link = Link()
    links += link
    link.send(Join(peer, meta))
    for ((other, otherMeta) in peerMeta) link.send(Join(other, otherMeta))
    for ((key, docMeta) in documentMeta) link.send(Offer(key.peer, key.document, docMeta))
    return link
  }

  /**
   * Offers a new document, described by [meta]: publish its versions with [LocalDocument.publish].
   */
  public fun offer(meta: Map<String, String> = emptyMap()): LocalDocument {
    check(!left) { "This peer left the room" }
    val document = LocalDocument(nextDocument++, meta)
    local[document.id] = document
    documentMeta[document.key] = meta
    broadcast(Offer(peer, document.id, meta))
    return document
  }

  /**
   * Follows [key], another peer's document. Versions arrive as [RoomEvent.Version]; with [oneWay]
   * nothing is sent back, and a missed version waits for the next keyframe.
   */
  public fun subscribe(key: Key, oneWay: Boolean = false): Subscription {
    require(key.peer != peer) { "A document of this peer's own" }
    require(key in documentMeta) { "No document $key in the room" }
    val into = inbound.getOrPut(key) { Inbound(key, route.getValue(key.peer), oneWay) }
    into.local?.let {
      return it
    }
    return Subscription(key, into).also { into.local = it }
  }

  /**
   * Leaves the room: every document this peer offered ends ([RcStreamMessage.END_GONE]), every link
   * is told, and the node does nothing more. A transport closes the links once their last frames
   * are sent.
   */
  public fun leave() {
    if (left) return
    for (document in local.values.toList()) document.close(RcStreamMessage.END_GONE)
    broadcast(Leave(peer, RcRoomMessage.LEFT))
    left = true
  }

  /**
   * One link to another node: [receive] what arrives, [take] what to send, [close] when the
   * connection drops.
   */
  public inner class Link internal constructor() {
    private val outbox = ArrayList<ByteArray>()

    /** The peer at the other end, once its [Join] arrives; 0 before. */
    public var remote: Long = 0L
      internal set

    /** Whether the link is still part of the room. */
    public val isOpen: Boolean
      get() = this in links

    /** The frames to send, in order, since the last call. */
    public fun take(): List<ByteArray> = outbox.toList().also { outbox.clear() }

    internal fun send(message: RcRoomMessage) {
      if (isOpen) outbox += message.encode()
    }

    internal fun sendStream(key: Key, messages: List<RcStreamMessage>, from: Long = 0L) {
      for (message in messages) send(Frame(key.peer, key.document, message.encode(), from))
    }

    /** Takes a frame from the other end. Malformed frames throw [IllegalArgumentException]. */
    public fun receive(frame: ByteArray) {
      if (!isOpen || left) return
      when (val message = RcRoomMessage.decode(frame) ?: return) {
        is Join -> onJoin(this, message)
        is Leave -> if (route[message.peer] == this) lose(message.peer, message.reason, this)
        is Offer -> onOffer(this, message)
        is Withdraw ->
          if (route[message.peer] == this) withdraw(Key(message.peer, message.document), this)
        is Subscribe -> onSubscribe(this, message)
        is Unsubscribe -> onUnsubscribe(this, Key(message.peer, message.document))
        is Frame -> onFrame(this, message)
      }
    }

    /**
     * The connection dropped: every peer reached through it is lost ([RcRoomMessage.LOST]), and
     * what this node served over it stops.
     */
    public fun close() {
      if (!isOpen) return
      links -= this
      for (document in local.values) document.senders.remove(this)?.close()
      for (into in inbound.values.toList()) into.dropLink(this)
      for (other in route.filterValues { it == this }.keys.toList()) {
        lose(other, RcRoomMessage.LOST, this)
      }
    }
  }

  /** A document this peer creates: [publish] each version, [close] when it is done. */
  public inner class LocalDocument
  internal constructor(
    public val id: Long,
    public val meta: Map<String, String>,
  ) {
    public val key: Key
      get() = Key(peer, id)

    internal val source = RcStreamSource(options)
    internal val senders = LinkedHashMap<Link, RcStreamSender>()

    /** The newest version, or null before the first [publish]. */
    public val latest: RcWireIndex?
      get() = source.latest

    /** Makes [document] the newest version: each link following it is sent what it needs. */
    public fun publish(document: ByteArray) {
      if (source.closed != null) return
      if (!source.update(RcWireIndex.of(document))) return
      for ((link, sender) in senders) link.sendStream(key, sender.pending())
    }

    /**
     * Ends the document for good with [reason]: with [RcStreamMessage.END_DONE] every player gets
     * the newest version before `End`. It is then no longer offered.
     */
    public fun close(reason: Int = RcStreamMessage.END_DONE) {
      if (local.remove(id) == null) return
      source.end(reason)
      for ((link, sender) in senders) link.sendStream(key, sender.pending())
      for (sender in senders.values) sender.close()
      senders.clear()
      documentMeta.remove(key)
      broadcast(Withdraw(peer, id))
    }

    internal fun subscribe(link: Link, oneWay: Boolean) {
      senders.remove(link)?.close()
      val sender = source.connect(oneWay)
      senders[link] = sender
      link.sendStream(key, sender.start())
    }

    internal fun upstream(link: Link, message: Upstream, from: Long) {
      when (message) {
        is Display -> events += RoomEvent.PlayerDisplay(this, from, message)
        is Event -> events += RoomEvent.PlayerEvent(this, from, message.event)
        else -> senders[link]?.let { link.sendStream(key, it.onUpstream(message)) }
      }
    }
  }

  /** This node playing another peer's document: [current] is the version it holds. */
  public inner class Subscription
  internal constructor(
    public val key: Key,
    private val into: Inbound,
  ) {
    /** The version held, or null before the first arrives. */
    public val current: RcWireIndex?
      get() = into.receiver.current

    /** The reason the document ended with, or null while it may continue. */
    public val endReason: Int?
      get() = into.receiver.endReason

    /** Tells the creator what this player shows the document on. */
    public fun display(display: Display) {
      into.toCreator(listOf(display))
    }

    /** Tells the creator what the player did: a host action in the document. */
    public fun event(event: RcStreamEvent) {
      into.toCreator(listOf(Event(event)))
    }

    /** Stops following the document. */
    public fun close() {
      if (into.local !== this) return
      into.local = null
      into.dropIfUnused()
    }
  }

  /**
   * Another peer's document, followed through [via]: played here ([local]) and served to this
   * node's other links that follow it, from [relay], a copy of its versions.
   */
  internal inner class Inbound(val key: Key, val via: Link, oneWay: Boolean) {
    val receiver = RcStreamReceiver(features, decode = decode)
    var local: Subscription? = null
    private var relay: RcStreamSource? = null
    private val senders = LinkedHashMap<Link, RcStreamSender>()
    /** Links that asked before the stream started, and whether each is one-way. */
    private val waiting = LinkedHashMap<Link, Boolean>()
    private var closed = false

    init {
      via.send(Subscribe(key.peer, key.document, oneWay))
    }

    fun toCreator(messages: List<Upstream>, from: Long = 0L) {
      if (!closed) via.sendStream(key, messages, from)
    }

    /** A downstream message from the creator's side. */
    fun downstream(message: Downstream) {
      if (closed) return
      if (message is Start && relay != null && relay!!.stream != message.stream)
        restartRelay(message.stream)
      val update = receiver.receive(message)
      toCreator(update.upstream + listOfNotNull(receiver.ack(update)))
      if (message is Start) startWaiting()
      update.version?.let { version ->
        relay?.let { source ->
          if (source.closed == null && source.update(version)) {
            for ((link, sender) in senders) link.sendStream(key, sender.pending())
          }
        }
        local?.let { events += RoomEvent.Version(it, update) }
      }
      if (update.ended) {
        endRelay(update.endReason)
        local?.let { events += RoomEvent.Ended(it, update.endReason) }
      }
    }

    /** A player on [link] follows this document. */
    fun subscribe(link: Link, oneWay: Boolean) {
      senders.remove(link)?.close()
      if (receiver.stream == 0L) {
        waiting[link] = oneWay
        return
      }
      serve(link, oneWay)
    }

    /** An upstream message from a player on [link]. */
    fun upstream(link: Link, message: Upstream, from: Long) {
      when (message) {
        // For the creator, with who sent it: a player beyond [link] said, or its own end.
        is Display,
        is Event -> toCreator(listOf(message), if (from != 0L) from else link.remote)
        else -> senders[link]?.let { link.sendStream(key, it.onUpstream(message)) }
      }
    }

    fun dropLink(link: Link) {
      waiting.remove(link)
      senders.remove(link)?.close()
      dropIfUnused()
    }

    /** The creator is gone: every player here and beyond is told. */
    fun gone() {
      if (receiver.endReason == null) {
        // Ended here as the creator would: the receiver keeps its version and says it ended.
        receiver.receive(RcStreamMessage.End(RcStreamMessage.END_GONE))
        endRelay(RcStreamMessage.END_GONE)
        local?.let { events += RoomEvent.Ended(it, RcStreamMessage.END_GONE) }
      }
      close(unsubscribe = false)
    }

    fun dropIfUnused() {
      if (local == null && senders.isEmpty() && waiting.isEmpty()) close(unsubscribe = true)
    }

    private fun close(unsubscribe: Boolean) {
      if (closed) return
      if (unsubscribe) via.send(Unsubscribe(key.peer, key.document))
      closed = true
      inbound.remove(key)
      for (sender in senders.values) sender.close()
      senders.clear()
      waiting.clear()
    }

    private fun serve(link: Link, oneWay: Boolean) {
      val source = relay ?: newRelay(receiver.stream)
      val sender = source.connect(oneWay)
      senders[link] = sender
      link.sendStream(key, sender.start())
    }

    private fun startWaiting() {
      val asked = waiting.toList()
      waiting.clear()
      for ((link, oneWay) in asked) serve(link, oneWay)
    }

    /** A copy of the versions, continuing the creator's stream so a player can resume across. */
    private fun newRelay(stream: Long): RcStreamSource {
      val source = RcStreamSource(options, stream)
      receiver.current?.let { source.update(it) }
      receiver.endReason?.let { source.end(it) }
      relay = source
      return source
    }

    /** The creator started a new stream (it restarted): every player starts it afresh. */
    private fun restartRelay(stream: Long) {
      val links = senders.mapValues { (_, sender) -> sender.oneWay }
      for (sender in senders.values) sender.close()
      senders.clear()
      relay = null
      val source = RcStreamSource(options, stream)
      relay = source
      for ((link, oneWay) in links) waiting[link] = oneWay
    }

    private fun endRelay(reason: Int) {
      val source = relay ?: return
      if (source.closed == null) source.end(reason)
      for ((link, sender) in senders) link.sendStream(key, sender.pending())
    }
  }

  private fun broadcast(message: RcRoomMessage, except: Link? = null) {
    for (link in links) if (link !== except) link.send(message)
  }

  private fun onJoin(link: Link, join: Join) {
    // The link's first Join is the node at its other end.
    if (link.remote == 0L) link.remote = join.peer
    // A peer known already came another way: a loop, which a room does not have.
    if (join.peer == peer || join.peer in route) return
    route[join.peer] = link
    peerMeta[join.peer] = join.meta
    events += RoomEvent.Joined(join.peer, join.meta)
    broadcast(join, except = link)
  }

  private fun onOffer(link: Link, offer: Offer) {
    if (route[offer.peer] != link) return
    val key = Key(offer.peer, offer.document)
    documentMeta[key] = offer.meta
    events += RoomEvent.Offered(key, offer.meta)
    broadcast(offer, except = link)
  }

  private fun withdraw(key: Key, from: Link) {
    if (documentMeta.remove(key) == null) return
    inbound[key]?.gone()
    events += RoomEvent.Withdrawn(key)
    broadcast(Withdraw(key.peer, key.document), except = from)
  }

  private fun lose(other: Long, reason: Int, from: Link) {
    if (route.remove(other) == null) return
    peerMeta.remove(other)
    for (key in documentMeta.keys.filter { it.peer == other }) {
      documentMeta.remove(key)
      inbound[key]?.gone()
      events += RoomEvent.Withdrawn(key)
    }
    events += RoomEvent.Left(other, reason)
    broadcast(Leave(other, reason), except = from)
  }

  private fun onSubscribe(link: Link, subscribe: Subscribe) {
    val key = Key(subscribe.peer, subscribe.document)
    if (key.peer == peer) {
      val document = local[key.document]
      if (document == null) link.send(Withdraw(key.peer, key.document))
      else document.subscribe(link, subscribe.oneWay)
      return
    }
    val via = route[key.peer]
    if (via == null || key !in documentMeta) {
      link.send(Withdraw(key.peer, key.document))
      return
    }
    // Asked back toward the creator: not a tree's way.
    if (via === link) return
    inbound.getOrPut(key) { Inbound(key, via, oneWay = false) }.subscribe(link, subscribe.oneWay)
  }

  private fun onUnsubscribe(link: Link, key: Key) {
    if (key.peer == peer) {
      local[key.document]?.senders?.remove(link)?.close()
      return
    }
    inbound[key]?.dropLink(link)
  }

  private fun onFrame(link: Link, frame: Frame) {
    val key = Key(frame.peer, frame.document)
    when {
      key.peer == peer -> {
        val message = RcStreamMessage.decodeUpstream(frame.message) ?: return
        val from = if (frame.from != 0L) frame.from else link.remote
        local[key.document]?.upstream(link, message, from)
      }
      route[key.peer] === link -> {
        val message = RcStreamMessage.decodeDownstream(frame.message) ?: return
        inbound[key]?.downstream(message)
      }
      else -> {
        val message = RcStreamMessage.decodeUpstream(frame.message) ?: return
        inbound[key]?.upstream(link, message, frame.from)
      }
    }
  }

  public companion object {
    /** A random peer id, never 0. */
    public fun randomId(): Long = Random.nextLong().let { if (it == 0L) 1L else it }
  }
}
