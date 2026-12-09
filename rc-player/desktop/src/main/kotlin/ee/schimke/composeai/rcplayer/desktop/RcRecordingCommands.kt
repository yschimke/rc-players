package ee.schimke.composeai.rcplayer.desktop

import ee.schimke.composeai.rcplayer.editstream.RcRecordedInput
import ee.schimke.composeai.rcplayer.editstream.RcRecordingAnnotation
import ee.schimke.composeai.rcplayer.editstream.RcRecordingEditor
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import ee.schimke.composeai.rcplayer.editstream.RcStreamRecording
import ee.schimke.composeai.rcplayer.editstream.RcStreamRecordingFormat
import ee.schimke.composeai.rcplayer.editstream.concat
import ee.schimke.composeai.rcplayer.editstream.edit
import java.awt.Color
import java.awt.Font
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal const val RCREC_USAGE =
  """       remote-compose-player --rcrec info <in.rcrec>                  what a recording holds
       remote-compose-player --rcrec demo <out.rcrec>                 write a recording to try these on
       remote-compose-player --rcrec trim <in> <out> <from> [to]      keep a window of it
       remote-compose-player --rcrec squeeze <in> <out> <max-gap>     cut every wait down to max-gap
       remote-compose-player --rcrec slowmo <in> <out> <from> <to> [times-slower]
                                                                      replay a moment slower (default 4)
       remote-compose-player --rcrec split <in> <dir> [track]         each document as a recording of its own,
                                                                      for its time on screen
       remote-compose-player --rcrec concat <out> <in>... [--gap t]   recordings one after another
       remote-compose-player --rcrec redact <in> <out> [--drop-input] withhold typed text, or drop all input
       remote-compose-player --rcrec crop <in> <out> <l,t,w,h>        show only part of it (its viewport)
       remote-compose-player --rcrec annotate <in> <out> <note>...    add notes and markers:
           --add kind=box|highlight|arrow|label|blur at=<time> for=<time> rect=<x,y,w,h>
                 [track=<n>] [color=#rrggbb] [text=<caption>]
           --marker at=<time> text=<label>
       remote-compose-player --rcrec frame <in> <time> <out.png> [render options]
       remote-compose-player --rcrec sheet <in> <out.png> [--frames n] [--width px] [render options]
       remote-compose-player --rcrec video <in> <out.mp4|.webm|.gif|dir/> [--fps n] [--scale f]
                                           [--speed f] [render options]
       remote-compose-player --rcrec extract <in> <time> <dir>        each document shown then, as .rc
           render options: --no-input --no-annotations --no-events --no-markers --timecode
                           --crop <l,t,w,h>
           times: 1.5 or 1.5s, 1500ms, 00:01.5"""

/**
 * `--rcrec`: tools for `.rcrec` recordings (docs/design/RC_STREAM_RECORDING.md). The edits (`trim`,
 * `squeeze`, `redact`, `crop`, `annotate`) write a new recording through [RcStreamRecording.edit];
 * `frame`, `sheet` and `video` draw one with [RcRecordingRenderer], `video` through `ffmpeg` on the
 * PATH. Every time is the source recording's.
 */
internal fun rcrecCommand(args: List<String>): Int {
  val command = args.firstOrNull()
  val rest = args.drop(1)
  return try {
    when (command) {
      "info" -> info(rest)
      "demo" -> demo(rest)
      "trim" -> edit(rest, 3..4) { trim(parseTime(it[2]), it.getOrNull(3)?.let(::parseTime)) }
      "squeeze" -> edit(rest, 3..3) { squeezeIdle(parseTime(it[2])) }
      "slowmo" ->
        edit(rest, 4..5) {
          val slower =
            it.getOrNull(4)?.let { text ->
              text.removeSuffix("x").toDoubleOrNull()?.takeIf { it > 0 }
                ?: throw UsageException("Not a factor: $text")
            } ?: 4.0
          speed(parseTime(it[2]), parseTime(it[3]), 1 / slower)
        }
      "split" -> split(rest)
      "concat" -> concat(rest)
      "redact" ->
        edit(rest, 2..3) {
          when (it.getOrNull(2)) {
            null -> withholdText()
            "--drop-input" -> dropInput()
            else -> throw UsageException("redact takes --drop-input or nothing")
          }
        }
      "crop" ->
        edit(rest, 3..3) {
          val r = parseRect(it[2])
          crop(r.x, r.y, r.width, r.height)
        }
      "annotate" -> edit(rest, 3..Int.MAX_VALUE) { parseNotes(it.drop(2)) }
      "frame" -> frame(rest)
      "sheet" -> sheet(rest)
      "video" -> video(rest)
      "extract" -> extract(rest)
      else -> throw UsageException("Unknown --rcrec command: ${command ?: "(none)"}")
    }
  } catch (e: UsageException) {
    System.err.println(e.message)
    System.err.println(RCREC_USAGE)
    2
  } catch (e: IllegalArgumentException) {
    System.err.println(e.message ?: e.toString())
    1
  }
}

