package ee.schimke.composeai.rcplayer.editstream

import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Ack
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Companion.FEATURE_CHANGESET
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Companion.FEATURE_REMAP
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Display
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Document
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Downstream
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Edits
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.End
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Event
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Hello
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Resync
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Start
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Upstream
import ee.schimke.composeai.rcplayer.protocol.RcDocument
import ee.schimke.composeai.rcplayer.protocol.RcDocumentCodec
import ee.schimke.composeai.rcplayer.protocol.RcDrawText
import ee.schimke.composeai.rcplayer.protocol.RcFloatWord
import ee.schimke.composeai.rcplayer.protocol.RcHeader
import ee.schimke.composeai.rcplayer.protocol.RcOperation
import ee.schimke.composeai.rcplayer.protocol.RcTextData
import ee.schimke.composeai.rcplayer.protocol.RcVersion
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The session protocol (docs/design/RC_STREAM.md): a player follows a creator by edits, and every
 * way of falling out of step (lost state, a reconnect, a restarted creator, a lost message, a bad
 * replay, a slow player, a one-way channel) ends with the player holding the newest version.
 */
class RcStreamSessionTest {
  /** A settings screen: [rows] labelled rows, then a clock. Each row renumbers the ids after it. */
  private fun screen(rows: Int, clock: String = "10:41"): ByteArray {
    val operations = ArrayList<RcOperation>()
    var id = 42
    fun label(text: String, y: Float) {
      operations += RcTextData(id, text)
      operations +=
        RcDrawText(id, 0, text.length, 0, text.length, RcFloatWord.literal(0f), word(y), false)
      id++
    }
    for (row in 0 until rows) label("Row $row", 10f * row)
    label(clock, 500f)
    return RcDocumentCodec.encode(RcDocument(RcHeader(RcVersion(1, 1, 0)), operations))
  }

  private fun word(value: Float) = RcFloatWord.literal(value)

  /**
   * A creator and a player joined by a channel that encodes and decodes every frame, as a socket
   * would. [deliver] decides whether a downstream message gets through.
   */
  private inner class Session(
    val source: RcStreamSource = RcStreamSource(RcStreamOptions(maxInFlight = 100)),
    val player: RcStreamReceiver = RcStreamReceiver(),
    oneWay: Boolean = false,
    val autoAck: Boolean = true,
    var deliver: (Downstream) -> Boolean = { true },
  ) {
    var sender = source.connect(oneWay)
    val received = ArrayList<Downstream>()
    val upstream = ArrayList<Upstream>()
    val updates = ArrayList<RcStreamReceiver.Update>()

    fun start() = toPlayer(sender.start())

    fun publish(document: ByteArray) = toPlayer(source.publish(document)[sender].orEmpty())

    fun reconnect() {
      sender.close()
      sender = source.connect(sender.oneWay)
      start()
    }

    fun toPlayer(messages: List<Downstream>) {
      for (message in messages) {
        val frame = RcStreamMessage.decodeDownstream(message.encode())!!
        assertEquals(message, frame)
        received += frame
        if (!deliver(frame)) continue
        val update = player.receive(frame)
        if (update.version != null) updates += update
        val back = update.upstream + listOfNotNull(if (autoAck) player.ack(update) else null)
        toCreator(back)
      }
    }

    fun toCreator(messages: List<Upstream>) {
      for (message in messages) {
        val frame = RcStreamMessage.decodeUpstream(message.encode())!!
        assertEquals(message, frame)
        upstream += frame
        toPlayer(sender.onUpstream(frame))
      }
    }

    fun assertHolds(document: ByteArray) =
      assertContentEquals(document, player.current?.bytes, "the player holds the newest version")
  }

  @Test
  fun aPlayerFollowsEveryVersionByEdits() {
    val s = Session()
    s.publish(screen(3))
    s.start()
    s.assertHolds(screen(3))
    val versions = listOf(screen(3, "10:42"), screen(4, "10:42"), screen(4, "10:43"))
    for (version in versions) {
      s.publish(version)
      s.assertHolds(version)
    }
    assertIs<Start>(s.received[0])
    assertIs<Document>(s.received[1])
    assertTrue(s.received.drop(2).all { it is Edits }, "${s.received}")
    assertTrue(s.received.drop(2).all { (it as Edits).edits.size < 64 }, "${s.received}")
    val hello = s.upstream.first()
    assertEquals(
      Hello(s.source.stream, held = 0L, features = FEATURE_REMAP or FEATURE_CHANGESET),
      hello,
    )
  }

