package ee.schimke.composeai.rctimeseries.edit

import ee.schimke.composeai.rclowering.RcFloats
import ee.schimke.composeai.rclowering.RcLoweringScope
import ee.schimke.composeai.rclowering.RcPaintSettings
import ee.schimke.composeai.rcplayer.protocol.RcColorAttribute
import ee.schimke.composeai.rcplayer.protocol.RcColorExpression
import ee.schimke.composeai.rcplayer.protocol.RcDraw3
import ee.schimke.composeai.rcplayer.protocol.RcDraw4
import ee.schimke.composeai.rcplayer.protocol.RcDraw6
import ee.schimke.composeai.rcplayer.protocol.RcFloatWord
import ee.schimke.composeai.rcplayer.protocol.RcIdOperation
import ee.schimke.composeai.rcplayer.protocol.RcLoopOperation
import ee.schimke.composeai.rcplayer.protocol.RcNoArg
import ee.schimke.composeai.rcplayer.protocol.RcOpcodes
import ee.schimke.composeai.rcplayer.protocol.RcPaintData
import ee.schimke.composeai.rcplayer.protocol.RcPathCommands
import ee.schimke.composeai.rcplayer.protocol.RcPathData
import ee.schimke.composeai.rcplayer.protocol.RcPathTween
import ee.schimke.composeai.rctimeseries.ExperimentalRcTimeSeries
import ee.schimke.composeai.rctimeseries.RcTimeFrame
import ee.schimke.composeai.rctimeseries.RcTimeReadings
import ee.schimke.composeai.rctimeseries.RcTimeRun
import ee.schimke.composeai.rctimeseries.bandRuns
import ee.schimke.composeai.rctimeseries.runs