private class UsageException(message: String) : Exception(message)

private fun read(path: String): RcStreamRecording {
  val bytes =
    try {
      File(path).readBytes()
    } catch (e: Exception) {
      throw IllegalArgumentException("Could not read $path: ${e.message ?: e}")
    }
  return RcStreamRecording.read(bytes)
}

private fun write(path: String, bytes: ByteArray) {
  File(path).apply {
    absoluteFile.parentFile?.mkdirs()
    writeBytes(bytes)
  }
}

private fun info(args: List<String>): Int {
  if (args.size != 1) throw UsageException("info takes one recording")
  val file = File(args[0])
  val recording = read(args[0])
  print(describe(recording, file.length()))
  return 0
}

/** What [recording] holds, as text: its meta, each document's versions and input, its markers. */
internal fun describe(recording: RcStreamRecording, size: Long): String = buildString {
  appendLine(
    "${recording.meta[RcStreamRecordingFormat.META_TITLE] ?: "(untitled)"}: " +
      "${RcRecordingRenderer.formatMicros(recording.durationMicros)}, $size bytes" +
      if (recording.complete) "" else " (cut short: no index)",
  )
  for ((key, value) in recording.meta) {
    if (key != RcStreamRecordingFormat.META_TITLE) appendLine("  $key: $value")
  }
  if (recording.assets.isNotEmpty()) {
    appendLine(
      "  assets: ${recording.assets.size}, " +
        "${recording.assets.values.sumOf { it.content.size }} bytes",
    )
  }
  for (track in recording.tracks) {
    val documents = track.messages.count { it.value is RcStreamMessage.Document }
    val changesets = track.messages.count { it.value is RcStreamMessage.Changeset }
    val start = track.startMicros?.let(RcRecordingRenderer::formatMicros) ?: "never"
    val end = track.endMicros?.let(RcRecordingRenderer::formatMicros) ?: "the end"
    appendLine(
      "track ${track.id} \"${track.meta[RcStreamRecordingFormat.META_TITLE] ?: ""}\": " +
        "shown $start to $end, ${documents + changesets} versions " +
        "($documents keyframes, $changesets changesets)",
    )
    for ((key, value) in track.meta) {
      if (key != RcStreamRecordingFormat.META_TITLE) appendLine("  $key: $value")
    }
    describeInputs(track.inputs)?.let { appendLine("  input: $it") }
    val events = track.messages.count { it.value is RcStreamMessage.Event }
    val displays = track.messages.count { it.value is RcStreamMessage.Display }
    if (events + displays > 0) appendLine("  events: $events, display changes: $displays")
    if (track.annotations.isNotEmpty()) appendLine("  annotations: ${track.annotations.size}")
  }
  describeInputs(recording.inputs)?.let { appendLine("input to no document: $it") }
  if (recording.annotations.isNotEmpty()) {
    appendLine("annotations: ${recording.annotations.size}")
  }
  for ((micros, label) in recording.markers) {
    appendLine("marker ${RcRecordingRenderer.formatMicros(micros)} $label")
  }
}

