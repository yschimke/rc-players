package ee.schimke.composeai.rcplayer.editstream

import kotlin.math.roundToLong

/**
 * A stretch of a recording, [fromMicros] to [toMicros] in its own times, whose documents'
 * animations run at [rate] times their speed: what an edit that slowed (or sped up) a part of a
 * recording leaves, so a player slows the documents' own animations with the versions and input
 * around them. A recording's are its [speed][RcStreamRecordingFormat.META_SPEED] meta.
 */
public data class RcRecordingSpeed(val fromMicros: Long, val toMicros: Long, val rate: Double) {
  init {
    require(toMicros > fromMicros) { "Speed from $fromMicros to $toMicros" }
    require(rate > 0 && rate.isFinite()) { "Speed $rate" }
  }

  public companion object {
    /**
     * [speeds] as the [speed][RcStreamRecordingFormat.META_SPEED] meta's value: `from,to,rate;…`,
     * in order.
     */
    public fun format(speeds: List<RcRecordingSpeed>): String =
      speeds
        .sortedBy { it.fromMicros }
        .joinToString(";") { "${it.fromMicros},${it.toMicros},${it.rate}" }

    /**
     * The stretches [value] names, in order, or none for null. One that cannot be read, or that
     * overlaps the one before it, is skipped: animations there run at their own speed.
     */
    public fun parse(value: String?): List<RcRecordingSpeed> {
      if (value.isNullOrBlank()) return emptyList()
      val speeds = ArrayList<RcRecordingSpeed>()
      for (part in value.split(';')) {
        val fields = part.split(',').map { it.trim() }
        if (fields.size != 3) continue
        val from = fields[0].toLongOrNull() ?: continue
        val to = fields[1].toLongOrNull() ?: continue
        val rate = fields[2].toDoubleOrNull() ?: continue
        if (to <= from || !(rate > 0 && rate.isFinite())) continue
        speeds += RcRecordingSpeed(from, to, rate)
      }
      speeds.sortBy { it.fromMicros }
      val kept = ArrayList<RcRecordingSpeed>()
      for (speed in speeds) {
        if (kept.isEmpty() || kept.last().toMicros <= speed.fromMicros) kept += speed
      }
      return kept
    }
  }
}

/**
 * This recording's [RcRecordingSpeed]s, from its [speed][RcStreamRecordingFormat.META_SPEED] meta.
 */
public val RcStreamRecording.speeds: List<RcRecordingSpeed>
  get() = RcRecordingSpeed.parse(meta[RcStreamRecordingFormat.META_SPEED])

/**
 * How far a document's animations run between recording times [fromMicros] and [toMicros]: the time
 * between, each of these stretches in it counted at its rate. A player gives a document this, from
 * the time its track starts, as its animation clock.
 */
public fun List<RcRecordingSpeed>.animationMicros(fromMicros: Long, toMicros: Long): Long {
  if (toMicros <= fromMicros) return 0
  var micros = (toMicros - fromMicros).toDouble()
  for (speed in this) {
    val start = maxOf(fromMicros, speed.fromMicros)
    val end = minOf(toMicros, speed.toMicros)
    if (end > start) micros += (end - start) * (speed.rate - 1)
  }
  return micros.roundToLong()
}
