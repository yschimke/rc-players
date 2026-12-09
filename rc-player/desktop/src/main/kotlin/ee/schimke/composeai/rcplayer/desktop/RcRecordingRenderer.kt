package ee.schimke.composeai.rcplayer.desktop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.Density
import ee.schimke.composeai.rcplayer.compose.LocalRcAnimationClock
import ee.schimke.composeai.rcplayer.compose.RcAnimationClock
import ee.schimke.composeai.rcplayer.compose.RcComposePlayer
import ee.schimke.composeai.rcplayer.compose.RcImageLoader
import ee.schimke.composeai.rcplayer.compose.RcPlayerTheme
import ee.schimke.composeai.rcplayer.editstream.RcRecordedInput
import ee.schimke.composeai.rcplayer.editstream.RcRecordingAnnotation
import ee.schimke.composeai.rcplayer.editstream.RcStreamEvent
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import ee.schimke.composeai.rcplayer.editstream.RcStreamRecording
import ee.schimke.composeai.rcplayer.editstream.RcStreamRecording.Timed
import ee.schimke.composeai.rcplayer.editstream.RcStreamRecordingFormat
import ee.schimke.composeai.rcplayer.editstream.animationMicros
import ee.schimke.composeai.rcplayer.editstream.speeds
import ee.schimke.composeai.rcplayer.protocol.RcBitmapData
import ee.schimke.composeai.rcplayer.protocol.RcDocument
import ee.schimke.composeai.rcplayer.protocol.RcDocumentCodec
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.geom.Area
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import org.jetbrains.skia.Image

/** What a [RcRecordingRenderer] draws over the documents. */
internal data class RcRecordingOverlays(
  /** Taps, drags, scrolls and keys, where and when the person made them. */
  val input: Boolean = true,
  /** The recording's annotations: boxes, spotlights, arrows, labels, blurs. */
  val annotations: Boolean = true,
  /** The documents' events (an action the person fired) and display changes, as toasts. */
  val events: Boolean = true,
  /** The latest marker, as a chapter title. */
  val markers: Boolean = true,
  /** The time, in the bottom corner. */
  val timecode: Boolean = false,
)

/**
 * Draws a `.rcrec` recording at any time: each document shown then, played by the CMP player in a
 * headless scene of its own at its bounds, stacked by `z`, with [overlays] over them, cropped to
 * the recording's viewport (or [viewport]). Frames are meant to be asked for in time order, as a
 * video does: each document's scene runs on, so its animations play, and a seek back restarts
 * nothing but costs nothing either.
 */