private fun describeInputs(inputs: List<RcStreamRecording.Timed<RcRecordedInput>>): String? {
  if (inputs.isEmpty()) return null
  val taps = inputs.count {
    (it.value as? RcRecordedInput.Pointer)?.action == RcRecordedInput.Pointer.DOWN
  }
  val moves = inputs.count {
    (it.value as? RcRecordedInput.Pointer)?.action == RcRecordedInput.Pointer.MOVE
  }
  val scrolls = inputs.count { it.value is RcRecordedInput.Scroll }
  val keys = inputs.count { (it.value as? RcRecordedInput.Key)?.down == true }
  val texts = inputs.count { it.value is RcRecordedInput.Text }
  val withheld = inputs.count {
    val v = it.value
    (v is RcRecordedInput.Text && v.text == null) ||
      (v is RcRecordedInput.Key && v.down && v.typed && v.keyCode == 0)
  }
  return listOfNotNull(
      "$taps presses".takeIf { taps > 0 },
      "$moves moves".takeIf { moves > 0 },
      "$scrolls scrolls".takeIf { scrolls > 0 },
      "$keys keys".takeIf { keys > 0 },
      "$texts texts".takeIf { texts > 0 },
      "$withheld withheld".takeIf { withheld > 0 },
    )
    .joinToString(", ")
}

private fun demo(args: List<String>): Int {
  if (args.size != 1) throw UsageException("demo takes the file to write")
  val bytes = RcRecordingDemo.record()
  write(args[0], bytes)
  println("${args[0]}: ${bytes.size} bytes")
  return 0
}

/**
 * Each document (or the one numbered [track]) as a recording of its own, in [dir], from when it
 * opened to when it ended.
 */
private fun split(args: List<String>): Int {
  if (args.size !in 2..3) throw UsageException("split takes <in> <dir> [track]")
  val recording = read(args[0])
  val only = args.getOrNull(2)?.let { it.toIntOrNull() ?: throw UsageException("Not a track: $it") }
  val tracks = recording.tracks.filter { only == null || it.id == only }
  require(tracks.isNotEmpty()) { "No track $only: there are ${recording.tracks.map { it.id }}" }
  val dir = File(args[1]).apply { mkdirs() }
  for (track in tracks) {
    val title = track.meta[RcStreamRecordingFormat.META_TITLE]
    val bytes = recording.edit {
      onlyTrack(track.id)
      // Its own time on screen: a dialog's recording is the dialog, not the screen's wait for it.
      track.startMicros?.let { trim(minOf(it, track.messages.first().micros), track.endMicros) }
      title?.let { meta(RcStreamRecordingFormat.META_TITLE, it) }
    }
    val slug = title?.lowercase()?.replace(Regex("[^a-z0-9]+"), "-")?.trim('-')
    val file = File(dir, "track-${track.id}${slug?.let { "-$it" } ?: ""}.rcrec")
    file.writeBytes(bytes)
    val split = RcStreamRecording.read(bytes)
    println(
      "${file.path}: ${RcRecordingRenderer.formatMicros(split.durationMicros)}, ${bytes.size} bytes",
    )
  }
  return 0
}

/** The recordings after [args]'s first, one after another, to its first. */
private fun concat(args: List<String>): Int {
  val gapAt = args.indexOf("--gap")
  val gap =
    if (gapAt >= 0)
      parseTime(args.getOrNull(gapAt + 1) ?: throw UsageException("--gap needs a time"))
    else 0
  val files = if (gapAt >= 0) args.take(gapAt) + args.drop(gapAt + 2) else args
  if (files.size < 3) throw UsageException("concat takes <out> and two or more recordings")
  val bytes = RcStreamRecording.concat(files.drop(1).map(::read), gap)
  write(files[0], bytes)
  val joined = RcStreamRecording.read(bytes)
  println(
    "${files[0]}: ${RcRecordingRenderer.formatMicros(joined.durationMicros)}, " +
      "${joined.tracks.size} tracks, ${bytes.size} bytes",
  )
  return 0
}

private fun edit(
  args: List<String>,
  arity: IntRange,
  block: RcRecordingEditor.(List<String>) -> Unit,
): Int {
  if (args.size !in arity) throw UsageException("Expected <in> <out> and its arguments")
  val recording = read(args[0])
  val bytes = recording.edit { block(args) }
  write(args[1], bytes)
  val edited = RcStreamRecording.read(bytes)
  println(
    "${args[1]}: ${RcRecordingRenderer.formatMicros(edited.durationMicros)}, " +
      "${edited.tracks.size} tracks, ${bytes.size} bytes",
  )
  return 0
}

