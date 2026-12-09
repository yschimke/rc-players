package ee.schimke.composeai.rcplayer.editstream

/**
 * What the person did, as a recording keeps it (`.rcrec`'s `Input` record,
 * docs/design/RC_STREAM_RECORDING.md): a pointer, a scroll, a key or typed text, in the coordinates
 * of the document it went to. It says what went on and changes nothing a player shows: a player may
 * draw it (a dot where a tap landed) or skip it, and the simulator may replay it against the app.
 *
 * Typed text is withheld unless the recorder keeps it ([RcStreamRecorder]'s `keepText`): a [Key]
 * that typed a character is kept without its code, and [Text] keeps only its length.
 */
public sealed interface RcRecordedInput {
  /** A pointer ([pointer] for multi-touch) went [action] at ([x], [y]). */
  public data class Pointer(val action: Int, val pointer: Int, val x: Float, val y: Float) :
    RcRecordedInput {
    public companion object {
      public const val DOWN: Int = 1
      public const val MOVE: Int = 2
      public const val UP: Int = 3
      public const val CANCEL: Int = 4
    }
  }

  /** A scroll (a wheel, a rotary crown) of ([dx], [dy]) at ([x], [y]). */
  public data class Scroll(val x: Float, val y: Float, val dx: Float, val dy: Float) :
    RcRecordedInput

  /**
   * A key went [down] or up: [keyCode] is the source's (Android's `KeyEvent` codes from the
   * simulator), [modifiers] its meta state. [typed] says the key typed a character: unless the
   * recorder keeps text, its code is withheld ([KEY_WITHHELD]).
   */
  public data class Key(
    val down: Boolean,
    val keyCode: Int,
    val modifiers: Int = 0,
    val typed: Boolean = false,
  ) : RcRecordedInput

  /** Text committed at once (an input method, a paste): [text] is null when withheld. */
  public data class Text(val text: String?, val length: Int) : RcRecordedInput {
    public constructor(text: String) : this(text, text.length)
  }

  public companion object {
    /** A typed [Key]'s code, as a recording that does not keep text writes it. */
    public const val KEY_WITHHELD: Int = 0

    private const val POINTER_LAST = 4
    private const val SCROLL = 5
    private const val KEY_DOWN = 6
    private const val KEY_UP = 7
    private const val TEXT = 8

    /**
     * The `Input` record's payload for [input], withholding typed text unless [keepText]. In a
     * room, [peer] (who did it) follows the input's fields; a reader that predates it ignores it.
     */
    internal fun encode(input: RcRecordedInput, keepText: Boolean, peer: Long = 0L): ByteArray =
      RcStreamWriter()
        .apply {
          u8(RcStreamRecordingFormat.INPUT)
          when (input) {
            is Pointer -> {
              require(input.action in Pointer.DOWN..POINTER_LAST) {
                "Pointer action ${input.action}"
              }
              u8(input.action)
              varint(input.pointer.toLong())
              f32(input.x)
              f32(input.y)
            }
            is Scroll -> {
              u8(SCROLL)
              f32(input.x)
              f32(input.y)
              f32(input.dx)
              f32(input.dy)
            }
            is Key -> {
              u8(if (input.down) KEY_DOWN else KEY_UP)
              val withheld = input.typed && !keepText
              varint(if (withheld) KEY_WITHHELD.toLong() else input.keyCode.toLong())
              varint(input.modifiers.toLong() and 0xffffffffL)
              u8(if (input.typed) 1 else 0)
            }
            is Text -> {
              u8(TEXT)
              varint(input.length.toLong())
              val text = input.text?.takeIf { keepText }
              u8(if (text != null) 1 else 0)
              if (text != null) string(text)
            }
          }
          if (peer != 0L) u64(peer)
        }
        .toByteArray()

    /**
     * The input in an `Input` record's [payload] and who did it (0 when unsaid), or null for a kind
     * this reader does not know.
     */
    internal fun decode(payload: ByteArray): Pair<RcRecordedInput, Long>? {
      val r = RcStreamReader(payload, 1)
      val input =
        when (val kind = r.u8()) {
          in Pointer.DOWN..POINTER_LAST -> Pointer(kind, r.varint().toInt(), r.f32(), r.f32())
          SCROLL -> Scroll(r.f32(), r.f32(), r.f32(), r.f32())
          KEY_DOWN,
          KEY_UP -> Key(kind == KEY_DOWN, r.varint().toInt(), r.varint().toInt(), r.u8() == 1)
          TEXT -> {
            val length = r.varint().toInt()
            Text(if (r.u8() == 1) r.string() else null, length)
          }
          else -> null
        } ?: return null
      return input to if (r.remaining >= 8) r.u64() else 0L
    }
  }
}
