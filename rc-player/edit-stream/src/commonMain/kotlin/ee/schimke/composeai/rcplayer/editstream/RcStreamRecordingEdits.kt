package ee.schimke.composeai.rcplayer.editstream

import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Display
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Event
import ee.schimke.composeai.rcplayer.editstream.RcStreamRecording.Timed
import kotlin.math.roundToLong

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
  internal val speeds = ArrayList<Speed>()
  /** The source track kept alone ([onlyTrack]), or null for all. */
  internal var only: Int? = null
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

  /**
   * Plays [fromMicros] to [toMicros] at [rate] times its speed: below 1 a slow-motion replay (0.25
   * is four times slower), above 1 a fast-forward. The documents' versions, input and notes in the
   * window are spread (or packed) with it, and the recording's
   * [speed][RcStreamRecordingFormat.META_SPEED] says so, so a player runs the documents' own
   * animations there at [rate] too. Windows may not overlap.
   */
  public fun speed(fromMicros: Long, toMicros: Long, rate: Double) {
    require(rate > 0 && rate.isFinite()) { "Speed $rate" }
    require(toMicros > fromMicros) { "Speed from $fromMicros to $toMicros" }
    require(speeds.none { fromMicros < it.to && it.from < toMicros }) {
      "Speed windows overlap at $fromMicros..$toMicros"
    }
    speeds += Speed(fromMicros, toMicros, rate)
  }

  /**
   * Keeps only the document of [track] (the source's id), as a recording of its own: its `bounds`
   * and `z` go, so it is shown at its own size, and so do what is in the recording's pixels rather
   * than its own (input that went to no document, the recording's notes and its viewport).
   */
  public fun onlyTrack(track: Int) {
    only = track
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

  internal class Speed(val from: Long, val to: Long, val rate: Double)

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
  RcRecordingRewrite(listOf(this to 0L), RcRecordingEditor().apply(block), endAtEach = false).run()

/**
 * [recordings] one after another, as the bytes of one recording: each starts where the one before
 * it ended, [gapMicros] later, and a document still shown at the end of its recording ends there,
 * so it does not stay over the next. The tracks are numbered on in order; the assets are every
 * recording's (two that hold different bytes under one URL are refused); the meta is the first's.
 * Then [block] edits the whole, as [edit] does, in the joined recording's times.
 */
public fun RcStreamRecording.Companion.concat(
  recordings: List<RcStreamRecording>,
  gapMicros: Long = 0,
  block: RcRecordingEditor.() -> Unit = {},
): ByteArray {
  require(recordings.isNotEmpty()) { "Nothing to join" }
  require(gapMicros >= 0) { "Gap of $gapMicros" }
  var offset = 0L
  val placed = recordings.map { recording ->
    (recording to offset).also { offset += recording.durationMicros + gapMicros }
  }
  return RcRecordingRewrite(placed, RcRecordingEditor().apply(block), endAtEach = true).run()
}

/**
 * Records [sources] again, each placed at its offset on one timeline, through [editor]. With
 * [endAtEach], a document still shown at its source's end is ended there.
 */
private class RcRecordingRewrite(
  private val sources: List<Pair<RcStreamRecording, Long>>,
  private val editor: RcRecordingEditor,
  private val endAtEach: Boolean,
) {
  private val total = sources.last().let { (last, offset) -> offset + last.durationMicros }
  private val from = editor.from.coerceAtMost(total)
  private val to = (editor.to ?: total).coerceIn(from, total)
  private val alone = editor.only != null

  /** One thing to record, at its source time; ties keep the order they were added in. */
  private class Item(val micros: Long, val write: (Long) -> Unit)

  private val items = ArrayList<Item>()
  private var recorder: RcStreamRecorder? = null
  private val inWindow: (Long) -> Boolean = { it in from..to }

  fun run(): ByteArray {
    // One URL names one image in a recording: two recordings that hold different bytes under the
    // same URL cannot be joined without one's documents showing the other's image.
    val assets = LinkedHashMap<String, RcStreamRecording.Asset>()
    for ((source, _) in sources) {
      for (asset in source.assets.values) {
        val held = assets.getOrPut(asset.url) { asset }
        require(held.content.contentEquals(asset.content)) {
          "The recordings hold different images under ${asset.url}"
        }
      }
    }
    for ((index, placed) in sources.withIndex()) {
      val (source, offset) = placed
      val last = index == sources.lastIndex
      for (track in source.tracks) {
        if (editor.only == null || editor.only == track.id) {
          addTrack(track, offset, if (endAtEach && !last) offset + source.durationMicros else null)
        }
      }
      for ((micros, label) in source.markers) addMarker(micros + offset, label)
      if (!alone) {
        // A source's notes end with it: what it never showed is not laid over the next.
        val end = if (endAtEach && !last) offset + source.durationMicros else to
        addRecordingNotes(source.inputs, source.annotations, offset, end)
      }
    }
    for ((micros, label) in editor.markers) addMarker(micros, label)
    if (!alone) {
      addRecordingNotes(
        emptyList(),
        editor.annotations
          .filter { it.first == RcStreamRecordingFormat.RECORDING_TRACK }
          .map { it.second },
        0,
        to,
      )
    }

    val ordered = items.withIndex().sortedWith(compareBy({ it.value.micros }, { it.index }))
    val times = timeMap(ordered.map { it.value.micros } + listOf(from, to))
    val out = ArrayList<ByteArray>()
    // The source's speeds are made again in the new times, with the edit's own, below.
    val meta =
      sources.first().first.meta.let {
        if (alone) it - RcStreamRecordingFormat.META_VIEWPORT else it
      } - RcStreamRecordingFormat.META_SPEED + editor.meta
    val speeds = speeds(times)
    val recorder =
      RcStreamRecorder(
        sink = { out += it },
        meta =
          if (speeds.isEmpty()) meta
          else meta + (RcStreamRecordingFormat.META_SPEED to RcRecordingSpeed.format(speeds)),
        // What the source kept is kept: text it withheld stays withheld either way.
        keepText = editor.inputPolicy == RcRecordingEditor.INPUT_KEEP,
        // Its moves were thinned when it was recorded; thin none of them again.
        moveIntervalMicros = 0,
      )
    this.recorder = recorder
    for (asset in assets.values) recorder.asset(0, asset.url, asset.contentType, asset.content)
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

  private fun addMarker(micros: Long, label: String) {
    if (inWindow(micros)) items += Item(micros) { recorder!!.marker(it, label) }
  }

  /**
   * The input that went to no document and the notes in the recording's pixels, at [offset], the
   * notes cut at [end] (the joined timeline's time their recording ends).
   */
  private fun addRecordingNotes(
    inputs: List<Timed<RcRecordedInput>>,
    annotations: List<Timed<RcRecordingAnnotation>>,
    offset: Long,
    end: Long,
  ) {
    if (editor.inputPolicy != RcRecordingEditor.INPUT_DROP) {
      for ((at, input) in inputs) {
        val micros = at + offset
        if (inWindow(micros)) items += Item(micros) { recorder!!.input(it, input) }
      }
    }
    for ((at, annotation) in annotations) {
      clip(Timed(at + offset, annotation), from, minOf(end, to))?.let { (micros, value) ->
        items += Item(micros) { recorder!!.annotate(it, scaled(micros, value)) }
      }
    }
  }

  /**
   * [track], its source times moved on by [offset], ended at [endAt] (the joined timeline's time)
   * if it has not ended by then.
   */
  private fun addTrack(track: RcStreamRecording.Track, offset: Long, endAt: Long?) {
    val ended = track.endMicros?.plus(offset) ?: endAt
    if (ended != null && ended <= from) return
    val versions = track.versions().map { Timed(it.micros + offset, it.value) }
    val kept = versions.filter { inWindow(it.micros) }.toMutableList()
    val shownAtFrom = track.shownAt(from - offset) && (ended == null || from < ended)
    if (shownAtFrom && kept.firstOrNull()?.micros != from) {
      kept.add(0, Timed(from, track.versionAt(from - offset)!!))
    }
    if (kept.isEmpty()) return
    val opened = maxOf(track.messages.first().micros + offset, from)
    val meta =
      if (alone) track.meta - RcStreamRecordingFormat.META_BOUNDS - RcStreamRecordingFormat.META_Z
      else track.meta
    var output: RcStreamRecorder.Track? = null
    items += Item(opened) { output = recorder!!.track(it, meta) }
    for ((micros, document) in kept) items += Item(micros) { output!!.version(it, document) }
    val after = { micros: Long ->
      micros >= opened && inWindow(micros) && (ended == null || micros <= ended)
    }
    for ((at, message) in track.messages) {
      val micros = at + offset
      if (!after(micros)) continue
      when (message) {
        is Display -> items += Item(micros) { output!!.display(it, message) }
        is Event -> items += Item(micros) { output!!.event(it, message) }
        else -> {}
      }
    }
    if (editor.inputPolicy != RcRecordingEditor.INPUT_DROP) {
      for ((at, input) in track.inputs) {
        val micros = at + offset
        if (after(micros)) items += Item(micros) { output!!.input(it, input) }
      }
    }
    val annotations =
      track.annotations.map { Timed(it.micros + offset, it.value) } +
        // The editor's notes name a track by its id in the first recording.
        (if (offset == 0L) editor.annotations.filter { it.first == track.id }.map { it.second }
        else emptyList())
    for (annotation in annotations) {
      // Within the track's time on screen and the window both.
      clip(annotation, opened, minOf(ended ?: to, to))?.let { (micros, value) ->
        items += Item(micros) { output!!.annotate(it, scaled(micros, value)) }
      }
    }
    // One ending where the window does is left shown to the end, so the last frame is not empty.
    if (ended != null && ended < to) items += Item(ended) { output!!.end(it) }
  }

  /**
   * The new recording's [RcRecordingSpeed]s, in its [times]: each source's own, where that source
   * plays, and the edit's [RcRecordingEditor.speed] windows, a stretch in both at the two rates
   * multiplied, so a slowed replay of a slowed replay is slower still.
   */
  private fun speeds(times: (Long) -> Long): List<RcRecordingSpeed> {
    val all = ArrayList<RcRecordingSpeed>()
    for ((source, offset) in sources) {
      for (speed in source.speeds) {
        val start = speed.fromMicros + offset
        val end = minOf(speed.toMicros, source.durationMicros) + offset
        if (end > start) all += RcRecordingSpeed(start, end, speed.rate)
      }
    }
    for (speed in editor.speeds) all += RcRecordingSpeed(speed.from, speed.to, speed.rate)
    val edges =
      (all.flatMap { listOf(it.fromMicros, it.toMicros) } + listOf(from, to))
        .filter { it in from..to }
        .distinct()
        .sorted()
    val speeds = ArrayList<RcRecordingSpeed>()
    for (i in 1 until edges.size) {
      val start = edges[i - 1]
      val end = edges[i]
      var rate = 1.0
      for (speed in all) if (speed.fromMicros <= start && end <= speed.toMicros) rate *= speed.rate
      val newStart = times(start)
      val newEnd = times(end)
      if (rate == 1.0 || newEnd <= newStart) continue
      val last = speeds.lastOrNull()
      speeds +=
        if (last != null && last.toMicros == newStart && last.rate == rate) {
          speeds.removeAt(speeds.lastIndex).copy(toMicros = newEnd)
        } else {
          RcRecordingSpeed(newStart, newEnd, rate)
        }
    }
    return speeds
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
   * Source times to the new timeline: from [from] at 0, each speed window stretched or packed, and
   * each gap between [activity] times longer than the edit's idle limit cut down to it.
   */
  private fun timeMap(activity: List<Long>): (Long) -> Long {
    val maxIdle = editor.maxIdle
    // Each speed window stretched (or packed) first, in source times; the waits are then squeezed
    // in the stretched timeline, so a slow-motion replay's own pauses count at their new length.
    val speeds = editor.speeds.sortedBy { it.from }
    val warp: (Long) -> Long = { micros ->
      var warped = micros.toDouble()
      for (speed in speeds) {
        if (micros > speed.from) {
          warped += (minOf(micros, speed.to) - speed.from) * (1 / speed.rate - 1)
        }
      }
      warped.roundToLong()
    }
    val origin = warp(from)
    val base: (Long) -> Long = { warp(it) - origin }
    val map: (Long) -> Long =
      if (maxIdle == null) {
        base
      } else {
        val points = activity.filter { it in from..to }.map(base).distinct().sorted()
        val mapped = LongArray(points.size)
        for (i in 1 until points.size) {
          mapped[i] = mapped[i - 1] + minOf(points[i] - points[i - 1], maxIdle)
        }
        val squeeze: (Long) -> Long = { source ->
          val micros = base(source)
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
