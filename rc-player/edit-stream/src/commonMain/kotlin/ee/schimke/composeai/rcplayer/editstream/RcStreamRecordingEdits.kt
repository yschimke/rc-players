package ee.schimke.composeai.rcplayer.editstream

import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Display
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Event
import ee.schimke.composeai.rcplayer.editstream.RcStreamRecording.Timed

/**
 * What [RcStreamRecording.edit] changes, said in the recording's own times: [trim] to a window,
 * [squeezeIdle] the stretches where nothing happens, [withholdText] or [dropInput], [crop] to a
 * viewport, and add [marker]s and [annotate]s. Every time given is the source recording's, so a
 * time read off a player's timeline is the one to give, whatever else the edit does.
 */
public class RcRecordingEditor internal constructor() {
  internal var from = 0L
  internal var to: Long? = null
  internal var maxIdle: Long? = null
  internal var inputPolicy = INPUT_KEEP
  internal val meta = LinkedHashMap<String, String>()
  internal val markers = ArrayList<Timed<String>>()
  /** Added annotations, by the source's track id (0 for the recording's). */
  internal val annotations = ArrayList<Pair<Int, Timed<RcRecordingAnnotation>>>()

  /**
   * Keeps [fromMicros] to [toMicros] (the end when null), the window starting at 0. Each document
   * shown at [fromMicros] opens there with the version it showed, as a keyframe, and one still
   * shown at [toMicros] is left shown to the end.
   */
  public fun trim(fromMicros: Long, toMicros: Long? = null) {
    require(fromMicros >= 0) { "Trim from $fromMicros" }
    require(toMicros == null || toMicros >= fromMicros) { "Trim to $toMicros before $fromMicros" }
    from = fromMicros
    to = toMicros
  }

  /**
   * Shortens every stretch longer than [maxGapMicros] in which nothing is recorded (no version, no
   * input, no marker) to [maxGapMicros], the way a screen capture cuts its waits.
   */
  public fun squeezeIdle(maxGapMicros: Long) {
    require(maxGapMicros > 0) { "Idle of $maxGapMicros" }
    maxIdle = maxGapMicros
  }

  /** Withholds typed text, as a recorder that does not keep it would have: keys and text kept. */
  public fun withholdText() {
    if (inputPolicy == INPUT_KEEP) inputPolicy = INPUT_WITHHOLD_TEXT
  }

  /** Drops every input record: what the person did is no longer in the file. */
  public fun dropInput() {
    inputPolicy = INPUT_DROP
  }

  /**
   * Shows only [width] × [height] from ([left], [top]) of the recording, as its
   * [viewport][RcStreamRecordingFormat.META_VIEWPORT]: every document stays whole, and a player
   * shows only that part.
   */
  public fun crop(left: Int, top: Int, width: Int, height: Int) {
    require(width > 0 && height > 0) { "Crop of ${width}x$height" }
    meta[RcStreamRecordingFormat.META_VIEWPORT] = "$left,$top,$width,$height"
  }

  /** Sets the recording's [key] meta (its title …). */
  public fun meta(key: String, value: String) {
    meta[key] = value
  }

  /** A label at [micros] on the timeline. */
  public fun marker(micros: Long, label: String) {
    markers += Timed(micros, label)
  }

  /**
   * A note from [micros]: on the document of [track] (the source's id), in its coordinates, or on
   * the whole recording for [RcStreamRecordingFormat.RECORDING_TRACK].
   */
  public fun annotate(
    micros: Long,
    annotation: RcRecordingAnnotation,
    track: Int = RcStreamRecordingFormat.RECORDING_TRACK,
  ) {
    annotations += track to Timed(micros, annotation)
  }

  internal companion object {
    const val INPUT_KEEP = 0
    const val INPUT_WITHHOLD_TEXT = 1
    const val INPUT_DROP = 2
  }
}

/**
 * This recording edited ([RcRecordingEditor]), as the bytes of a new one. Each document's versions
 * are recorded again, so the new file's keyframes, changesets and index are a recorder's own, and
 * every version still checks against its hash; tracks the edit leaves nothing of are dropped and
 * the rest numbered again from 1.
 */
public fun RcStreamRecording.edit(block: RcRecordingEditor.() -> Unit): ByteArray =
  RcRecordingRewrite(this, RcRecordingEditor().apply(block)).run()

