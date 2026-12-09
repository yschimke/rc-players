package ee.schimke.composeai.rcplayer.editstream

import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Display
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Downstream
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Event
import ee.schimke.composeai.rcplayer.protocol.RcWireLimits

/**
 * An RC stream recording (`.rcrec`, docs/design/RC_STREAM_RECORDING.md): a stream as one player
 * received it, each message with its time, so it plays back like a video and seeks by its
 * keyframes.
 *
 * ```
 * file    := magic version record* [index trailer]
 * magic   := 89 'R' 'C' 'R' 0D 0A 1A 0A
 * record  := varint micros-since-previous, bytes payload
 * payload := a stream message (Start, Document, Changeset, End, Display, Event), byte for byte
 *          | 0x81 Meta     (count, (string key, string value)*)
 *          | 0x82 Asset    (string url, string contentType, bytes content)
 *          | 0x83 Marker   (string label)
 *          | 0x84 Index    (count, (varint micros, varint offset, u64 version)*)
 * trailer := u64 offset-of-the-index-record, 'R' 'C' 'R' 'I' 'D' 'X' 00 01
 * ```
 *
 * The recorder writes as a one-way sender, so a `Document` (a keyframe) comes at least every
 * [RcStreamOptions.keyframeEvery] versions, and once the changesets since the last outweigh a
 * document; a player seeks by applying the keyframe at or before a time and the changesets after.
 * Records are appended, so a file cut short (the recorder stopped without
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

  public const val META: Int = 0x81
  public const val ASSET: Int = 0x82
  public const val MARKER: Int = 0x83
  public const val INDEX: Int = 0x84

  /** Conventional [RcStreamRecorder] meta keys; any others may be added. */
  public const val META_TITLE: String = "title"
  public const val META_SOURCE: String = "source"
  public const val META_DEVICE: String = "device"
  public const val META_STARTED: String = "startedAt"
}

/**
 * Records a stream to a `.rcrec` file, appending each record to [sink] as it is made: each version
 * the creator renders ([version]), with what the viewer did between ([display], [event], [marker]),
 * and the images its documents name by URL ([asset]). Times are microseconds from the start of the
 * recording and never go back. Not thread-safe.
 */