/** `--add key=value…` and `--marker key=value…`, each up to the next flag. */
private fun RcRecordingEditor.parseNotes(args: List<String>) {
  var i = 0
  if (args.isEmpty()) throw UsageException("annotate needs at least one --add or --marker")
  while (i < args.size) {
    val flag = args[i++]
    val fields = LinkedHashMap<String, String>()
    while (i < args.size && !args[i].startsWith("--")) {
      val token = args[i++]
      val eq = token.indexOf('=')
      if (eq <= 0) throw UsageException("Expected key=value, not $token")
      fields[token.substring(0, eq)] = token.substring(eq + 1)
    }
    fun need(key: String) = fields[key] ?: throw UsageException("$flag needs $key=")
    when (flag) {
      "--marker" -> marker(parseTime(need("at")), need("text"))
      "--add" -> {
        val kind =
          RcRecordingAnnotation.KINDS[need("kind")]
            ?: throw UsageException("kind is one of ${RcRecordingAnnotation.KINDS.keys}")
        // An arrow runs from the rect's corner by its size, which may point up or left.
        val rect =
          RcRecordingRenderer.parseRect(need("rect"))
            ?: throw UsageException("Not a rectangle (x,y,width,height): ${need("rect")}")
        annotate(
          parseTime(need("at")),
          RcRecordingAnnotation(
            kind,
            fields["for"]?.let(::parseTime) ?: 2_000_000,
            rect.x.toFloat(),
            rect.y.toFloat(),
            rect.width.toFloat(),
            rect.height.toFloat(),
            fields["color"]?.let(::parseColor) ?: RcRecordingAnnotation.DEFAULT_COLOR,
            fields["text"] ?: "",
          ),
          track = fields["track"]?.toIntOrNull() ?: RcStreamRecordingFormat.RECORDING_TRACK,
        )
      }
      else -> throw UsageException("Unknown note $flag")
    }
  }
}

/** The render options at the end of [args], and the rest. */
private class RenderOptions(args: List<String>) {
  var overlays = RcRecordingOverlays()
  var crop: Rectangle? = null
  val positional = ArrayList<String>()
  val values = HashMap<String, String>()

  init {
    var i = 0
    while (i < args.size) {
      when (val arg = args[i++]) {
        "--no-input" -> overlays = overlays.copy(input = false)
        "--no-annotations" -> overlays = overlays.copy(annotations = false)
        "--no-events" -> overlays = overlays.copy(events = false)
        "--no-markers" -> overlays = overlays.copy(markers = false)
        "--timecode" -> overlays = overlays.copy(timecode = true)
        "--crop" ->
          crop = parseRect(args.getOrNull(i++) ?: throw UsageException("--crop needs a rect"))
        "--fps",
        "--scale",
        "--speed",
        "--frames",
        "--width" -> values[arg] = args.getOrNull(i++) ?: throw UsageException("$arg needs a value")
        else ->
          if (arg.startsWith("--")) throw UsageException("Unknown option $arg")
          else positional += arg
      }
    }
  }

  fun renderer(recording: RcStreamRecording) = RcRecordingRenderer(recording, overlays, crop)
}

private fun frame(args: List<String>): Int {
  val options = RenderOptions(args)
  if (options.positional.size != 3) throw UsageException("frame takes <in> <time> <out.png>")
  val (input, time, output) = options.positional
  val recording = read(input)
  val image = options.renderer(recording).use { it.frame(parseTime(time)) }
  File(output).absoluteFile.parentFile?.mkdirs()
  ImageIO.write(image, "png", File(output))
  println("$output: ${image.width}x${image.height}")
  return 0
}

/** Frames spread over the recording, each captioned with its time: a recording at a glance. */
private fun sheet(args: List<String>): Int {
  val options = RenderOptions(args)
  if (options.positional.size != 2) throw UsageException("sheet takes <in> <out.png>")
  val (input, output) = options.positional
  val recording = read(input)
  val count = options.values["--frames"]?.toIntOrNull()?.coerceIn(1, 64) ?: 8
  val times =
    if (count == 1) listOf(0L)
    else (0 until count).map { recording.durationMicros * it / (count - 1) }
  val image =
    options.renderer(recording).use { renderer ->
      contactSheet(
        times.map { it to renderer.frame(it) },
        options.values["--width"]?.toIntOrNull() ?: 200,
      )
    }
  File(output).absoluteFile.parentFile?.mkdirs()
  ImageIO.write(image, "png", File(output))
  println("$output: ${image.width}x${image.height}, ${times.size} frames")
  return 0
}