private class RcRecordingRewrite(
  private val source: RcStreamRecording,
  private val editor: RcRecordingEditor,
) {
  private val from = editor.from.coerceAtMost(source.durationMicros)
  private val to = (editor.to ?: source.durationMicros).coerceIn(from, source.durationMicros)

  /** One thing to record, at its source time; ties keep the order they were added in. */
  private class Item(val micros: Long, val write: (Long) -> Unit)

  private val items = ArrayList<Item>()
  private var recorder: RcStreamRecorder? = null
  private val inWindow: (Long) -> Boolean = { it in from..to }

  fun run(): ByteArray {
    val out = ArrayList<ByteArray>()
    val recorder =
      RcStreamRecorder(
        sink = { out += it },
        meta = source.meta + editor.meta,
        // What the source kept is kept: text it withheld stays withheld either way.
        keepText = editor.inputPolicy == RcRecordingEditor.INPUT_KEEP,
        // Its moves were thinned when it was recorded; thin none of them again.
        moveIntervalMicros = 0,
      )
    this.recorder = recorder
    for (asset in source.assets.values) {
      recorder.asset(0, asset.url, asset.contentType, asset.content)
    }
    for (track in source.tracks) addTrack(track)
    for ((micros, label) in source.markers + editor.markers) {
      if (inWindow(micros)) items += Item(micros) { recorder.marker(it, label) }
    }
    if (editor.inputPolicy != RcRecordingEditor.INPUT_DROP) {
      for ((micros, input) in source.inputs) {
        if (inWindow(micros)) items += Item(micros) { recorder.input(it, input) }
      }
    }
    val annotations =
      source.annotations +
        editor.annotations
          .filter { it.first == RcStreamRecordingFormat.RECORDING_TRACK }
          .map { it.second }
    for (annotation in annotations) {
      clip(annotation, from, to)?.let { (micros, value) ->
        items += Item(micros) { recorder.annotate(it, scaled(micros, value)) }
      }
    }

    val ordered = items.withIndex().sortedWith(compareBy({ it.value.micros }, { it.index }))
    val times = timeMap(ordered.map { it.value.micros } + listOf(from, to))
    for ((_, item) in ordered) item.write(times(item.micros))
    recorder.finish(times(to))
    var size = 0
    for (chunk in out) size += chunk.size
    val bytes = ByteArray(size)
    var at = 0
    for (chunk in out) {
      chunk.copyInto(bytes, at)
      at += chunk.size
    }
    return bytes
  }

  private fun addTrack(track: RcStreamRecording.Track) {
    val ended = track.endMicros
    if (ended != null && ended <= from) return
    val versions = track.versions()
    val kept = versions.filter { inWindow(it.micros) }.toMutableList()
    if (track.shownAt(from) && kept.firstOrNull()?.micros != from) {
      kept.add(0, Timed(from, track.versionAt(from)!!))
    }
    if (kept.isEmpty()) return
    val opened = maxOf(track.messages.first().micros, from)
    var output: RcStreamRecorder.Track? = null
    items += Item(opened) { output = recorder!!.track(it, track.meta) }
    for ((micros, document) in kept) items += Item(micros) { output!!.version(it, document) }
    val after = { micros: Long -> micros >= opened && inWindow(micros) }
    for ((micros, message) in track.messages) {
      if (!after(micros)) continue
      when (message) {
        is Display -> items += Item(micros) { output!!.display(it, message) }
        is Event -> items += Item(micros) { output!!.event(it, message) }
        else -> {}
      }
    }
    if (editor.inputPolicy != RcRecordingEditor.INPUT_DROP) {
      for ((micros, input) in track.inputs) {
        if (after(micros)) items += Item(micros) { output!!.input(it, input) }
      }
    }
    val annotations =
      track.annotations + editor.annotations.filter { it.first == track.id }.map { it.second }
    for (annotation in annotations) {
      // Within the track's time on screen and the window both.
      clip(annotation, opened, minOf(ended ?: to, to))?.let { (micros, value) ->
        items += Item(micros) { output!!.annotate(it, scaled(micros, value)) }
      }
    }
    if (ended != null && ended <= to) items += Item(ended) { output!!.end(it) }
  }

  /** [annotation] cut to [start]..[end], or null when none of it is in there. */
  private fun clip(
    annotation: Timed<RcRecordingAnnotation>,
    start: Long,
    end: Long,
  ): Timed<RcRecordingAnnotation>? {
    val (micros, value) = annotation
    val shownFrom = maxOf(micros, start)
    val shownTo = minOf(value.endMicros(micros), end)
    if (shownFrom > shownTo || (shownFrom == shownTo && value.durationMicros > 0)) return null
    return Timed(shownFrom, value.copy(durationMicros = shownTo - shownFrom))
  }

  /** [annotation], starting at source time [micros], lasting as long in the new timeline. */
  private lateinit var times: (Long) -> Long

  private fun scaled(micros: Long, annotation: RcRecordingAnnotation): RcRecordingAnnotation {
    val end = annotation.endMicros(micros).coerceAtMost(to)
    return annotation.copy(durationMicros = times(end) - times(micros))
  }

  /**
   * Source times to the new timeline: from [from] at 0, each gap between [activity] times longer
   * than the edit's idle limit cut down to it.
   */
  private fun timeMap(activity: List<Long>): (Long) -> Long {
    val maxIdle = editor.maxIdle
    val map: (Long) -> Long =
      if (maxIdle == null) {
        { it - from }
      } else {
        val points = activity.filter { it in from..to }.distinct().sorted()
        val mapped = LongArray(points.size)
        for (i in 1 until points.size) {
          mapped[i] = mapped[i - 1] + minOf(points[i] - points[i - 1], maxIdle)
        }
        val squeeze: (Long) -> Long = { micros ->
          // The last activity at or before [micros].
          val i = points.binarySearch(micros).let { if (it < 0) -it - 2 else it }
          if (i < 0) 0 else mapped[i] + minOf(micros - points[i], maxIdle)
        }
        squeeze
      }
    times = map
    return map
  }
}