  /**
   * A creator that chose changesets sends them over the wire to a player that applies them, which
   * holds every version and says which groups changed; one that did not choose them sends byte
   * edits to the same player.
   */
  @Test
  fun aCreatorThatChoseChangesetsSendsThemToAPlayerThatAppliesThem() {
    val versions = listOf(screen(3, "10:42"), screen(4, "10:42"), screen(4, "10:43"), screen(2))
    val chose =
      Session(
        RcStreamSource(RcStreamOptions(maxInFlight = 100, encoding = RcStreamEncoding.CHANGESETS)),
      )
    chose.publish(screen(3))
    chose.start()
    for (version in versions) {
      chose.publish(version)
      chose.assertHolds(version)
    }
    val sent = chose.received.filterIsInstance<Edits>()
    assertEquals(versions.size, sent.size)
    assertTrue(sent.all { RcChangeset.isChangeset(it.edits) }, "$sent")
    assertTrue(chose.updates.drop(1).all { it.changes != null })
    // The document has no groups: every change is at the top level.
    assertTrue(chose.updates.drop(1).all { it.changes!!.topLevelChanged })
    assertTrue(chose.upstream.none { it is Resync }, "${chose.upstream}")

    val edits = Session()
    edits.publish(screen(3))
    edits.start()
    for (version in versions) edits.publish(version)
    edits.assertHolds(versions.last())
    assertTrue(edits.received.filterIsInstance<Edits>().none { RcChangeset.isChangeset(it.edits) })
    assertTrue(edits.updates.all { it.changes == null })
  }

  @Test
  fun eachVersionSaysHowItContinuesTheOneBefore() {
    val s = Session()
    s.publish(screen(3))
    s.start()
    // An inserted row moves the clock's id up by one.
    s.publish(screen(4))
    s.player.forget().let(s::toCreator)
    val (first, inserted, resent) = s.updates
    assertEquals(null, first.remap, "the stream's first version continues nothing")
    assertEquals(42 + 4, inserted.remap!!.map(42 + 3), "the clock's label moved")
    assertEquals(42, inserted.remap!!.map(42))
    assertEquals(null, resent.remap, "a player that lost its version starts afresh")
  }

  @Test
  fun aPlayerThatCannotRemapGetsEditsThatMoveNoIds() {
    val s = Session(player = RcStreamReceiver(features = 0))
    s.publish(screen(3))
    s.start()
    s.publish(screen(4))
    s.assertHolds(screen(4))
    val edits = s.received.last() as Edits
    assertEquals(0, RcEdits.summarize(edits.edits).remapSteps)
    // The same change for a player that can remap moves the ids instead.
    val remapping = Session()
    remapping.publish(screen(3))
    remapping.start()
    remapping.publish(screen(4))
    assertTrue(RcEdits.summarize((remapping.received.last() as Edits).edits).remapSteps > 0)
  }

  @Test
  fun aReconnectContinuesFromTheVersionThePlayerHolds() {
    val s = Session()
    s.publish(screen(3))
    s.start()
    s.publish(screen(3, "10:42"))
    s.reconnect()
    s.publish(screen(3, "10:43"))
    s.assertHolds(screen(3, "10:43"))
    // The reconnect's Hello named what the player had; nothing whole was sent again.
    assertEquals(1, s.received.count { it is Document })
    assertEquals(
      screen(3, "10:42").let { RcWireIndex.of(it).contentHash64 },
      (s.upstream.last { it is Hello } as Hello).held,
    )
  }