internal fun contactSheet(frames: List<Pair<Long, BufferedImage>>, thumbWidth: Int): BufferedImage {
  val first = frames.first().second
  val thumbHeight = (first.height * thumbWidth.toDouble() / first.width).roundToInt()
  val columns = minOf(frames.size, 4)
  val rows = ceil(frames.size / columns.toDouble()).toInt()
  val gap = 12
  val caption = 26
  val sheet =
    BufferedImage(
      columns * (thumbWidth + gap) + gap,
      rows * (thumbHeight + caption + gap) + gap,
      BufferedImage.TYPE_INT_RGB,
    )
  val g = sheet.createGraphics()
  g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
  g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
  g.color = Color(0xF1, 0xF3, 0xF4)
  g.fillRect(0, 0, sheet.width, sheet.height)
  g.font = Font(Font.MONOSPACED, Font.BOLD, 14)
  for ((i, frame) in frames.withIndex()) {
    val x = gap + (i % columns) * (thumbWidth + gap)
    val y = gap + (i / columns) * (thumbHeight + caption + gap)
    g.drawImage(frame.second, x, y, thumbWidth, thumbHeight, null)
    g.color = Color(0x3C, 0x40, 0x43)
    g.drawString(RcRecordingRenderer.formatMicros(frame.first), x + 2, y + thumbHeight + 18)
  }
  g.dispose()
  return sheet
}

private fun video(args: List<String>): Int {
  val options = RenderOptions(args)
  if (options.positional.size != 2) throw UsageException("video takes <in> <out>")
  val (input, output) = options.positional
  val gif = output.endsWith(".gif", ignoreCase = true)
  val fps = options.values["--fps"]?.toDoubleOrNull() ?: if (gif) 15.0 else 30.0
  val scale = options.values["--scale"]?.toDoubleOrNull() ?: 1.0
  val speed = options.values["--speed"]?.toDoubleOrNull() ?: 1.0
  require(fps > 0 && scale > 0 && speed > 0) { "--fps, --scale and --speed are above 0" }
  val recording = read(input)
  // Frames at the output's rate, each `speed` times further into the recording.
  val step = 1_000_000.0 * speed / fps
  val count = (recording.durationMicros / step).toLong() + 1
  val times = (0 until count).map { (it * step).roundToLong() }
  options.renderer(recording).use { renderer ->
    val directory = output.endsWith("/") || File(output).isDirectory
    if (directory) {
      val dir = File(output).apply { mkdirs() }
      for ((i, micros) in times.withIndex()) {
        ImageIO.write(renderer.frame(micros), "png", File(dir, "frame-%05d.png".format(i)))
      }
      println("$output: ${times.size} frames at $fps fps")
      return 0
    }
    val size = renderer.viewport
    val encoder = RcFfmpeg.start(output, size.width, size.height, fps, scale)
    try {
      val rgb = ByteArray(size.width * size.height * 3)
      for (micros in times) encoder.write(renderer.frame(micros).toRgb(rgb))
    } finally {
      encoder.close()
    }
    println(
      "$output: ${times.size} frames, ${(size.width * scale).roundToInt()}x" +
        "${(size.height * scale).roundToInt()} at $fps fps",
    )
  }
  return 0
}

private fun BufferedImage.toRgb(into: ByteArray): ByteArray {
  var i = 0
  val row = IntArray(width)
  for (y in 0 until height) {
    getRGB(0, y, width, 1, row, 0, width)
    for (pixel in row) {
      into[i++] = (pixel shr 16).toByte()
      into[i++] = (pixel shr 8).toByte()
      into[i++] = pixel.toByte()
    }
  }
  return into
}

/** `ffmpeg` reading raw RGB frames on its stdin and writing [output] by its extension. */
private class RcFfmpeg(private val process: Process) : AutoCloseable {
  private val stdin = process.outputStream.buffered(1 shl 20)

