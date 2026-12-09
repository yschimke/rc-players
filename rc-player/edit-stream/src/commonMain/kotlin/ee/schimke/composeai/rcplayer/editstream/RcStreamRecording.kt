package ee.schimke.composeai.rcplayer.editstream

import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Display
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Downstream
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Event
import ee.schimke.composeai.rcplayer.protocol.RcWireLimits

/**
 * An RC stream recording (`.rcrec`, docs/design/RC_STREAM_RECORDING.md): one or more documents'
 * streams as a player received them, each message with its time, so it plays back like a video and
 * seeks by its keyframes.
 *
 * ```
 * file    := magic version record* [index trailer]
 * magic   := 89 'R' 'C' 'R' 0D 0A 1A 0A
 * record  := varint micros-since-previous, varint track, bytes payload
 * payload := a stream message (Start, Document, Changeset, End, Display, Event), byte for byte
 *          | 0x81 Meta     (count, (string key, string value)*)
 *          | 0x82 Asset    (string url, string contentType, bytes content)
 *          | 0x83 Marker   (string label)
 *          | 0x84 Index    (count, (varint track, varint micros, varint offset, u64 version)*)
 *          | 0x85 Input    (u8 kind, fields): what the person did, for knowing what went on
 * trailer := u64 offset-of-the-index-record, 'R' 'C' 'R' 'I' 'D' 'X' 00 01
 * ```
 *
 * Track 0 is the recording itself: its Meta, and the Assets, Markers and Index every document
 * shares. Each other track is one document, a stream of its own that may open after the recording
 * starts and end before it does: its Meta (its title, where it is shown), `Start`, its versions,
 * and `End` when it goes away. Tracks are numbered from 1 in the order they open, and a number is
 * never used again.
 *
 * Each track is written as a one-way sender, so a `Document` (a keyframe) comes at least every
 * [RcStreamOptions.keyframeEvery] versions, and once the changesets since the last outweigh a
 * document; a player seeks a track by applying the keyframe at or before a time and the changesets
 * after. Records are appended, so a file cut short (the recorder stopped without
 * [RcStreamRecorder.finish]) still plays to its last whole record; the index only saves reading it
 * all to seek.
 */
public object RcStreamRecordingFormat {
  /** The file's first bytes: PNG's pattern, so a transfer that mangles line ends shows. */
  public val MAGIC: ByteArray =
    byteArrayOf(
      0x89.toByte(),
      'R'.code.toByte(),
      'C'.code.toByte(),
      'R'.code.toByte(),
      0x0D,
      0x0A,
      0x1A,
      0x0A,
    )

  /** The trailer's last bytes, after the index's offset. */
  public val TRAILER_MAGIC: ByteArray = "RCRIDX".encodeToByteArray() + byteArrayOf(0, 1)

  public const val VERSION: Int = 1

  /** The recording's own track: its meta, assets, markers and index. */
  public const val RECORDING_TRACK: Int = 0

  public const val META: Int = 0x81
  public const val ASSET: Int = 0x82
  public const val MARKER: Int = 0x83
  public const val INDEX: Int = 0x84
  public const val INPUT: Int = 0x85
  public const val PEER: Int = 0x86

  /** Conventional meta keys, the recording's and a track's; any others may be added. */
  public const val META_TITLE: String = "title"
  public const val META_SOURCE: String = "source"
  public const val META_DEVICE: String = "device"
  public const val META_STARTED: String = "startedAt"

  /**
   * A track's: where its document is shown, as `left,top,width,height` in the recording's pixels.
   * Tracks without one are shown each on its own.
   */
  public const val META_BOUNDS: String = "bounds"

  /** A track's: its stacking order where documents overlap, larger on top (default 0). */
  public const val META_Z: String = "z"

  /**
   * A track's, in a room's recording (docs/design/RC_STREAM_ROOMS.md): the peer that creates its
   * document, as [peerId] writes it.
   */
  public const val META_PEER: String = "peer"

  /** A room peer's id as meta writes it: 16 hex digits. */
  public fun peerId(peer: Long): String = peer.toULong().toString(16).padStart(16, '0')
}

/**
 * Records documents' streams to a `.rcrec` file, appending each record to [sink] as it is made.
 * Each document is a [Track], opened when it appears ([track]) and [ended][Track.end] when it goes
 * away, so documents overlap, open late and end early; each has the versions its creator renders
 * ([Track.version]) and what the viewer did to it ([Track.display], [Track.event]). The images any
 * document names by URL are the recording's ([asset]), and so are [marker]s. Times are microseconds
 * from the start of the recording and never go back, across every track. Not thread-safe.
 */
