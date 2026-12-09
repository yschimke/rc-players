package ee.schimke.composeai.rcplayer.editstream

import ee.schimke.composeai.rcplayer.editstream.RcRoomNode.Key
import ee.schimke.composeai.rcplayer.editstream.RcRoomNode.RoomEvent
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Display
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
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Rooms (docs/design/RC_STREAM_ROOMS.md): peers that each create and play, on one link or through a
 * hub, joining and leaving.
 */
class RcRoomTest {
  private fun screen(title: String, rows: Int): ByteArray {
    val operations = ArrayList<RcOperation>()
    var id = 42
    fun label(text: String, y: Float) {
      operations += RcTextData(id, text)
      operations +=
        RcDrawText(
          id,
          0,
          text.length,
          0,
          text.length,
          RcFloatWord.literal(0f),
          RcFloatWord.literal(y),
          false,
        )
      id++
    }
    label(title, 0f)
    for (row in 0 until rows) label("Row $row", 10f * (row + 1))
    return RcDocumentCodec.encode(RcDocument(RcHeader(RcVersion(1, 1, 0)), operations))
  }

  /** Links joined by an in-memory connection; [pump] delivers until nothing moves. */
  private class Network {
    private val wires = ArrayList<Pair<RcRoomNode.Link, RcRoomNode.Link>>()
    /** Every frame delivered, decoded, with the link that received it. */
    val delivered = ArrayList<Pair<RcRoomNode.Link, RcRoomMessage>>()

    fun connect(a: RcRoomNode, b: RcRoomNode): Pair<RcRoomNode.Link, RcRoomNode.Link> =
      (a.link() to b.link()).also {
        wires += it
        pump()
      }

    fun pump() {
      do {
        var moved = false
        for ((a, b) in wires) {
          for ((from, to) in listOf(a to b, b to a)) {
            for (frame in from.take()) {
              moved = true
              RcRoomMessage.decode(frame)?.let { delivered += to to it }
              to.receive(frame)
            }
          }
        }
      } while (moved)
    }
  }

  private fun RcRoomNode.Subscription.holds(document: ByteArray) =
    assertContentEquals(document, current?.bytes)

  @Test
  fun messagesRoundTrip() {
    val messages =
      listOf(
        RcRoomMessage.Join(7L, mapOf("name" to "Ana")),
        RcRoomMessage.Leave(-3L, RcRoomMessage.LOST),
        RcRoomMessage.Offer(7L, 2L, mapOf("title" to "Board")),
        RcRoomMessage.Withdraw(7L, 2L),
        RcRoomMessage.Subscribe(7L, 2L, oneWay = true),
        RcRoomMessage.Unsubscribe(7L, 2L),
        RcRoomMessage.Frame(7L, 2L, RcStreamMessage.End(0).encode(), from = 9L),
      )
    for (message in messages) assertEquals(message, RcRoomMessage.decode(message.encode()))
    assertNull(RcRoomMessage.decode(byteArrayOf(0x7f)))
  }

  /** Two peers on one link: each creates a document and plays the other's. */
  @Test
  fun eitherSideCreatesAndPlays() {
    val net = Network()
    val ana = RcRoomNode(peer = 1, meta = mapOf("name" to "Ana"))
    val ben = RcRoomNode(peer = 2, meta = mapOf("name" to "Ben"))
    val anaDoc = ana.offer(mapOf("title" to "Ana's board"))
    net.connect(ana, ben)
    val benDoc = ben.offer(mapOf("title" to "Ben's board"))
    net.pump()
    assertEquals(mapOf(2L to mapOf("name" to "Ben")), ana.peers)
    assertEquals(setOf(anaDoc.key, benDoc.key), ana.documents.keys)
    assertEquals(setOf(anaDoc.key, benDoc.key), ben.documents.keys)

    val anaSees = ana.subscribe(benDoc.key)
    val benSees = ben.subscribe(anaDoc.key)
    net.pump()
    for (rows in 1..3) {
      anaDoc.publish(screen("Ana", rows))
      benDoc.publish(screen("Ben", rows + 5))
      net.pump()
    }
    benSees.holds(screen("Ana", 3))
    anaSees.holds(screen("Ben", 8))
    // After the first, versions travel as changesets.
    val changesets =
      net.delivered.count { (_, m) ->
        m is RcRoomMessage.Frame && RcStreamMessage.decode(m.message) is RcStreamMessage.Changeset
      }
    assertEquals(4, changesets)

    // A tap on Ana's document, from Ben, reaches Ana with who sent it.
    ana.takeEvents()
    benSees.event(RcStreamEvent.HostAction(5))
    benSees.display(Display(400, 800, 2f, 1f, false, "en"))
    net.pump()
    val events = ana.takeEvents()
    assertEquals(RoomEvent.PlayerEvent(anaDoc, 2L, RcStreamEvent.HostAction(5)), events[0])
    assertEquals(2L, assertIs<RoomEvent.PlayerDisplay>(events[1]).from)
  }