  @Test
  fun aReconnectAfterTheVersionLeftTheRingGetsAWholeDocument() {
    val s = Session(source = RcStreamSource(RcStreamOptions(ringSize = 2, maxInFlight = 100)))
    s.publish(screen(3))
    s.start()
    s.deliver = { false } // The player is gone while the creator moves on.
    for (minute in 42..45) s.publish(screen(3, "10:$minute"))
    s.deliver = { true }
    s.reconnect()
    s.assertHolds(screen(3, "10:45"))
    assertIs<Document>(s.received.last())
  }

  @Test
  fun aRestartedCreatorIsANewStreamAndSendsAWholeDocument() {
    val s = Session()
    s.publish(screen(3))
    s.start()
    // The same player, now fed by a new creator with the same screen.
    val restarted = Session(player = s.player)
    restarted.publish(screen(3, "10:42"))
    restarted.start()
    restarted.assertHolds(screen(3, "10:42"))
    assertEquals(
      Hello(restarted.source.stream, held = 0L, features = FEATURE_REMAP or FEATURE_CHANGESET),
      restarted.upstream.first(),
    )
    assertIs<Document>(restarted.received.last())
  }

  @Test
  fun aLostMessageIsAskedForOnceAndTheNextEditsComeFromWhatThePlayerHolds() {
    val s = Session()
    s.publish(screen(3))
    s.start()
    var drop = true
    s.deliver = { !(drop && it is Edits).also { if (it) drop = false } }
    s.publish(screen(3, "10:42")) // lost
    s.publish(screen(3, "10:43")) // from 10:42, which the player does not have
    s.assertHolds(screen(3, "10:43"))
    val resyncs = s.upstream.filterIsInstance<Resync>()
    assertEquals(1, resyncs.size)
    assertEquals(RcStreamMessage.RESYNC_UNKNOWN_FROM, resyncs.single().reason)
    assertEquals(RcWireIndex.of(screen(3)).contentHash64, resyncs.single().held)
    assertIs<Edits>(s.received.last(), "the answer is edits from what the player holds")
  }

  @Test
  fun editsThatFailToReplayAreAnsweredWithAWholeDocument() {
    val s = Session()
    s.publish(screen(3))
    s.start()
    s.deliver = { message ->
      if (message is Edits && message.seq == 2L) {
        // Cut short in transit: the right header, half the instructions.
        val bad =
          Edits(
            message.seq,
            message.from,
            message.to,
            message.edits.copyOf(message.edits.size / 2),
          )
        s.toCreator(s.player.receive(bad).upstream)
        false
      } else true
    }
    s.publish(screen(3, "10:42"))
    s.assertHolds(screen(3, "10:42"))
    assertEquals(
      RcStreamMessage.RESYNC_REPLAY_FAILED,
      s.upstream.filterIsInstance<Resync>().single().reason,
    )
    assertIs<Document>(s.received.last())
  }

  @Test
  fun aPlayerThatLostItsVersionGetsAWholeOne() {
    val s = Session()
    s.publish(screen(3))
    s.start()
    s.publish(screen(3, "10:42"))
    s.toCreator(s.player.forget())
    s.assertHolds(screen(3, "10:42"))
    assertEquals(
      Resync(0L, RcStreamMessage.RESYNC_LOST_STATE),
      s.upstream.filterIsInstance<Resync>().single(),
    )
    assertIs<Document>(s.received.last())
  }

  @Test
  fun aSlowPlayerGetsOneEditListFromWhatItAcknowledgedToTheNewest() {
    val s = Session(source = RcStreamSource(RcStreamOptions(maxInFlight = 2)), autoAck = false)
    s.publish(screen(3))
    s.start()
    val pending = ArrayList<RcStreamReceiver.Update>()
    s.deliver = { message ->
      pending += s.player.receive(message)
      false
    }
    for (minute in 42..50) s.publish(screen(3, "10:$minute"))
    // The Document (unacknowledged) and one edit list, then nothing until an ack.
    assertEquals(2, s.received.count { it is Document || it is Edits })
    s.deliver = { true }
    s.toCreator(pending.mapNotNull { s.player.ack(it) })
    s.assertHolds(screen(3, "10:50"))
    val last = s.received.last() as Edits
    assertEquals(RcWireIndex.of(screen(3, "10:42")).contentHash64, last.from)
  }

