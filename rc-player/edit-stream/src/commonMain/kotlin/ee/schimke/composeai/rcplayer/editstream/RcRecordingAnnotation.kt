package ee.schimke.composeai.rcplayer.editstream

/**
 * A note drawn over a recording for a while (`.rcrec`'s `Annotation` record,
 * docs/design/RC_STREAM_RECORDING.md): a box, a spotlight, an arrow, a label or a blurred area,
 * from its record's time for [durationMicros]. On a document's track it is in that document's
 * coordinates and moves with it; on the recording's own track, in the recording's pixels. Like
 * input, it changes nothing a player shows of the documents: a player draws it over them, or skips
 * it.
 *
 * [x], [y], [width] and [height] are the area it marks; an [ARROW] points from ([x], [y]) to
 * ([x] + [width], [y] + [height]), and a [LABEL] is anchored at ([x], [y]). [text] is a caption
 * shown beside it (empty for none) and [color] its ARGB colour.
 */
public data class RcRecordingAnnotation(
  val kind: Int,
  val durationMicros: Long,
  val x: Float,
  val y: Float,
  val width: Float,
  val height: Float,
  val color: Int = DEFAULT_COLOR,
  val text: String = "",
) {
  init {
    require(durationMicros >= 0) { "Negative duration $durationMicros" }
  }

  /** When it stops being shown, for one whose record is at [startMicros]. */
  public fun endMicros(startMicros: Long): Long = startMicros + durationMicros

  public companion object {
    /** An outline around the area. */
    public const val BOX: Int = 1

    /** A spotlight: everything outside the area dimmed, the area outlined. */
    public const val HIGHLIGHT: Int = 2

    /** An arrow from the area's top left to its bottom right. */
    public const val ARROW: Int = 3

    /** A caption anchored at the area's top left. */
    public const val LABEL: Int = 4

    /** The area pixelated: what it shows is hidden, for a recording that is to be shared. */
    public const val BLUR: Int = 5

    /** An amber that reads on light and dark documents alike. */
    public const val DEFAULT_COLOR: Int = 0xFFFFB300.toInt()

    /** The kinds by the names a command line gives them. */
    public val KINDS: Map<String, Int> =
      mapOf(
        "box" to BOX,
        "highlight" to HIGHLIGHT,
        "arrow" to ARROW,
        "label" to LABEL,
        "blur" to BLUR,
      )

    internal fun encode(annotation: RcRecordingAnnotation): ByteArray =
      RcStreamWriter()
        .apply {
          u8(RcStreamRecordingFormat.ANNOTATION)
          u8(annotation.kind)
          varint(annotation.durationMicros)
          f32(annotation.x)
          f32(annotation.y)
          f32(annotation.width)
          f32(annotation.height)
          u32(annotation.color)
          string(annotation.text)
        }
        .toByteArray()

    /** The annotation in an `Annotation` record's [payload]; a kind not known is kept as it is. */
    internal fun decode(payload: ByteArray): RcRecordingAnnotation {
      val r = RcStreamReader(payload, 1)
      return RcRecordingAnnotation(
        kind = r.u8(),
        durationMicros = r.varint(),
        x = r.f32(),
        y = r.f32(),
        width = r.f32(),
        height = r.f32(),
        color = r.u32(),
        text = r.string(),
      )
    }
  }
}