public class RcStreamRecorder(
  private val sink: (ByteArray) -> Unit,
  meta: Map<String, String> = emptyMap(),
  options: RcStreamOptions = RcStreamOptions(),
) {
  private val source = RcStreamSource(options)
  private val sender = source.connect(oneWay = true)
  private var offset = 0L
  private var lastMicros = 0L
  private val keyframes = ArrayList<RcStreamRecording.Keyframe>()
  private val assets = HashSet<String>()
  private var finished = false

  init {
    write(
      RcStreamRecordingFormat.MAGIC +
        RcStreamWriter()
          .apply {
            varint(RcStreamRecordingFormat.VERSION.toLong())
          }
          .toByteArray(),
    )
    record(
      0,
      RcStreamWriter()
        .apply {
          u8(RcStreamRecordingFormat.META)
          varint(meta.size.toLong())
          for ((key, value) in meta) {
            string(key)
            string(value)
          }
        }
        .toByteArray(),
    )
    for (message in sender.start()) downstream(0, message)
  }

  /** The bytes written so far. */
  public val size: Long
    get() = offset

  /**
   * [document] is the stream's newest version at [micros]; false when it is the one already shown.
   */
  public fun version(micros: Long, document: ByteArray): Boolean {
    check(!finished) { "The recording is finished" }
    if (!source.update(RcWireIndex.of(document))) return false
    for (message in sender.pending()) downstream(micros, message)
    return true
  }

  /**
   * An image (or any resource) a document names by [url], so the recording plays where the URL is
   * gone. Kept once per URL; record it before the first version that names it.
   */
  public fun asset(micros: Long, url: String, contentType: String, content: ByteArray) {
    if (!assets.add(url)) return
    record(
      micros,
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

  /** The viewer's display changed (a rotation, a resize). */
  public fun display(micros: Long, display: Display): Unit = record(micros, display.encode())

  /** What the viewer did: a tap on one of the document's actions. */
  public fun event(micros: Long, event: Event): Unit = record(micros, event.encode())

  /** A label at [micros], for a player's timeline. */
  public fun marker(micros: Long, label: String): Unit =
    record(
      micros,
      RcStreamWriter()
        .apply {
          u8(RcStreamRecordingFormat.MARKER)
          string(label)
        }
        .toByteArray(),
    )

  /**
   * Ends the stream at [micros] (`End`, done: the last version is the final one) and writes the
   * index, so a player seeks without reading every record. Nothing can be recorded after.
   */
  public fun finish(micros: Long) {
    if (finished) return
    source.end()
    for (message in sender.pending()) downstream(micros, message)
    val indexOffset = offset
    record(
      micros,
      RcStreamWriter()
        .apply {
          u8(RcStreamRecordingFormat.INDEX)
          varint(keyframes.size.toLong())
          for (keyframe in keyframes) {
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

  private fun downstream(micros: Long, message: Downstream) {
    if (message is RcStreamMessage.Document) {
      keyframes += RcStreamRecording.Keyframe(maxOf(micros, lastMicros), offset, message.to)
    }
    record(micros, message.encode())
  }

  private fun record(micros: Long, payload: ByteArray) {
    check(!finished) { "The recording is finished" }
    require(micros >= lastMicros) { "Time went back: $micros after $lastMicros" }
    val head =
      RcStreamWriter()
        .apply {
          varint(micros - lastMicros)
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
 * A `.rcrec` recording read back ([read]): its [meta], [assets], [markers] and stream [messages]
 * with their times, and the document at any time ([versionAt]).
 */
public class RcStreamRecording
private constructor(
  public val meta: Map<String, String>,
  /** Every record's stream message, in order, with its time: what a player is fed. */
  public val messages: List<Timed<RcStreamMessage>>,
  public val assets: Map<String, Asset>,
  public val markers: List<Timed<String>>,
  public val keyframes: List<Keyframe>,
  /** The time of the last record. */
  public val durationMicros: Long,
  /** Whether the file was finished: false for one cut short, played to its last whole record. */
  public val complete: Boolean,
  private val limits: RcWireLimits,
) {
  public data class Timed<out T>(val micros: Long, val value: T)

  public class Asset(
    public val url: String,
    public val contentType: String,
    public val content: ByteArray,
  )

  /** A whole document at [micros], at [offset] in the file: where a seek starts. */
  public data class Keyframe(val micros: Long, val offset: Long, val version: Long)

  /** The stream's downstream messages only: what an [RcStreamReceiver] applies. */
  public val downstream: List<Timed<Downstream>>
    get() = messages.mapNotNull { (micros, message) ->
      (message as? Downstream)?.let { Timed(micros, it) }
    }

  /**
   * The document shown at [micros] (the last version at or before it), or null before the first.
   * Applies the keyframe at or before [micros] and the changesets after it.
   */
  public fun versionAt(micros: Long): ByteArray? {
    val start = messages.indexOfLast { (at, message) ->
      at <= micros && message is RcStreamMessage.Document
    }
    if (start < 0) return null
    val receiver = RcStreamReceiver(limits = limits, decode = false)
    messages
      .firstOrNull { it.value is RcStreamMessage.Start }
      ?.let {
        receiver.receive(it.value as Downstream)
      }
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
          "The recording's ${if (message is RcStreamMessage.Document) "document" else "changeset"} " +
            "at $at µs does not apply"
        }
        shown = version.bytes
      }
    }
    return shown
  }

  public companion object {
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
      val meta = LinkedHashMap<String, String>()
      val messages = ArrayList<Timed<RcStreamMessage>>()
      val assets = LinkedHashMap<String, Asset>()
      val markers = ArrayList<Timed<String>>()
      val keyframes = ArrayList<Keyframe>()
      var micros = 0L
      var complete = false
      while (r.remaining > 0) {
        val at = r.position
        val payload =
          try {
            val delta = r.varint()
            r.bytes().also { micros += delta }
          } catch (e: IllegalArgumentException) {
            break // Cut short: play what came whole, and end at its time.
          }
        if (payload.isEmpty()) continue
        when (payload[0].toInt() and 0xff) {
          RcStreamRecordingFormat.META -> {
            val p = RcStreamReader(payload, 1)
            repeat(p.count(2)) { meta[p.string()] = p.string() }
          }
          RcStreamRecordingFormat.ASSET -> {
            val p = RcStreamReader(payload, 1)
            val asset = Asset(p.string(), p.string(), p.bytes())
            assets[asset.url] = asset
          }
          RcStreamRecordingFormat.MARKER ->
            markers += Timed(micros, RcStreamReader(payload, 1).string())
          RcStreamRecordingFormat.INDEX -> {
            complete = true
            break
          }
          else -> {
            val message = RcStreamMessage.decode(payload) ?: continue
            if (message is RcStreamMessage.Document) {
              keyframes += Keyframe(micros, at.toLong(), message.to)
            }
            messages += Timed(micros, message)
          }
        }
      }
      return RcStreamRecording(meta, messages, assets, markers, keyframes, micros, complete, limits)
    }
  }
}