  fun write(frame: ByteArray) = stdin.write(frame)

  override fun close() {
    stdin.close()
    val log = process.errorStream.bufferedReader().readText()
    val status = process.waitFor()
    require(status == 0) { "ffmpeg failed ($status):\n${log.takeLast(2000)}" }
  }

  companion object {
    fun start(output: String, width: Int, height: Int, fps: Double, scale: Double): RcFfmpeg {
      val scaled = "scale=trunc(iw*$scale/2)*2:trunc(ih*$scale/2)*2:flags=lanczos"
      val codec =
        when (output.substringAfterLast('.').lowercase()) {
          "gif" ->
            listOf(
              "-vf",
              "$scaled,split[a][b];[a]palettegen=stats_mode=diff[p];[b][p]paletteuse=dither=bayer",
              "-loop",
              "0",
            )
          "webm" -> listOf("-vf", scaled, "-c:v", "libvpx-vp9", "-b:v", "0", "-crf", "32")
          else ->
            listOf(
              "-vf",
              scaled,
              "-c:v",
              "libx264",
              "-pix_fmt",
              "yuv420p",
              "-crf",
              "20",
              "-movflags",
              "+faststart",
            )
        }
      File(output).absoluteFile.parentFile?.mkdirs()
      val command =
        listOf(
          "ffmpeg",
          "-hide_banner",
          "-loglevel",
          "error",
          "-y",
          "-f",
          "rawvideo",
          "-pix_fmt",
          "rgb24",
          "-s",
          "${width}x$height",
          "-r",
          fps.toString(),
          "-i",
          "-",
        ) + codec + output
      val process =
        try {
          ProcessBuilder(command).start()
        } catch (e: java.io.IOException) {
          throw IllegalArgumentException(
            "ffmpeg is not on the PATH: install it, or give a directory to write PNG frames",
          )
        }
      return RcFfmpeg(process)
    }
  }
}

/** Each document shown at a time, as a `.rc` to open in the viewer or the inspector. */
private fun extract(args: List<String>): Int {
  if (args.size != 3) throw UsageException("extract takes <in> <time> <dir>")
  val recording = read(args[0])
  val micros = parseTime(args[1])
  val dir = File(args[2]).apply { mkdirs() }
  val shown = recording.versionsAt(micros)
  require(shown.isNotEmpty()) { "Nothing is shown at ${args[1]}" }
  for ((track, bytes) in shown) {
    val file =
      File(
        dir,
        "track-${track.id}-${RcRecordingRenderer.formatMicros(micros).replace(':', '.')}.rc",
      )
    file.writeBytes(bytes)
    println("${file.path}: ${bytes.size} bytes")
  }
  return 0
}

/** `1.5`, `1.5s`, `1500ms`, `250us` or `mm:ss.ff`, as microseconds. */
internal fun parseTime(text: String): Long {
  val value = text.trim()
  fun seconds(s: String) =
    s.toDoubleOrNull()?.takeIf { it >= 0 } ?: throw UsageException("Not a time: $text")
  return when {
    ':' in value -> {
      val (minutes, secs) = value.split(':', limit = 2)
      ((minutes.toLongOrNull() ?: throw UsageException("Not a time: $text")) * 60 + seconds(secs)) *
        1_000_000
    }
    value.endsWith("ms") -> seconds(value.dropLast(2)) * 1_000
    value.endsWith("us") -> seconds(value.dropLast(2))
    value.endsWith("s") -> seconds(value.dropLast(1)) * 1_000_000
    else -> seconds(value) * 1_000_000
  }.roundToLong()
}

private fun parseRect(text: String): Rectangle =
  RcRecordingRenderer.parseRect(text)?.takeIf { it.width > 0 && it.height > 0 }
    ?: throw UsageException("Not a rectangle (left,top,width,height): $text")

private fun parseColor(text: String): Int {
  val hex = text.removePrefix("#")
  val value = hex.toLongOrNull(16) ?: throw UsageException("Not a colour: $text")
  return when (hex.length) {
    6 -> (0xFF000000 or value).toInt()
    8 -> value.toInt()
    else -> throw UsageException("Not a colour (#rrggbb or #aarrggbb): $text")
  }
}