  /** Clients of a hub: one creates, others follow it, one joins late, then they leave. */
  @Test
  fun clientsJoinAndLeaveThroughAHub() {
    val net = Network()
    val hub = RcRoomNode(peer = 100)
    val ana = RcRoomNode(peer = 1)
    val ben = RcRoomNode(peer = 2)
    val (_, anaLink) = net.connect(hub, ana)
    val (hubToBen, _) = net.connect(hub, ben)
    val board = ana.offer(mapOf("title" to "Board"))
    net.pump()
    assertEquals(setOf(1L, 100L), ben.peers.keys)
    assertEquals(setOf(board.key), ben.documents.keys)

    val benSees = ben.subscribe(board.key)
    board.publish(screen("Board", 1))
    net.pump()
    board.publish(screen("Board", 2))
    net.pump()
    benSees.holds(screen("Board", 2))

    // Cara joins late: she learns the room at once, and gets the newest version.
    val cara = RcRoomNode(peer = 3)
    net.connect(hub, cara)
    assertEquals(setOf(1L, 2L, 100L), cara.peers.keys)
    assertTrue(RoomEvent.Joined(3L, emptyMap()) in ana.takeEvents())
    val caraSees = cara.subscribe(board.key)
    net.pump()
    caraSees.holds(screen("Board", 2))
    board.publish(screen("Board", 3))
    net.pump()
    benSees.holds(screen("Board", 3))
    caraSees.holds(screen("Board", 3))
    // The hub follows Ana's board once for both, and Ana serves the hub alone.
    assertEquals(
      1,
      net.delivered.count { (link, m) -> link === anaLink && m is RcRoomMessage.Subscribe },
    )

    // Cara's tap reaches Ana through the hub, as Cara's.
    ana.takeEvents()
    caraSees.event(RcStreamEvent.HostAction(9))
    net.pump()
    assertEquals(
      listOf(RoomEvent.PlayerEvent(board, 3L, RcStreamEvent.HostAction(9))),
      ana.takeEvents(),
    )

    // Ben's connection drops: the others hear he was lost.
    hubToBen.close()
    net.pump()
    assertTrue(RoomEvent.Left(2L, RcRoomMessage.LOST) in cara.takeEvents())
    assertEquals(setOf(1L, 100L), cara.peers.keys)

    // Ana leaves: her board is gone for Cara.
    ana.leave()
    net.pump()
    val caraEvents = cara.takeEvents()
    assertTrue(RoomEvent.Ended(caraSees, RcStreamMessage.END_GONE) in caraEvents)
    assertEquals(RcStreamMessage.END_GONE, caraSees.endReason)
    assertTrue(RoomEvent.Left(1L, RcRoomMessage.LEFT) in caraEvents)
    assertEquals(setOf(100L), cara.peers.keys)
    assertTrue(cara.documents.isEmpty())
    caraSees.holds(screen("Board", 3))
  }

  /** A document that finished is withdrawn, and its players keep its final version. */
  @Test
  fun aFinishedDocumentEndsDone() {
    val net = Network()
    val hub = RcRoomNode(peer = 100)
    val ana = RcRoomNode(peer = 1)
    val ben = RcRoomNode(peer = 2)
    net.connect(hub, ana)
    net.connect(hub, ben)
    val reply = ana.offer()
    net.pump()
    val benSees = ben.subscribe(reply.key)
    reply.publish(screen("Reply", 1))
    net.pump()
    reply.publish(screen("Reply", 4))
    reply.close()
    net.pump()
    benSees.holds(screen("Reply", 4))
    assertEquals(RcStreamMessage.END_DONE, benSees.endReason)
    assertTrue(reply.key !in ben.documents)
    assertTrue(RoomEvent.Withdrawn(reply.key) in ben.takeEvents())
  }

  /** A document asked for after its creator withdrew it is withdrawn here too. */
  @Test
  fun aDocumentNoLongerOfferedIsWithdrawn() {
    val net = Network()
    val ana = RcRoomNode(peer = 1)
    val ben = RcRoomNode(peer = 2)
    val (_, benLink) = net.connect(ana, ben)
    benLink.receive(RcRoomMessage.Offer(1L, 99L).encode())
    val sub = ben.subscribe(Key(1L, 99L))
    net.pump()
    assertTrue(Key(1L, 99L) !in ben.documents)
    assertNull(sub.current)
  }

  /** A peer records the room: who came and went, each document it plays, and who did what. */
  @Test
  fun aPeerRecordsTheRoom() {
    val net = Network()
    val hub = RcRoomNode(peer = 100)
    val ana = RcRoomNode(peer = 1, meta = mapOf("name" to "Ana"))
    val rec = RcRoomNode(peer = 9)
    val out = ArrayList<Byte>()
    val recording = RcRoomRecorder(RcStreamRecorder(sink = { out.addAll(it.toList()) }))
    var micros = 0L
    fun step() {
      net.pump()
      recording.record(micros, rec.takeEvents())
      micros += 1_000
    }
    net.connect(hub, rec)
    step()
    net.connect(hub, ana)
    val board = ana.offer(mapOf("title" to "Board"))
    step()
    rec.subscribe(board.key)
    board.publish(screen("Board", 1))
    step()
    // Two peers' pointer 0 at once: each is thinned on its own, so neither's move is lost.
    fun pointer(action: Int, at: Long, peer: Long) =
      recording.input(at, board.key, RcRecordedInput.Pointer(action, 0, 1f, 2f), peer)
    for (peer in listOf(1L, 2L)) pointer(RcRecordedInput.Pointer.DOWN, micros, peer)
    for (peer in listOf(1L, 2L)) pointer(RcRecordedInput.Pointer.MOVE, micros + 10_000, peer)
    micros += 10_000
    board.publish(screen("Board", 2))
    step()
    ana.leave()
    step()

    val read = RcStreamRecording.read(out.toByteArray())
    assertEquals(
      listOf(100L to true, 1L to true, 1L to false),
      read.peers.map { it.value.peer to it.value.present },
    )
    assertEquals(mapOf("name" to "Ana"), read.peers[1].value.meta)
    val track = read.tracks.single()
    assertEquals("Board", track.meta[RcStreamRecordingFormat.META_TITLE])
    assertEquals("0000000000000001", track.meta[RcStreamRecordingFormat.META_PEER])
    assertContentEquals(screen("Board", 2), track.versionAt(13_000))
    assertEquals(listOf(1L, 2L, 1L, 2L), track.inputs.map { it.peer })
    assertEquals(14_000L, track.endMicros)
  }
}
