package ee.schimke.composeai.rccreation.bridge

import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import ee.schimke.composeai.rcplayer.editstream.RcStreamOptions
import ee.schimke.composeai.rcplayer.editstream.RcStreamSource

/**
 * What [RcDocumentHost.save] writes: "RCDH", a version byte, then per display a length-prefixed
 * `Display` frame (empty for the host's own, which is first) and a length-prefixed saved stream
 * ([RcStreamSource.save]). Lengths are 4 bytes, big-endian.
 */
internal object RcDocumentHostSaved {
  private const val MAGIC = "RCDH"
  private const val VERSION = 1

  fun write(sources: List<Pair<RcStreamMessage.Display?, RcStreamSource>>): ByteArray {
    val parts = ArrayList<ByteArray>()
    for ((display, source) in sources) {
      parts += display?.encode() ?: ByteArray(0)
      parts += source.save()
    }
    val out = ByteArray(MAGIC.length + 1 + parts.sumOf { 4 + it.size })
    var at = 0
    for (c in MAGIC) out[at++] = c.code.toByte()
    out[at++] = VERSION.toByte()
    for (part in parts) {
      for (shift in intArrayOf(24, 16, 8, 0)) out[at++] = (part.size ushr shift).toByte()
      part.copyInto(out, at)
      at += part.size
    }
    return out
  }

  /**
   * The sources [saved] holds, the host's own first; throws [IllegalArgumentException] for bytes
   * that are not a saved host, or not whole.
   */
  fun read(
    saved: ByteArray,
    options: RcStreamOptions,
  ): List<Pair<RcStreamMessage.Display?, RcStreamSource>> {
    require(
      saved.size > MAGIC.length &&
        MAGIC.indices.all { saved[it] == MAGIC[it].code.toByte() } &&
        saved[MAGIC.length] == VERSION.toByte(),
    ) {
      "Not a saved RC document"
    }
    var at = MAGIC.length + 1
    fun part(): ByteArray {
      require(saved.size - at >= 4) { "A saved RC document is cut short" }
      var size = 0
      repeat(4) { size = (size shl 8) or (saved[at++].toInt() and 0xff) }
      require(size >= 0 && saved.size - at >= size) { "A saved RC document is cut short" }
      return saved.copyOfRange(at, at + size).also { at += size }
    }
    val sources = ArrayList<Pair<RcStreamMessage.Display?, RcStreamSource>>()
    while (at < saved.size) {
      val frame = part()
      val display =
        if (frame.isEmpty()) null
        else
          requireNotNull(RcStreamMessage.decodeUpstream(frame) as? RcStreamMessage.Display) {
            "A saved display is not one"
          }
      require((display == null) == sources.isEmpty()) { "The host's own display is not first" }
      sources += display to RcStreamSource.restore(part(), options)
    }
    require(sources.isNotEmpty()) { "A saved RC document holds no stream" }
    require(sources.all { it.second.stream == sources[0].second.stream }) {
      "A saved RC document holds two streams"
    }
    return sources
  }
}