public class RcStreamRecorder(
  private val sink: (ByteArray) -> Unit,
  meta: Map<String, String> = emptyMap(),
  private val options: RcStreamOptions = RcStreamOptions(),
  /**
   * Whether [input] keeps typed text: the characters of a [RcRecordedInput.Text] and the codes of
   * keys that typed them. Off, they are withheld (a password typed while recording stays out).
   */
  private val keepText: Boolean = false,
  /**
   * The least time between two recorded moves of one pointer: a drag's moves between are dropped.
   * Its down and up are always kept, so a drag starts and ends where it did.
   */
  private val moveIntervalMicros: Long = 8_000,
) {
  private var offset = 0L
  private var lastMicros = 0L
  private var nextTrack = RcStreamRecordingFormat.RECORDING_TRACK + 1
  private val keyframes = ArrayList<RcStreamRecording.Keyframe>()
  private val assets = HashSet<String>()
  /** Per track, peer and pointer, the time of its last recorded move. */
  private val lastMoves = HashMap<Triple<Int, Long, Int>, Long>()
  private var finished = false

  init {
    write(
      RcStreamRecordingFormat.MAGIC +
        RcStreamWriter().apply { varint(RcStreamRecordingFormat.VERSION.toLong()) }.toByteArray(),
    )
    record(0, RcStreamRecordingFormat.RECORDING_TRACK, metaPayload(meta))
  }

  /** The bytes written so far. */
  public val size: Long
    get() = offset

  /**
   * A new document at [micros], with its own [meta] (its
   * [title][RcStreamRecordingFormat.META_TITLE], [bounds][RcStreamRecordingFormat.META_BOUNDS] …).
   * It is shown from its first version.
   */
  public fun track(micros: Long, meta: Map<String, String> = emptyMap()): Track {
    check(!finished) { "The recording is finished" }
    val track = Track(nextTrack++)
    record(micros, track.id, metaPayload(meta))
    for (message in track.sender.start()) track.downstream(micros, message)
    return track
  }

  /** One document's stream in the recording; see [track]. */
  public inner class Track internal constructor(public val id: Int) {
    private val source = RcStreamSource(options)
    internal val sender = source.connect(oneWay = true)

    /** Whether [end] was called: nothing more can be recorded on it. */
    public var ended: Boolean = false
      private set

    /**
     * [document] is this track's newest version at [micros]; false when it is the one already
     * shown.
     */
    public fun version(micros: Long, document: ByteArray): Boolean {
      checkOpen()
      if (!source.update(RcWireIndex.of(document))) return false
      for (message in sender.pending()) downstream(micros, message)
      return true
    }

    /** The viewer's display for this document changed (a rotation, a resize). */
    public fun display(micros: Long, display: Display) {
      checkOpen()
      record(micros, id, display.encode())
    }

    /** What the viewer did: a tap on one of this document's actions. */
    public fun event(micros: Long, event: Event) {
      checkOpen()
      record(micros, id, event.encode())
    }

    /**
     * What the person did to this document ([RcRecordedInput]), in its coordinates; false for a
     * move dropped as too soon after the last. Changes nothing the recording shows. In a room,
     * [peer] is who did it (0 for the recording's own person).
     */
    public fun input(micros: Long, input: RcRecordedInput, peer: Long = 0L): Boolean {
      checkOpen()
      return recordInput(micros, id, input, peer)
    }

    /**
     * The document goes away at [micros] (`End`, done): it is shown no more. A track not ended is
     * shown until the recording's end.
     */
    public fun end(micros: Long) {
      if (ended) return
      checkOpen()
      source.end()
      for (message in sender.pending()) downstream(micros, message)
      ended = true
    }

    internal fun downstream(micros: Long, message: Downstream) {
      if (message is RcStreamMessage.Document) {
        keyframes += RcStreamRecording.Keyframe(id, micros, offset, message.to)
      }
      record(micros, id, message.encode())
    }

    private fun checkOpen() {
      check(!ended) { "Track $id has ended" }
    }
  }

  /**
   * An image (or any resource) a document names by [url], so the recording plays where the URL is
   * gone. Kept once per URL, for every track; record it before the first version that names it.
   */
  public fun asset(micros: Long, url: String, contentType: String, content: ByteArray) {
    if (!assets.add(url)) return
    record(
      micros,
      RcStreamRecordingFormat.RECORDING_TRACK,
      RcStreamWriter()
        .apply {
          u8(RcStreamRecordingFormat.ASSET)
          string(url)
          string(contentType)
          bytes(content)
        }
        .toByteArray(),
    )
  }

  /**
   * What the person did that went to no document (a hardware back button, a tap outside every
   * document); see [Track.input].
   */
  public fun input(micros: Long, input: RcRecordedInput, peer: Long = 0L): Boolean =
    recordInput(micros, RcStreamRecordingFormat.RECORDING_TRACK, input, peer)

  /**
   * In a room's recording (docs/design/RC_STREAM_ROOMS.md): [peer] joined ([present]) or left the
   * room at [micros], described by [meta].
   */
  public fun peer(
    micros: Long,
    peer: Long,
    present: Boolean,
    meta: Map<String, String> = emptyMap(),
  ) {
    check(!finished) { "The recording is finished" }
    record(
      micros,
      RcStreamRecordingFormat.RECORDING_TRACK,
      RcStreamWriter()
        .apply {
          u8(RcStreamRecordingFormat.PEER)
          u64(peer)
          u8(if (present) 1 else 0)
          meta(meta)
        }
        .toByteArray(),
    )
  }

  private fun recordInput(micros: Long, track: Int, input: RcRecordedInput, peer: Long): Boolean {
    check(!finished) { "The recording is finished" }
    if (input is RcRecordedInput.Pointer) {
      // Each peer's pointers are its own: two peers' first pointers are both 0.
      val key = Triple(track, peer, input.pointer)
      when (input.action) {
        RcRecordedInput.Pointer.MOVE -> {
          val last = lastMoves[key]
          if (last != null && micros - last < moveIntervalMicros) return false
          lastMoves[key] = micros
        }
        RcRecordedInput.Pointer.DOWN -> lastMoves[key] = micros
        else -> lastMoves.remove(key)
      }
    }
    record(micros, track, RcRecordedInput.encode(input, keepText, peer))
    return true
  }

  /** A label at [micros], for a player's timeline. */
  public fun marker(micros: Long, label: String): Unit =
    record(
      micros,
      RcStreamRecordingFormat.RECORDING_TRACK,
      RcStreamWriter()
        .apply {
          u8(RcStreamRecordingFormat.MARKER)
          string(label)
        }
        .toByteArray(),
    )

  /**
   * Ends the recording at [micros] and writes the index, so a player seeks without reading every
   * record. Tracks not ended are shown until [micros]. Nothing can be recorded after.
   */
  public fun finish(micros: Long) {
    if (finished) return
    val indexOffset = offset
    record(
      micros,
      RcStreamRecordingFormat.RECORDING_TRACK,
      RcStreamWriter()
        .apply {
          u8(RcStreamRecordingFormat.INDEX)
          varint(keyframes.size.toLong())
          for (keyframe in keyframes) {
            varint(keyframe.track.toLong())
            varint(keyframe.micros)
            varint(keyframe.offset)
            u64(keyframe.version)
          }
        }
        .toByteArray(),
    )
    write(
      RcStreamWriter().apply { u64(indexOffset) }.toByteArray() +
        RcStreamRecordingFormat.TRAILER_MAGIC,
    )
    finished = true
  }

  private fun metaPayload(meta: Map<String, String>): ByteArray =
    RcStreamWriter()
      .apply {
        u8(RcStreamRecordingFormat.META)
        varint(meta.size.toLong())
        for ((key, value) in meta) {
          string(key)
          string(value)
        }
      }
      .toByteArray()

  private fun record(micros: Long, track: Int, payload: ByteArray) {
    check(!finished) { "The recording is finished" }
    require(micros >= lastMicros) { "Time went back: $micros after $lastMicros" }
    val head =
      RcStreamWriter()
        .apply {
          varint(micros - lastMicros)
          varint(track.toLong())
          varint(payload.size.toLong())
        }
        .toByteArray()
    lastMicros = micros
    write(head + payload)
  }

  private fun write(bytes: ByteArray) {
    sink(bytes)
    offset += bytes.size
  }
}