/** Draws in [frame] over the component the operation is in, in the paint's colour. */
@OptIn(ExperimentalRcTimeSeries::class)
internal class LoweredGraph(
  private val scope: RcLoweringScope,
  private val frame: RcTimeFrame,
  private val columns: Int,
) {
  private val paint = scope.paint()
  private val size = scope.drawnSize()
  private val width = size.first
  private val height = size.second

  /** Where areas and bars start, from 0 at the top to 1: at 0, or the nearest to it there is. */
  private val base = frame.y(0f.coerceIn(frame.low, frame.high))

  fun line(series: RcTimeReadings, lineWidth: RcFloatWord) {
    val runs = series.runs(frame, columns)
    val lines = Shape()
    runs.filter { it.size > 1 }.forEach { lines.trace(it, first = true) }
    val dots = runs.filter { it.size == 1 }
    val above = float(listOf(lineWidth, RcFloats.literal(-1f), RcFloats.MULTIPLY))
    val below = float(listOf(height, lineWidth, RcFloats.ADD))
    // A line on the edge of the graph keeps all its width; one that goes on beyond it is cut.
    clipped(above, below) {
      painted(RcPaintSettings.roundStroke(lineWidth.bits)) { draw(lines) }
      if (dots.isEmpty()) return@clipped
      painted(RcPaintSettings.Fill) {
        for (dot in dots) {
          val x = float(listOf(width, RcFloats.literal(dot.x(0)), RcFloats.MULTIPLY))
          val y = float(listOf(height, RcFloats.literal(frame.y(dot.value(0))), RcFloats.MULTIPLY))
          scope.emit(RcDraw3(RcOpcodes.DRAW_CIRCLE, x, y, lineWidth))
        }
      }
    }
  }

  fun area(series: RcTimeReadings, fades: Boolean) {
    val shape = Shape()
    for (run in series.runs(frame, columns)) {
      shape.move(run.x(0), base)
      shape.trace(run, first = false)
      shape.line(run.x(run.size - 1), base)
      shape.close()
    }
    if (shape.isEmpty) return
    clipped(ZERO, height) {
      painted(if (fades) fading() else RcPaintSettings.Fill) { draw(shape) }
    }
  }

  fun band(low: RcTimeReadings, high: RcTimeReadings) {
    val shape = Shape()
    for ((lows, highs) in bandRuns(low, high, frame, columns)) {
      shape.trace(highs, first = true)
      for (i in lows.size - 1 downTo 0) shape.line(lows.x(i), frame.y(lows.value(i)))
      shape.close()
    }
    if (shape.isEmpty) return
    clipped(ZERO, height) { painted(RcPaintSettings.Fill) { draw(shape) } }
  }

  fun bars(series: RcTimeReadings, measure: RcFloatWord) {
    val points = series.points
    val shown =
      (0..<points.size)
        .filter { !points.value(it).isNaN() }
        .map { Bar(frame.x(points.time(it)), frame.x(points.time(it) + series.bucketMillis), it) }
        .filter { it.right >= 0 && it.left <= 1 }
        .takeLast(MAX_LIST)
    val (up, down) = shown.partition { frame.y(points.value(it.index)) <= base }
    val zero = float(listOf(height, RcFloats.literal(base), RcFloats.MULTIPLY))
    painted(RcPaintSettings.Fill) {
      for ((bars, isUp) in listOf(up to true, down to false)) {
        if (bars.isEmpty()) continue
        val ends = bars.map { frame.y(points.value(it.index)) }
        // Only the end away from 0 is round: the other goes on beyond 0, where it is cut off.
        if (isUp) clipped(ZERO, zero) { bars(bars, ends, isUp, zero, measure, series) }
        else clipped(zero, height) { bars(bars, ends, isUp, zero, measure, series) }
      }
    }
  }

  private class Bar(val left: Float, val right: Float, val index: Int)

  private fun bars(
    bars: List<Bar>,
    ends: List<Float>,
    isUp: Boolean,
    zero: RcFloatWord,
    measure: RcFloatWord,
    series: RcTimeReadings,
  ) {
    val lefts = RcFloats.value(scope.numbers(bars.map { it.left }))
    val rights = RcFloats.value(scope.numbers(bars.map { it.right }))
    val heights = RcFloats.value(scope.numbers(ends))
    val index = scope.newId()
    val count = RcFloats.literal(bars.size.toFloat())
    scope.emit(RcLoopOperation(index, ZERO, RcFloats.literal(1f), count))
    fun element(list: RcFloatWord, length: RcFloatWord) =
      float(listOf(list, RcFloats.value(index), RcFloats.ELEMENT, length, RcFloats.MULTIPLY))
    val from = element(lefts, width)
    val until = element(rights, width)
    val half = RcFloats.literal(0.5f)
    val inset =
      if (series.bucketMillis > 0) {
        // Bars too narrow to have space between them fill what there is.
        val most = listOf(until, from, RcFloats.SUBTRACT, half, RcFloats.MULTIPLY)
        float(listOf(measure) + most + listOf(RcFloats.MIN, half, RcFloats.MULTIPLY))
      } else float(listOf(measure, RcFloats.literal(-0.5f), RcFloats.MULTIPLY))
    val left = float(listOf(from, inset, RcFloats.ADD))
    val right = float(listOf(until, inset, RcFloats.SUBTRACT))
    val end = element(heights, height)
    val quarter = listOf(right, left, RcFloats.SUBTRACT, RcFloats.literal(0.25f), RcFloats.MULTIPLY)
    val length = listOf(end, zero, RcFloats.SUBTRACT, RcFloats.ABSOLUTE)
    val round = float(quarter + length + listOf(RcFloats.MIN))
    if (isUp) {
      val bottom = float(listOf(zero, round, RcFloats.ADD))
      scope.emit(RcDraw6(RcOpcodes.DRAW_ROUND_RECT, left, end, right, bottom, round, round))
    } else {
      val top = float(listOf(zero, round, RcFloats.SUBTRACT))
      scope.emit(RcDraw6(RcOpcodes.DRAW_ROUND_RECT, left, top, right, end, round, round))
    }
    scope.emit(RcNoArg(RcOpcodes.CONTAINER_END))
  }

  /** The gradient from the paint's colour at the top to nothing of it at the bottom. */
  private fun fading(): List<Int> {
    paint.color?.let {
      return RcPaintSettings.verticalGradient(it, it and 0xffffff, areIds = false, height.bits)
    }
    val color = checkNotNull(paint.colorId)
    val parts =
      listOf(
          RcColorAttribute.COLOR_RED,
          RcColorAttribute.COLOR_GREEN,
          RcColorAttribute.COLOR_BLUE,
        )
        .map { part ->
          val id = scope.newId()
          scope.emit(RcColorAttribute(id, color, part))
          RcFloats.value(id).bits
        }
    val clear = scope.newId()
    // The alpha is in the bits above the mode, out of 1024, and is none of it.
    val mode = RcColorExpression.ARGB_MODE
    scope.emit(RcColorExpression(clear, mode, parts[0], parts[1], parts[2]))
    return RcPaintSettings.verticalGradient(color, clear, areIds = true, height.bits)
  }

  /** Runs [draw] with [words] set, and puts the paint back as it was. */
  private fun painted(words: List<Int>, draw: () -> Unit) {
    scope.emit(RcPaintData(words))
    draw()
    scope.emit(RcPaintData(paint.restoring(words)))
  }

  /** Cuts what [draw] draws off at the sides, at [top] and at [bottom]. */
  private inline fun clipped(top: RcFloatWord, bottom: RcFloatWord, draw: () -> Unit) {
    scope.emit(RcNoArg(RcOpcodes.MATRIX_SAVE))
    scope.emit(RcDraw4(RcOpcodes.CLIP_RECT, ZERO, top, width, bottom))
    draw()
    scope.emit(RcNoArg(RcOpcodes.MATRIX_RESTORE))
  }

  /** What [expression] comes to, as a word to use elsewhere. */
  private fun float(expression: List<RcFloatWord>): RcFloatWord {
    val id = scope.newId()
    scope.emitFloat(id, expression)
    return RcFloats.value(id)
  }

  /**
   * Draws [shape] over the whole component. No operation stretches a path without its lines getting
   * wider too, but one goes from a path to another by a share of the way: from the corner to a very
   * wide and a very high copy of it, and then halfway between those two.
   */
  private fun draw(shape: Shape) {
    if (shape.isEmpty) return
    val none = shape.declare(0f, 0f)
    val wide = shape.declare(FAR, 0f)
    val high = shape.declare(0f, FAR)
    val share = RcFloats.literal(2 / FAR)
    val across = scope.newId()
    scope.emit(RcPathTween(across, none, wide, float(listOf(width, share, RcFloats.MULTIPLY))))
    val along = scope.newId()
    scope.emit(RcPathTween(along, none, high, float(listOf(height, share, RcFloats.MULTIPLY))))
    val whole = scope.newId()
    scope.emit(RcPathTween(whole, across, along, RcFloats.literal(0.5f)))
    scope.emit(RcIdOperation(RcOpcodes.DRAW_PATH, whole))
  }

  /** A path whose places are from 0 to 1 of the component's width and height. */
  private inner class Shape {
    private val commands = ArrayList<Int>()
    private val xs = ArrayList<Float>()
    private val ys = ArrayList<Float>()

    val isEmpty: Boolean
      get() = commands.isEmpty()

    fun move(x: Float, y: Float) = add(RcPathCommands.MOVE, x, y)

    fun line(x: Float, y: Float) = add(RcPathCommands.LINE, x, y)

    fun close() = add(RcPathCommands.CLOSE, 0f, 0f)

    fun trace(run: RcTimeRun, first: Boolean) {
      for (i in 0..<run.size) {
        val y = frame.y(run.value(i))
        if (i == 0 && first) move(run.x(i), y) else line(run.x(i), y)
      }
    }

    private fun add(command: Int, x: Float, y: Float) {
      commands += command
      xs += x
      ys += y
    }

    /** The id of this path, [across] wide and [along] high. */
    fun declare(across: Float, along: Float): Int {
      val words = ArrayList<RcFloatWord>()
      for (i in commands.indices) {
        words += RcFloatWord(PATH_COMMAND or commands[i])
        if (commands[i] == RcPathCommands.CLOSE) continue
        if (commands[i] == RcPathCommands.LINE) {
          // Where the line starts, which players don't read.
          words += ZERO
          words += ZERO
        }
        words += RcFloats.literal(xs[i] * across)
        words += RcFloats.literal(ys[i] * along)
      }
      val id = scope.newId()
      scope.declare(RcPathData(id, words))
      return id
    }
  }

  private companion object {
    val ZERO = RcFloats.literal(0f)

    /** Beyond the size of any component, so that the share of the way to it is less than 1. */
    const val FAR = 16_384f

    /** A path's words are numbers but for its commands. */
    const val PATH_COMMAND = 0x7fc00000

    /** The most values a list has. */
    const val MAX_LIST = 2_000
  }
}