  @Test
  fun aOneWayStreamSendsKeyframesAndNeedsNothingBack() {
    val s =
      Session(
        source = RcStreamSource(RcStreamOptions(keyframeEvery = 3)),
        oneWay = true,
      )
    s.publish(screen(3))
    s.start()
    for (minute in 42..48) s.publish(screen(3, "10:$minute"))
    s.assertHolds(screen(3, "10:48"))
    assertTrue(s.upstream.isEmpty(), "${s.upstream}")
    val kinds = s.received.drop(1).map { if (it is Document) 'D' else 'E' }.joinToString("")
    assertEquals("DEEDEEDE", kinds)
  }

  @Test
  fun playersOnTheSameVersionShareOneDerivation() {
    val source = RcStreamSource(RcStreamOptions(maxInFlight = 100))
    val a = Session(source = source)
    val b = Session(source = source)
    source.publish(screen(3))
    a.start()
    b.start()
    val sent = source.publish(screen(4))
    val edits = sent.values.map { (it.single() as Edits).edits }
    assertSame(edits[0], edits[1])
  }

  @Test
  fun everyMessageSurvivesItsEncodingAndUnknownOnesAreSkipped() {
    val messages =
      listOf(
        RcStreamMessage.Start(-5L, oneWay = true),
        Document(1, 7, byteArrayOf(1, 2, 3)),
        Edits(300, Long.MIN_VALUE, -1L, byteArrayOf(1)),
        End(RcStreamMessage.END_REPLACED),
        Hello(9, 0, features = 0),
        Display(1080, 2400, 2.625f, 1.3f, dark = true, locale = "en-GB"),
        Ack(1L shl 40, 123),
        Resync(5, RcStreamMessage.RESYNC_GAP),
        Event(RcStreamEvent.HostAction(-1)),
        Event(RcStreamEvent.HostActionMetadata(7, "ok")),
        Event(RcStreamEvent.HostNamedAction("volume", RcStreamValue.FloatValue(0.5f))),
        Event(RcStreamEvent.HostNamedAction("n", RcStreamValue.IntegerValue(-3))),
        Event(RcStreamEvent.HostNamedAction("t", RcStreamValue.TextValue("héllo"))),
        Event(
          RcStreamEvent.HostNamedAction("l", RcStreamValue.FloatListValue(floatArrayOf(1f, 2f))),
        ),
        Event(RcStreamEvent.HostNamedAction("x", RcStreamValue.None)),
      )
    for (message in messages) assertEquals(message, RcStreamMessage.decode(message.encode()))
    assertNull(RcStreamMessage.decode(byteArrayOf(0x7f, 1, 2)))
    assertFailsWith<IllegalArgumentException> { RcStreamMessage.decode(byteArrayOf(0x02, 1)) }
    // A length past the frame fails before allocating it.
    assertFailsWith<IllegalArgumentException> {
      RcStreamMessage.decode(byteArrayOf(0x02, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0xff.toByte(), 0x7f))
    }
  }

  @Test
  fun aCountPastTheFrameIsRefusedBeforeItSizesAnAllocation() {
    // A named action whose float list claims 2^61 + 2^30 items: times four, the size overflowed.
    val frame = "45030004808080808480808020".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    assertFailsWith<IllegalArgumentException> { RcStreamMessage.decode(frame) }
  }

  @Test
  fun aDocumentWithoutAHeaderIsRefusedAndTheVersionHeldKept() {
    val s = Session()
    s.publish(screen(3))
    s.start()
    // Its hash matches, but it is operations without the header a document starts with.
    val whole = screen(4)
    val index = RcWireIndex.of(whole)
    val headless = whole.copyOfRange(index.end(0), whole.size)
    val update =
      s.player.receive(
        Document(seq = 99, to = RcWireIndex.of(headless).contentHash64, bytes = headless),
      )
    assertEquals(null, update.version)
    assertEquals(
      listOf<Upstream>(
        Resync(
          screen(3).let(RcWireIndex::of).contentHash64,
          RcStreamMessage.RESYNC_DOCUMENT_REJECTED,
        ),
      ),
      update.upstream,
    )
    s.assertHolds(screen(3))
  }
}
