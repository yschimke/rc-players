package ee.schimke.composeai.rcplayer.editstream

import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Changeset
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Display
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Document
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.End
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Event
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `.rcrec` (docs/design/RC_STREAM_RECORDING.md): a stream recorded, read back and sought. */
class RcStreamRecordingTest {
  private fun screen(rows: Int, clock: String): ByteArray {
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
    for (row in 0 until rows) label("Row $row", 10f * row)
    label(clock, 500f)
    return RcDocumentCodec.encode(RcDocument(RcHeader(RcVersion(1, 1, 0)), operations))
  }

  /** 70 versions a tenth of a second apart, with an image, a rotation, a tap and a marker. */
  private fun record(finish: Boolean = true): Pair<ByteArray, List<Pair<Long, ByteArray>>> {
    val out = ArrayList<Byte>()
    val recorder =
      RcStreamRecorder(
        sink = { out.addAll(it.toList()) },
        meta = mapOf(RcStreamRecordingFormat.META_TITLE to "Clock", "device" to "phone"),
      )
    recorder.asset(0, "https://example.test/a.png", "image/png", byteArrayOf(1, 2, 3))
    val versions = ArrayList<Pair<Long, ByteArray>>()
    for (i in 0 until 70) {
      val micros = i * 100_000L
      val document = screen(rows = 1 + i % 5, clock = "10:${(i % 60).toString().padStart(2, '0')}")
      if (recorder.version(micros, document)) versions += micros to document
      if (i == 10) recorder.display(micros + 1, Display(915, 412, 2.625f, 1f, false, "en-US"))
      if (i == 20) recorder.event(micros + 1, Event(RcStreamEvent.HostAction(7)))
      if (i == 40) recorder.marker(micros + 1, "halfway")
    }
    if (finish) recorder.finish(7_000_000)
    return out.toByteArray() to versions
  }

  @Test
  fun aRecordingReadsBackItsVersionsAtTheirTimes() {
    val (file, versions) = record()
    val recording = RcStreamRecording.read(file)
    assertTrue(recording.complete)
    assertEquals("Clock", recording.meta[RcStreamRecordingFormat.META_TITLE])
    assertEquals("phone", recording.meta["device"])
    assertContentEquals(
      byteArrayOf(1, 2, 3),
      recording.assets.getValue("https://example.test/a.png").content,
    )
    assertEquals(listOf(RcStreamRecording.Timed(4_000_001L, "halfway")), recording.markers)
    assertEquals(7_000_000, recording.durationMicros)
    // Every version, by its changesets from the keyframe before it.
    assertNull(recording.versionAt(-1))
    for ((micros, document) in versions) {
      assertContentEquals(document, recording.versionAt(micros), "at $micros")
      assertContentEquals(document, recording.versionAt(micros + 50_000), "after $micros")
    }
    val downstream = recording.downstream.map { it.value }
    // One-way: a keyframe now and then, the rest changesets, and End once.
    val documents = downstream.count { it is Document }
    // A keyframe at least every 30 versions, and sooner once the changesets outgrow a document.
    assertTrue(documents in 3 until versions.size / 2, "keyframes: $documents")
    assertTrue(downstream.count { it is Changeset } >= versions.size - documents)
    assertEquals(End(RcStreamMessage.END_DONE), downstream.last())
    assertEquals(documents, recording.keyframes.size)
    assertTrue(recording.messages.any { it.value is Display })
    assertTrue(recording.messages.any { it.value == Event(RcStreamEvent.HostAction(7)) })
  }

  @Test
  fun theIndexNamesEachKeyframe() {
    val (file, _) = record()
    val recording = RcStreamRecording.read(file)
    val trailer = RcStreamRecordingFormat.TRAILER_MAGIC
    assertContentEquals(trailer, file.copyOfRange(file.size - trailer.size, file.size))
    for (keyframe in recording.keyframes) {
      // A record at the offset: its delta, its length, then a Document.
      val r = RcStreamReader(file, keyframe.offset.toInt())
      r.varint()
      val payload = r.bytes()
      val document = RcStreamMessage.decode(payload) as Document
      assertEquals(keyframe.version, document.to)
    }
  }

  @Test
  fun aRecordingCutShortPlaysToItsLastWholeRecord() {
    val (file, versions) = record(finish = false)
    val cut = file.copyOf(file.size - 3)
    val recording = RcStreamRecording.read(cut)
    assertFalse(recording.complete)
    // The last version's record was cut; the one before it is the last shown.
    val (micros, document) = versions[versions.size - 2]
    assertContentEquals(document, recording.versionAt(micros))
  }

  /** A version whose bytes are not the ones its hash names is refused, not skipped. */
  @Test
  fun aDamagedVersionIsRefused() {
    val (file, versions) = record()
    val recording = RcStreamRecording.read(file)
    val keyframe = recording.keyframes.first()
    // The keyframe's record: its delta, its length, then the Document, whose last byte is the
    // document's own. Changed, the document no longer has the hash the Document names.
    val r = RcStreamReader(file, keyframe.offset.toInt())
    r.varint()
    val length = r.varint().toInt()
    val damaged = file.copyOf()
    val last = r.position + length - 1
    damaged[last] = (damaged[last] + 1).toByte()
    assertFailsWith<IllegalArgumentException> {
      RcStreamRecording.read(damaged).versionAt(versions.first().first)
    }
  }

  /** A record cut off in its payload adds nothing, its time included. */
  @Test
  fun aCutRecordAddsNoTime() {
    val (file, versions) = record(finish = false)
    val recording = RcStreamRecording.read(file.copyOf(file.size - 3))
    assertEquals(versions[versions.size - 2].first, recording.durationMicros)
  }

  @Test
  fun anotherFileIsRefused() {
    assertFailsWith<IllegalArgumentException> {
      RcStreamRecording.read("RCSSnope".encodeToByteArray())
    }
  }
}
