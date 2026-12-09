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

/**
 * `.rcrec` (docs/design/RC_STREAM_RECORDING.md): documents' streams recorded, read back and sought,
 * one alone and several that open and end at different times.
 */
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
    val track = recorder.track(0, mapOf(RcStreamRecordingFormat.META_TITLE to "Screen"))
    val versions = ArrayList<Pair<Long, ByteArray>>()
    for (i in 0 until 70) {
      val micros = i * 100_000L
      val document = screen(rows = 1 + i % 5, clock = "10:${(i % 60).toString().padStart(2, '0')}")
      if (track.version(micros, document)) versions += micros to document
      if (i == 10) track.display(micros + 1, Display(915, 412, 2.625f, 1f, false, "en-US"))
      if (i == 20) track.event(micros + 1, Event(RcStreamEvent.HostAction(7)))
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
    val track = recording.tracks.single()
    assertEquals(1, track.id)
    assertEquals("Screen", track.meta[RcStreamRecordingFormat.META_TITLE])
    assertEquals(0L, track.startMicros)
    assertNull(track.endMicros, "not ended: shown to the recording's end")
    assertEquals("phone", recording.meta["device"])
    assertContentEquals(
      byteArrayOf(1, 2, 3),
      recording.assets.getValue("https://example.test/a.png").content,
    )
    assertEquals(listOf(RcStreamRecording.Timed(4_000_001L, "halfway")), recording.markers)
    assertEquals(7_000_000, recording.durationMicros)
    // Every version, by its changesets from the keyframe before it.
    assertNull(track.versionAt(-1))
    for ((micros, document) in versions) {
      assertContentEquals(document, track.versionAt(micros), "at $micros")
      assertContentEquals(document, track.versionAt(micros + 50_000), "after $micros")
    }
    assertContentEquals(versions.last().second, track.versionAt(recording.durationMicros))
    val downstream = track.downstream.map { it.value }
    // One-way: a keyframe now and then, the rest changesets, and no End: it was not ended.
    val documents = downstream.count { it is Document }
    // A keyframe at least every 30 versions, and sooner once the changesets outgrow a document.
    assertTrue(documents in 3 until versions.size / 2, "keyframes: $documents")
    assertTrue(downstream.count { it is Changeset } >= versions.size - documents)
    assertTrue(downstream.none { it is End })
    assertEquals(documents, recording.keyframes.size)
    assertTrue(track.messages.any { it.value is Display })
    assertTrue(track.messages.any { it.value == Event(RcStreamEvent.HostAction(7)) })
  }

  @Test
  fun theIndexNamesEachKeyframe() {
    val (file, _) = record()
    val recording = RcStreamRecording.read(file)
    val trailer = RcStreamRecordingFormat.TRAILER_MAGIC
    assertContentEquals(trailer, file.copyOfRange(file.size - trailer.size, file.size))
    for (keyframe in recording.keyframes) {
      // A record at the offset: its delta, its track, its length, then a Document.
      val r = RcStreamReader(file, keyframe.offset.toInt())
      r.varint()
      assertEquals(keyframe.track.toLong(), r.varint())
      val payload = r.bytes()
      val document = RcStreamMessage.decode(payload) as Document
      assertEquals(keyframe.version, document.to)
    }
    assertEquals(recording.keyframes, index(file))
  }

  /** The keyframes the trailer's index lists. */
  private fun index(file: ByteArray): List<RcStreamRecording.Keyframe> {
    val trailer = RcStreamRecordingFormat.TRAILER_MAGIC
    val at = RcStreamReader(file, file.size - trailer.size - 8).u64()
    val r = RcStreamReader(file, at.toInt())
    r.varint()
    assertEquals(RcStreamRecordingFormat.RECORDING_TRACK.toLong(), r.varint())
    val p = RcStreamReader(r.bytes(), 1)
    return List(p.varint().toInt()) {
      RcStreamRecording.Keyframe(p.varint().toInt(), p.varint(), p.varint(), p.u64())
    }
  }

  /**
   * Three documents on one timeline: a screen for the whole recording, a dialog that opens late and
   * ends early, and a toast that opens after the dialog has gone and is never ended. Each changes
   * on its own, their versions interleave, and each reads back at its own times.
   */
  @Test
  fun documentsThatOpenLateAndEndEarlyReadBackEachAtItsTimes() {
    val out = ArrayList<Byte>()
    val recorder = RcStreamRecorder(sink = { out.addAll(it.toList()) })
    val main = recorder.track(0, mapOf(RcStreamRecordingFormat.META_TITLE to "Screen"))
    val expected = HashMap<Int, ArrayList<Pair<Long, ByteArray>>>()
    fun RcStreamRecorder.Track.at(micros: Long, document: ByteArray) {
      if (version(micros, document)) expected.getOrPut(id) { ArrayList() } += micros to document
    }
    var dialog: RcStreamRecorder.Track? = null
    var toast: RcStreamRecorder.Track? = null
    for (i in 0 until 100) {
      val micros = i * 100_000L
      main.at(micros, screen(rows = 3 + i % 4, clock = "screen $i"))
      when (i) {
        20 ->
          dialog =
            recorder.track(
              micros,
              mapOf(
                RcStreamRecordingFormat.META_TITLE to "Dialog",
                RcStreamRecordingFormat.META_BOUNDS to "40,200,320,240",
                RcStreamRecordingFormat.META_Z to "1",
              ),
            )
        50 -> dialog!!.end(micros + 1)
        70 -> toast = recorder.track(micros + 1, mapOf(RcStreamRecordingFormat.META_Z to "2"))
      }
      if (i in 20 until 50 && i % 2 == 0) dialog!!.at(micros, screen(rows = 1, clock = "dialog $i"))
      if (i >= 70 && i % 3 == 0) toast!!.at(micros + 2, screen(rows = 0, clock = "toast $i"))
    }
    assertFailsWith<IllegalStateException> { dialog!!.version(9_000_000, screen(1, "late")) }
    recorder.finish(10_000_000)

    val recording = RcStreamRecording.read(out.toByteArray())
    assertTrue(recording.complete)
    assertEquals(listOf(1, 2, 3), recording.tracks.map { it.id })
    assertEquals(listOf("Screen", "Dialog", null), recording.tracks.map { it.meta["title"] })
    val (_, d, t) = recording.tracks
    assertEquals("40,200,320,240", d.meta[RcStreamRecordingFormat.META_BOUNDS])
    assertEquals(2_000_000L, d.startMicros)
    assertEquals(5_000_001L, d.endMicros)
    assertEquals(7_200_002L, t.startMicros)
    assertNull(t.endMicros)
    assertEquals(End(RcStreamMessage.END_DONE), d.downstream.last().value)

    // Each track's versions at their times, whatever the others did between.
    for (track in recording.tracks) {
      val versions = expected.getValue(track.id)
      for ((micros, document) in versions) {
        assertContentEquals(document, track.versionAt(micros), "track ${track.id} at $micros")
      }
      assertTrue(track.keyframes.isNotEmpty())
      assertTrue(track.keyframes.all { it.track == track.id })
    }

    // Who is shown when: the dialog from its first version until its end, the toast to the end.
    assertEquals(listOf(1), recording.versionsAt(1_000_000).map { it.first.id })
    assertEquals(listOf(1, 2), recording.versionsAt(4_999_999).map { it.first.id })
    assertEquals(listOf(1), recording.versionsAt(5_000_001).map { it.first.id })
    assertNull(d.versionAt(6_000_000))
    assertEquals(listOf(1), recording.versionsAt(7_200_001).map { it.first.id })
    assertEquals(listOf(1, 3), recording.versionsAt(10_000_000).map { it.first.id })
    // Nothing is shown after the recording's end, an unended track included.
    assertEquals(emptyList(), recording.versionsAt(10_000_001))
    assertNull(t.versionAt(10_000_001))
    assertEquals(recording.keyframes, index(out.toByteArray()))
  }

  @Test
  fun aRecordingCutShortPlaysToItsLastWholeRecord() {
    val (file, versions) = record(finish = false)
    val cut = file.copyOf(file.size - 3)
    val recording = RcStreamRecording.read(cut)
    assertFalse(recording.complete)
    // The last version's record was cut; the one before it is the last shown.
    val (micros, document) = versions[versions.size - 2]
    assertContentEquals(document, recording.tracks.single().versionAt(micros))
  }

  /** A file whose trailer is missing or cut is not complete, and plays all the same. */
  @Test
  fun aRecordingWithoutItsWholeTrailerIsNotComplete() {
    val (file, versions) = record()
    val trailer = 8 + RcStreamRecordingFormat.TRAILER_MAGIC.size
    for (cut in listOf(trailer, trailer - 1, 1)) {
      val recording = RcStreamRecording.read(file.copyOf(file.size - cut))
      assertFalse(recording.complete, "cut by $cut")
      val (micros, document) = versions.last()
      assertContentEquals(document, recording.tracks.single().versionAt(micros), "cut by $cut")
    }
  }

  /** A version whose bytes are not the ones its hash names is refused, not skipped. */
  @Test
  fun aDamagedVersionIsRefused() {
    val (file, versions) = record()
    val recording = RcStreamRecording.read(file)
    val keyframe = recording.keyframes.first()
    // The keyframe's record: its delta, its track, its length, then the Document, whose last byte
    // is the document's own. Changed, the document no longer has the hash the Document names.
    val r = RcStreamReader(file, keyframe.offset.toInt())
    r.varint()
    r.varint()
    val length = r.varint().toInt()
    val damaged = file.copyOf()
    val last = r.position + length - 1
    damaged[last] = (damaged[last] + 1).toByte()
    assertFailsWith<IllegalArgumentException> {
      RcStreamRecording.read(damaged).tracks.single().versionAt(versions.first().first)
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