/**
 * A `.rcrec` recording read back ([read]): its [meta], [assets] and [markers], and its documents'
 * [tracks], each with its stream messages and the document it shows at any time
 * ([Track.versionAt]); [versionsAt] is every document shown at a time.
 */
public class RcStreamRecording
private constructor(
  public val meta: Map<String, String>,
  /** The documents, in the order they opened. */
  public val tracks: List<Track>,
  public val assets: Map<String, Asset>,
  public val markers: List<Timed<String>>,
  /** What the person did that went to no document; each track has its own ([Track.inputs]). */
  public val inputs: List<Timed<RcRecordedInput>>,
  /** In a room's recording, who joined and left, in order. */
  public val peers: List<Timed<Presence>>,
  /** The time of the last record. */
  public val durationMicros: Long,
  /** Whether the file was finished: false for one cut short, played to its last whole record. */
  public val complete: Boolean,
) {
  /**
   * [value] at [micros]. For input in a room's recording, [peer] is who did it; 0 for the
   * recording's own person, and for everything else.
   */
  public data class Timed<out T>(val micros: Long, val value: T, val peer: Long = 0L)

  /** A room peer joined ([present]) or left, described by [meta]. */
  public data class Presence(val peer: Long, val present: Boolean, val meta: Map<String, String>)

  public class Asset(
    public val url: String,
    public val contentType: String,
    public val content: ByteArray,
  )

  /** A whole document of [track] at [micros], at [offset] in the file: where a seek starts. */
  public data class Keyframe(val track: Int, val micros: Long, val offset: Long, val version: Long)

  /**
   * One document's stream: its [meta], its [messages] with their times, and the version it shows at
   * any time ([versionAt]). It is shown from its first version ([startMicros]) until its `End`
   * ([endMicros]), or the recording's end if it has none.
   */
  public class Track
  internal constructor(
    public val id: Int,
    public val meta: Map<String, String>,
    /** Every stream message of this track, in order, with its time: what a player is fed. */
    public val messages: List<Timed<RcStreamMessage>>,
    public val keyframes: List<Keyframe>,
    /** What the person did to this document, with its times: it changes nothing shown. */
    public val inputs: List<Timed<RcRecordedInput>>,
    /** When the track's `End` came: null for one shown until the recording's end. */
    public val endMicros: Long?,
    /** The recording's end: a track with no `End` is shown up to and including it. */
    private val recordingEndMicros: Long,
    private val limits: RcWireLimits,
  ) {
    /** When its first version came: null for a track with none. */
    public val startMicros: Long? =
      messages.firstOrNull { it.value is RcStreamMessage.Document }?.micros

    /** The downstream messages only: what an [RcStreamReceiver] applies. */
    public val downstream: List<Timed<Downstream>>
      get() = messages.mapNotNull { (micros, message) ->
        (message as? Downstream)?.let { Timed(micros, it) }
      }

    /**
     * Whether the track shows a version at [micros]: from its first version until its `End`, or
     * through the recording's end when it has none.
     */
    public fun shownAt(micros: Long): Boolean {
      val start = startMicros ?: return false
      if (micros < start) return false
      return if (endMicros != null) micros < endMicros else micros <= recordingEndMicros
    }

    /**
     * The document shown at [micros] (the last version at or before it), or null where the track
     * shows none: before its first version, and from its end. Applies the keyframe at or before
     * [micros] and the changesets after it.
     */
    public fun versionAt(micros: Long): ByteArray? {
      if (!shownAt(micros)) return null
      val start = messages.indexOfLast { (at, message) ->
        at <= micros && message is RcStreamMessage.Document
      }
      if (start < 0) return null
      val receiver = RcStreamReceiver(limits = limits, decode = false)
      messages
        .firstOrNull { it.value is RcStreamMessage.Start }
        ?.let { receiver.receive(it.value as Downstream) }
      var shown: ByteArray? = null
      for (i in start until messages.size) {
        val (at, message) = messages[i]
        if (at > micros) break
        if (message !is Downstream || message is RcStreamMessage.Start) continue
        val update = receiver.receive(message)
        // One-way, a receiver asks for no resync: a version that did not apply makes none.
        val expected =
          when (message) {
            is RcStreamMessage.Document -> message.to
            is RcStreamMessage.Changeset -> message.to
            else -> null
          }
        if (expected != null) {
          val version = update.version
          require(version != null && version.contentHash64 == expected) {
            "Track $id's ${if (message is RcStreamMessage.Document) "document" else "changeset"} " +
              "at $at µs does not apply"
          }
          shown = version.bytes
        }
      }
      return shown
    }
  }

  /** Every track's keyframes, in the file's order. */
  public val keyframes: List<Keyframe>
    get() = tracks.flatMap { it.keyframes }.sortedBy { it.offset }

  /** The track numbered [id], or null. */
  public fun track(id: Int): Track? = tracks.firstOrNull { it.id == id }

  /** Each document shown at [micros], with its version, in the order the tracks opened. */
  public fun versionsAt(micros: Long): List<Pair<Track, ByteArray>> = tracks.mapNotNull { track ->
    track.versionAt(micros)?.let { track to it }
  }

  public companion object {
    /** Whether [bytes] end, from [from], with exactly the trailer naming the index at [index]. */
    private fun hasTrailer(bytes: ByteArray, from: Int, index: Int): Boolean {
      val magic = RcStreamRecordingFormat.TRAILER_MAGIC
      if (bytes.size - from != 8 + magic.size) return false
      if (RcStreamReader(bytes, from).u64() != index.toLong()) return false
      return bytes.copyOfRange(from + 8, bytes.size).contentEquals(magic)
    }

    /** Reads [bytes]; throws [IllegalArgumentException] for a file that is not a recording. */
    public fun read(bytes: ByteArray, limits: RcWireLimits = RcWireLimits()): RcStreamRecording {
      val magic = RcStreamRecordingFormat.MAGIC
      require(bytes.size >= magic.size && bytes.copyOf(magic.size).contentEquals(magic)) {
        "Not an RC stream recording"
      }
      val r = RcStreamReader(bytes, magic.size)
      val version = r.varint()
      require(version == RcStreamRecordingFormat.VERSION.toLong()) {
        "RC stream recording version $version"
      }

      class Building(val id: Int) {
        val meta = LinkedHashMap<String, String>()
        val messages = ArrayList<Timed<RcStreamMessage>>()
        val keyframes = ArrayList<Keyframe>()
        val inputs = ArrayList<Timed<RcRecordedInput>>()
        var endMicros: Long? = null
      }

      val meta = LinkedHashMap<String, String>()
      val tracks = LinkedHashMap<Int, Building>()
      val assets = LinkedHashMap<String, Asset>()
      val markers = ArrayList<Timed<String>>()
      val inputs = ArrayList<Timed<RcRecordedInput>>()
      val peers = ArrayList<Timed<Presence>>()
      var micros = 0L
      var complete = false
      while (r.remaining > 0) {
        val at = r.position
        val track: Int
        val payload =
          try {
            val delta = r.varint()
            track = r.varint().toInt()
            r.bytes().also { micros += delta }
          } catch (e: IllegalArgumentException) {
            break // Cut short: play what came whole, and end at its time.
          }
        if (payload.isEmpty()) continue
        val building =
          if (track == RcStreamRecordingFormat.RECORDING_TRACK) null
          else tracks.getOrPut(track) { Building(track) }
        when (payload[0].toInt() and 0xff) {
          RcStreamRecordingFormat.META -> {
            val p = RcStreamReader(payload, 1)
            val into = building?.meta ?: meta
            repeat(p.count(2)) { into[p.string()] = p.string() }
          }
          RcStreamRecordingFormat.ASSET -> {
            val p = RcStreamReader(payload, 1)
            val asset = Asset(p.string(), p.string(), p.bytes())
            assets[asset.url] = asset
          }
          RcStreamRecordingFormat.MARKER ->
            markers += Timed(micros, RcStreamReader(payload, 1).string())
          RcStreamRecordingFormat.INPUT -> {
            val (input, peer) = RcRecordedInput.decode(payload) ?: continue
            when {
              building == null -> inputs += Timed(micros, input, peer)
              building.endMicros == null -> building.inputs += Timed(micros, input, peer)
            }
          }
          RcStreamRecordingFormat.PEER -> {
            if (building != null) continue
            val p = RcStreamReader(payload, 1)
            val peer = p.u64()
            val present = p.u8() == 1
            peers += Timed(micros, Presence(peer, present, p.meta()))
          }
          RcStreamRecordingFormat.INDEX -> {
            // Finished only once the trailer after the index is whole and names it: a recorder
            // that stopped between the two left a file cut short, which plays all the same.
            complete = hasTrailer(bytes, r.position, at)
            break
          }
          else -> {
            // A stream message belongs to a document's track; the recording's has none.
            if (building == null || building.endMicros != null) continue
            val message = RcStreamMessage.decode(payload) ?: continue
            if (message is RcStreamMessage.Document) {
              building.keyframes += Keyframe(track, micros, at.toLong(), message.to)
            }
            if (message is RcStreamMessage.End) building.endMicros = micros
            building.messages += Timed(micros, message)
          }
        }
      }
      return RcStreamRecording(
        meta,
        tracks.values.map {
          Track(it.id, it.meta, it.messages, it.keyframes, it.inputs, it.endMicros, micros, limits)
        },
        assets,
        markers,
        inputs,
        peers,
        micros,
        complete,
      )
    }
  }
}