internal class RcRecordingRenderer(
  private val recording: RcStreamRecording,
  private val overlays: RcRecordingOverlays = RcRecordingOverlays(),
  viewport: Rectangle? = null,
  private val theme: RcPlayerTheme = RcPlayerTheme.Light,
  private val background: Color = Color(0x20, 0x21, 0x24),
) : AutoCloseable {
  private val tracks = recording.tracks.map { TrackView(it) }.filter { it.versions.isNotEmpty() }

  /** The recording's pixels: every track's bounds, or the largest document for tracks without. */
  val canvas: Rectangle =
    tracks
      .fold(Rectangle(0, 0, 0, 0)) { all, track -> all.union(track.bounds) }
      .also {
        if (it.width <= 0 || it.height <= 0) it.setSize(DEFAULT_WIDTH, DEFAULT_HEIGHT)
      }

  /** What is shown of [canvas]: [viewport], the recording's own, or all of it. */
  val viewport: Rectangle =
    (viewport ?: parseRect(recording.meta[RcStreamRecordingFormat.META_VIEWPORT]) ?: canvas)
      .intersection(canvas)
      .also { require(!it.isEmpty) { "The viewport is outside the recording" } }

  private val images = RcRecordingImages(recording.assets)

  /** Where the recording was slowed or sped up: its documents' animations follow. */
  private val speeds = recording.speeds

  /** The frame at [micros], [viewport] of the recording. */
  fun frame(micros: Long): BufferedImage {
    val image = BufferedImage(canvas.width, canvas.height, BufferedImage.TYPE_INT_RGB)
    val g = image.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
    g.color = background
    g.fillRect(0, 0, canvas.width, canvas.height)
    val shown = tracks.filter { it.track.shownAt(micros) }.sortedBy { it.z }
    for (track in shown) {
      g.drawImage(track.render(micros), track.bounds.x, track.bounds.y, null)
      if (overlays.annotations) {
        drawAnnotations(g, image, track.track.annotations, micros, track.bounds)
      }
    }
    if (overlays.annotations) drawAnnotations(g, image, recording.annotations, micros, canvas)
    if (overlays.input) {
      for (track in shown) drawInput(g, track.track.inputs, micros, track.bounds)
      drawInput(g, recording.inputs, micros, canvas)
    }
    val toasts = ArrayList<String>()
    // A document's events outlive it: a tap that closes a dialog still says what it did.
    if (overlays.events) for (track in tracks) toasts += track.toasts(micros)
    if (overlays.input) {
      for (track in shown) toasts += keyToasts(track.track.inputs, micros)
      toasts += keyToasts(recording.inputs, micros)
    }
    drawToasts(g, toasts)
    if (overlays.markers) drawMarker(g, micros)
    if (overlays.timecode) drawTimecode(g, micros)
    g.dispose()
    return if (viewport == canvas) image
    else image.getSubimage(viewport.x, viewport.y, viewport.width, viewport.height)
  }

  override fun close() {
    tracks.forEach { it.close() }
  }

  /** One document: its versions, where it is shown, and a scene that plays it. */
  private inner class TrackView(val track: RcStreamRecording.Track) : AutoCloseable {
    val versions: List<Timed<ByteArray>> = track.versions()
    private val first: RcDocument? = versions.firstOrNull()?.let { decode(it.value) }
    val bounds: Rectangle =
      parseRect(track.meta[RcStreamRecordingFormat.META_BOUNDS])
        ?: Rectangle(
          0,
          0,
          first?.header?.width?.takeIf { it > 0 } ?: DEFAULT_WIDTH,
          first?.header?.height?.takeIf { it > 0 } ?: DEFAULT_HEIGHT,
        )
    val z: Int = track.meta[RcStreamRecordingFormat.META_Z]?.toIntOrNull() ?: 0

    private val document = mutableStateOf<RcDocument?>(null)
    private var shownIndex = -1
    private var lastNanos = 0L
    /**
     * The document's animation time, the recording's time since the track's first version, at the
     * recording's [speeds]: the player would otherwise count from its first frame, so a frame asked
     * for at 5 s alone would show its animations at 0 rather than as a video's frame there does.
     */
    // Snapshot state: the player reads it while composing a layout, which only a change it can
    // observe recomposes.
    private val animationSeconds = mutableFloatStateOf(0f)
    private val clock = RcAnimationClock { animationSeconds.floatValue }
    private val scene: ImageComposeScene by lazy {
      ImageComposeScene(
        width = bounds.width,
        height = bounds.height,
        density = Density(first?.header?.density?.takeIf { it > 0f } ?: 1f),
      ) {
        CompositionLocalProvider(LocalRcAnimationClock provides clock) {
          document.value?.let {
            RcComposePlayer(it, images, Modifier.fillMaxSize(), theme = theme)
          }
        }
      }
    }

    fun render(micros: Long): BufferedImage {
      val index = versions.indexOfLast { it.micros <= micros }.coerceAtLeast(0)
      // A scene's clock only goes forward; a seek back keeps it running from where it was.
      // The scene's own clock (layout and visibility transitions) runs at the recording's speeds
      // too, so every animation of a slowed stretch slows alike.
      val animationMicros = speeds.animationMicros(track.startMicros ?: 0, micros)
      val nanos = max(lastNanos + 1, animationMicros * 1_000)
      lastNanos = nanos
      animationSeconds.floatValue = animationMicros / 1_000_000f
      if (index != shownIndex) document.value = decode(versions[index].value)
      // Every frame, so the new time reaches the composition as well as a new version does.
      Snapshot.sendApplyNotifications()
      if (index != shownIndex) {
        // The first pass composes and lays out; text measured in the draw needs the second.
        scene.render(nanos)
        shownIndex = index
        lastNanos = nanos + 1
      }
      return scene.render(lastNanos).toBufferedImage()
    }

    /** The events and display changes of the last [TOAST_MICROS]. */
    fun toasts(micros: Long): List<String> =
      track.messages
        .filter { it.micros in (micros - TOAST_MICROS)..micros }
        .mapNotNull { (_, message) ->
          when (message) {
            is RcStreamMessage.Event -> "⚡ ${describe(message.event)}"
            is RcStreamMessage.Display -> "⟳ Display ${message.widthPx}×${message.heightPx}"
            else -> null
          }
        }

    override fun close() {
      if (shownIndex >= 0) scene.close()
    }
  }

  private fun drawAnnotations(
    g: Graphics2D,
    image: BufferedImage,
    annotations: List<Timed<RcRecordingAnnotation>>,
    micros: Long,
    origin: Rectangle,
  ) {
    for ((at, annotation) in annotations) {
      val end = annotation.endMicros(at)
      if (micros < at || micros > end) continue
      // A short fade in and out, so a note does not blink.
      val alpha =
        min(1f, min((micros - at + 1).toFloat(), (end - micros + 1).toFloat()) / FADE_MICROS)
          .coerceIn(0.15f, 1f)
      val area =
        Rectangle(
          (origin.x + annotation.x).roundToInt(),
          (origin.y + annotation.y).roundToInt(),
          annotation.width.roundToInt(),
          annotation.height.roundToInt(),
        )
      val color = Color(annotation.color, true)
      val stroke = withAlpha(color, alpha)
      g.stroke = BasicStroke(4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
      when (annotation.kind) {
        RcRecordingAnnotation.HIGHLIGHT -> {
          val dim = Area(origin)
          dim.subtract(
            Area(
              RoundRectangle2D.Float(
                area.x.toFloat(),
                area.y.toFloat(),
                area.width.toFloat(),
                area.height.toFloat(),
                16f,
                16f,
              ),
            ),
          )
          g.color = Color(0f, 0f, 0f, 0.55f * alpha)
          g.fill(dim)
          g.color = stroke
          g.draw(
            RoundRectangle2D.Float(
              area.x.toFloat(),
              area.y.toFloat(),
              area.width.toFloat(),
              area.height.toFloat(),
              16f,
              16f,
            ),
          )
          caption(g, annotation.text, area.x, area.y + area.height + 8, color, alpha)
        }
        RcRecordingAnnotation.ARROW -> {
          val x1 = area.x.toDouble()
          val y1 = area.y.toDouble()
          val x2 = (area.x + area.width).toDouble()
          val y2 = (area.y + area.height).toDouble()
          g.color = stroke
          g.stroke = BasicStroke(5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
          g.draw(java.awt.geom.Line2D.Double(x1, y1, x2, y2))
          val angle = atan2(y2 - y1, x2 - x1)
          val head = Path2D.Double()
          head.moveTo(x2, y2)
          head.lineTo(x2 - 18 * cos(angle - 0.45), y2 - 18 * sin(angle - 0.45))
          head.lineTo(x2 - 18 * cos(angle + 0.45), y2 - 18 * sin(angle + 0.45))
          head.closePath()
          g.fill(head)
          caption(g, annotation.text, area.x - 8, area.y - 36, color, alpha)
        }
        RcRecordingAnnotation.LABEL -> caption(g, annotation.text, area.x, area.y, color, alpha)
        RcRecordingAnnotation.BLUR -> pixelate(image, area.intersection(origin))
        else -> {
          g.color = stroke
          g.drawRoundRect(area.x, area.y, area.width, area.height, 12, 12)
          caption(g, annotation.text, area.x, area.y + area.height + 8, color, alpha)
        }
      }
    }
  }

  /** Hides what [area] shows: blocks of the average colour, too coarse to read. */
  private fun pixelate(image: BufferedImage, area: Rectangle) {
    if (area.isEmpty) return
    val block = max(8, min(area.width, area.height) / 6)
    for (by in area.y until area.y + area.height step block) {
      for (bx in area.x until area.x + area.width step block) {
        val w = min(block, area.x + area.width - bx)
        val h = min(block, area.y + area.height - by)
        var r = 0L
        var gr = 0L
        var b = 0L
        for (y in by until by + h) for (x in bx until bx + w) {
          val rgb = image.getRGB(x, y)
          r += (rgb shr 16) and 0xff
          gr += (rgb shr 8) and 0xff
          b += rgb and 0xff
        }
        val n = (w * h).toLong()
        val average = ((r / n).toInt() shl 16) or ((gr / n).toInt() shl 8) or (b / n).toInt()
        for (y in by until by + h) for (x in bx until bx + w) image.setRGB(x, y, average)
      }
    }
  }

  /** Each pointer held down as a dot with its recent trail, and a ring where it went down or up. */
  private fun drawInput(
    g: Graphics2D,
    inputs: List<Timed<RcRecordedInput>>,
    micros: Long,
    origin: Rectangle,
  ) {
    val held = HashMap<Int, MutableList<Timed<RcRecordedInput.Pointer>>>()
    for (timed in inputs) {
      if (timed.micros > micros) break
      val (at, input) = timed
      when (input) {
        is RcRecordedInput.Pointer -> {
          val point = Timed(at, input)
          when (input.action) {
            RcRecordedInput.Pointer.DOWN -> held[input.pointer] = mutableListOf(point)
            RcRecordedInput.Pointer.MOVE -> held[input.pointer]?.add(point)
            else -> held.remove(input.pointer)
          }
          if (
            input.action == RcRecordedInput.Pointer.DOWN ||
              input.action == RcRecordedInput.Pointer.UP
          ) {
            ring(g, origin, input.x, input.y, micros - at, down = input.action == 1)
          }
        }
        is RcRecordedInput.Scroll -> {
          val age = micros - at
          if (age <= RING_MICROS * 2) scrollArrow(g, origin, input, age)
        }
        else -> {}
      }
    }
    for (path in held.values) {
      val trail = path.filter { micros - it.micros <= TRAIL_MICROS }.ifEmpty { listOf(path.last()) }
      if (trail.size > 1) {
        g.stroke = BasicStroke(6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        g.color = withAlpha(TOUCH, 0.45f)
        val line = Path2D.Float()
        line.moveTo(origin.x + trail[0].value.x, origin.y + trail[0].value.y)
        for (p in trail.drop(1)) line.lineTo(origin.x + p.value.x, origin.y + p.value.y)
        g.draw(line)
      }
      val last = path.last().value
      dot(g, origin.x + last.x, origin.y + last.y)
    }
  }

  private fun dot(g: Graphics2D, x: Float, y: Float) {
    g.color = withAlpha(Color.WHITE, 0.55f)
    g.fill(Ellipse2D.Float(x - TOUCH_RADIUS, y - TOUCH_RADIUS, TOUCH_RADIUS * 2, TOUCH_RADIUS * 2))
    g.stroke = BasicStroke(3f)
    g.color = TOUCH
    g.draw(Ellipse2D.Float(x - TOUCH_RADIUS, y - TOUCH_RADIUS, TOUCH_RADIUS * 2, TOUCH_RADIUS * 2))
  }

  /** A ring spreading from where a pointer went down (or up) and fading, [age] after. */
  private fun ring(g: Graphics2D, origin: Rectangle, x: Float, y: Float, age: Long, down: Boolean) {
    if (age < 0 || age > RING_MICROS) return
    val progress = age.toFloat() / RING_MICROS
    val radius = TOUCH_RADIUS * (if (down) 1f + progress * 1.6f else 1f + progress)
    g.stroke = BasicStroke(if (down) 4f else 2f)
    g.color = withAlpha(TOUCH, 1f - progress)
    g.draw(Ellipse2D.Float(origin.x + x - radius, origin.y + y - radius, radius * 2, radius * 2))
  }

  private fun scrollArrow(
    g: Graphics2D,
    origin: Rectangle,
    scroll: RcRecordedInput.Scroll,
    age: Long,
  ) {
    val length = hypot(scroll.dx, scroll.dy)
    if (length == 0f) return
    val alpha = 1f - age.toFloat() / (RING_MICROS * 2)
    val x = origin.x + scroll.x
    val y = origin.y + scroll.y
    val ux = scroll.dx / length
    val uy = scroll.dy / length
    g.color = withAlpha(TOUCH, alpha)
    g.stroke = BasicStroke(5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
    g.draw(java.awt.geom.Line2D.Float(x, y, x + ux * 48, y + uy * 48))
    g.fill(Ellipse2D.Float(x - 6, y - 6, 12f, 12f))
  }

  private fun keyToasts(inputs: List<Timed<RcRecordedInput>>, micros: Long): List<String> =
    inputs
      .filter { it.micros in (micros - TOAST_MICROS)..micros }
      .mapNotNull { (_, input) ->
        when (input) {
          is RcRecordedInput.Key -> if (input.down) "⌨ ${keyName(input)}" else null
          is RcRecordedInput.Text ->
            if (input.text != null) "⌨ “${input.text}”"
            else "⌨ ${input.length} characters typed (withheld)"
          else -> null
        }
      }

  private fun drawToasts(g: Graphics2D, toasts: List<String>) {
    // Over the bottom of what is shown, so a crop keeps them.
    var y = viewport.y + viewport.height - 24
    for (text in toasts.distinct().takeLast(4).reversed()) {
      y -=
        pill(g, text, viewportLeft() + 16, y, Color(0x30, 0x30, 0x30), Color.WHITE, bottom = true)
      y -= 8
    }
  }

  private fun drawMarker(g: Graphics2D, micros: Long) {
    val marker = recording.markers.lastOrNull { it.micros <= micros } ?: return
    if (micros - marker.micros > MARKER_MICROS) return
    val text = "▶ ${marker.value}"
    g.font = PILL_FONT
    val width = g.fontMetrics.stringWidth(text) + 20
    pill(g, text, viewport.x + (viewport.width - width) / 2, viewport.y + 12, TOUCH, Color.WHITE)
  }

  private fun drawTimecode(g: Graphics2D, micros: Long) {
    val text = formatMicros(micros)
    g.font = Font(Font.MONOSPACED, Font.BOLD, 16)
    val width = g.fontMetrics.stringWidth(text) + 16
    pill(
      g,
      text,
      viewport.x + viewport.width - width - 12,
      viewport.y + viewport.height - 12,
      Color(0, 0, 0, 160),
      Color.WHITE,
      bottom = true,
      font = g.font,
    )
  }

  private fun viewportLeft() = viewport.x

  /** A rounded caption at ([x], [y]) (its bottom when [bottom]); returns its height. */
  private fun pill(
    g: Graphics2D,
    text: String,
    x: Int,
    y: Int,
    fill: Color,
    ink: Color,
    bottom: Boolean = false,
    font: Font = PILL_FONT,
  ): Int {
    g.font = font
    val metrics = g.fontMetrics
    val width = metrics.stringWidth(text) + 20
    val height = metrics.height + 10
    val top = if (bottom) y - height else y
    g.color = fill
    g.fillRoundRect(x, top, width, height, height, height)
    g.color = ink
    g.drawString(text, x + 10, top + 5 + metrics.ascent)
    return height
  }

  private fun caption(g: Graphics2D, text: String, x: Int, y: Int, color: Color, alpha: Float) {
    if (text.isEmpty()) return
    val composite = g.composite
    g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, alpha)
    val ink = if (luminance(color) > 0.55) Color.BLACK else Color.WHITE
    pill(g, text, x, y, color, ink)
    g.composite = composite
  }

  internal companion object {
    const val DEFAULT_WIDTH = 360
    const val DEFAULT_HEIGHT = 640
    private const val FADE_MICROS = 150_000f
    private const val RING_MICROS = 350_000L
    private const val TRAIL_MICROS = 350_000L
    private const val TOAST_MICROS = 1_200_000L
    private const val MARKER_MICROS = 2_000_000L
    private const val TOUCH_RADIUS = 18f
    private val TOUCH = Color(0x1A, 0x73, 0xE8)
    private val PILL_FONT = Font(Font.SANS_SERIF, Font.BOLD, 16)

    fun parseRect(value: String?): Rectangle? {
      val parts = value?.split(',')?.map { it.trim().toFloatOrNull() ?: return null } ?: return null
      if (parts.size != 4) return null
      return Rectangle(
        parts[0].roundToInt(),
        parts[1].roundToInt(),
        parts[2].roundToInt(),
        parts[3].roundToInt(),
      )
    }

    fun formatMicros(micros: Long): String {
      val centis = micros / 10_000
      return "%02d:%02d.%02d".format(centis / 6000, centis / 100 % 60, centis % 100)
    }

    private fun decode(bytes: ByteArray): RcDocument = RcDocumentCodec.decode(bytes)

    private fun withAlpha(color: Color, alpha: Float) =
      Color(color.red, color.green, color.blue, (alpha.coerceIn(0f, 1f) * color.alpha).toInt())

    private fun luminance(color: Color) =
      (0.2126 * color.red + 0.7152 * color.green + 0.0722 * color.blue) / 255

    private fun describe(event: RcStreamEvent): String =
      when (event) {
        is RcStreamEvent.HostAction -> "Action ${event.actionId}"
        is RcStreamEvent.HostActionMetadata -> "Action ${event.actionId} (${event.metadata})"
        is RcStreamEvent.HostNamedAction -> "Action “${event.name}”"
      }

    /** Android's key codes, as the simulator records them, for the keys worth naming. */
    private fun keyName(key: RcRecordedInput.Key): String =
      when (key.keyCode) {
        RcRecordedInput.KEY_WITHHELD -> if (key.typed) "A key (withheld)" else "Key"
        3 -> "Home"
        4 -> "Back"
        19 -> "Up"
        20 -> "Down"
        21 -> "Left"
        22 -> "Right"
        23 -> "Centre"
        61 -> "Tab"
        62 -> "Space"
        66 -> "Enter"
        67 -> "Delete"
        111 -> "Escape"
        in 29..54 -> ('A' + (key.keyCode - 29)).toString()
        in 7..16 -> ('0' + (key.keyCode - 7)).toString()
        else -> "Key ${key.keyCode}"
      }

    private fun Image.toBufferedImage(): BufferedImage = toComposeImageBitmap().toAwtImage()
  }
}

/**
 * The images a recording carries ([RcStreamRecording.assets]), by the URL its documents name them
 * with: a recording plays where the URLs are gone. A URL it does not carry stays blank.
 */
private class RcRecordingImages(assets: Map<String, RcStreamRecording.Asset>) : RcImageLoader {
  private val images: Map<String, ImageBitmap> =
    assets
      .mapNotNull { (url, asset) ->
        runCatching { url to Image.makeFromEncoded(asset.content).toComposeImageBitmap() }
          .getOrNull()
      }
      .toMap()

  override fun cached(bitmap: RcBitmapData): ImageBitmap? =
    images[bitmap.data.decodeToString().trim()]

  override suspend fun load(bitmap: RcBitmapData): ImageBitmap? = cached(bitmap)
}
