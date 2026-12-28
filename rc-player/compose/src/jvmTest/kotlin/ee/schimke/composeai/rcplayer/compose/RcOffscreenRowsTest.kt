@file:OptIn(ExperimentalRcPlayerApi::class, ExperimentalComposeUiApi::class)

package ee.schimke.composeai.rcplayer.compose

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.rcplayer.editstream.RcChangeset
import ee.schimke.composeai.rcplayer.editstream.RcWireIndex
import ee.schimke.composeai.rcplayer.protocol.RcAlignByModifier
import ee.schimke.composeai.rcplayer.protocol.RcBackgroundModifier
import ee.schimke.composeai.rcplayer.protocol.RcBorderModifier
import ee.schimke.composeai.rcplayer.protocol.RcBoxLayout
import ee.schimke.composeai.rcplayer.protocol.RcCanvasContent
import ee.schimke.composeai.rcplayer.protocol.RcCanvasLayout
import ee.schimke.composeai.rcplayer.protocol.RcColumnLayout
import ee.schimke.composeai.rcplayer.protocol.RcCoreText
import ee.schimke.composeai.rcplayer.protocol.RcDimensionType
import ee.schimke.composeai.rcplayer.protocol.RcDocument
import ee.schimke.composeai.rcplayer.protocol.RcDocumentCodec
import ee.schimke.composeai.rcplayer.protocol.RcDraw3
import ee.schimke.composeai.rcplayer.protocol.RcDraw4
import ee.schimke.composeai.rcplayer.protocol.RcFloatWord
import ee.schimke.composeai.rcplayer.protocol.RcHeader
import ee.schimke.composeai.rcplayer.protocol.RcHeightModifier
import ee.schimke.composeai.rcplayer.protocol.RcLayoutContent
import ee.schimke.composeai.rcplayer.protocol.RcNoArg
import ee.schimke.composeai.rcplayer.protocol.RcOffsetModifier
import ee.schimke.composeai.rcplayer.protocol.RcOpcodes
import ee.schimke.composeai.rcplayer.protocol.RcOperation
import ee.schimke.composeai.rcplayer.protocol.RcRootLayout
import ee.schimke.composeai.rcplayer.protocol.RcRowLayout
import ee.schimke.composeai.rcplayer.protocol.RcScrollModifier
import ee.schimke.composeai.rcplayer.protocol.RcSystemVariables
import ee.schimke.composeai.rcplayer.protocol.RcTextData
import ee.schimke.composeai.rcplayer.protocol.RcTextStyleProperty
import ee.schimke.composeai.rcplayer.protocol.RcTransform2
import ee.schimke.composeai.rcplayer.protocol.RcVersion
import ee.schimke.composeai.rcplayer.protocol.RcWidthModifier
import ee.schimke.composeai.rcplayer.protocol.RcZIndexModifier
import ee.schimke.composeai.rcplayer.trace.RcFrameStats
import ee.schimke.composeai.rcplayer.trace.RcTrace
import ee.schimke.composeai.rcplayer.trace.RcTraceRecorder
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.jetbrains.skia.Bitmap

/**
 * A list's rows outside the window are not drawn ([RcVisibleWindow]), and nothing shows it: at
 * every step of a scroll, and after every change, the pixels are those of a player that draws them
 * all (one with a draw observer does).
 */
val RcOffscreenRowsTest by testSuite {
  for (flatten in listOf(false, true)) testSuite(if (flatten) "flattened" else "components") {
    test("a scroll draws the same at every step") {
      compare({ list(scrolls = true, changed = it) }, flatten) {
        // Down past several windows, a few rows at a time, then back in jumps longer than one.
        repeat(20) { step { scroll(0f, 2f) } }
        repeat(6) { step { scroll(0f, -9f) } }
        repeat(3) { step { scroll(0f, 30f) } }
      }
    }

    test("a jump in the host's own scroll draws the same on its first frame") {
      val scroll = ScrollState(0)
      compare(
        { list(scrolls = false, changed = it) },
        flatten,
        host = { Modifier.fillMaxSize().verticalScroll(scroll) },
      ) {
        for (position in listOf(0, 90, 1500, 2150, 700, 2000, 0)) step {
          scroll.dispatchRawDelta((position - scroll.value).toFloat())
        }
      }
    }

    test("a host's layer that moves the list draws the same") {
      val shift = mutableFloatStateOf(0f)
      val scroll = ScrollState(0)
      compare(
        { list(scrolls = false, changed = it) },
        flatten,
        host = {
          Modifier.fillMaxSize().verticalScroll(scroll).graphicsLayer {
            translationY = shift.floatValue
            rotationZ = shift.floatValue / 100f
          }
        },
      ) {
        for (y in listOf(-300f, -1200f, -40f, 0f)) step { shift.floatValue = y }
      }
    }

    for (direction in LayoutDirection.entries) {
      test("a long row draws the same as it scrolls, $direction") {
        compare({ list(scrolls = true, horizontal = true, changed = it) }, flatten, direction) {
          val forward = if (direction == LayoutDirection.Ltr) 1f else -1f
          repeat(6) { step { scroll(9f * forward, 0f) } }
          // Jumps longer than the room beside the window.
          for (jump in listOf(80f, -120f, 120f, -120f)) step { scroll(jump * forward, 0f) }
        }
      }
    }

    test("a column too full for its window draws the same") {
      compare({ list(scrolls = false, fillsHeight = true, changed = it) }, flatten) { step {} }
    }

    test("a row changed off screen shows the change when it is scrolled to") {
      compare({ list(scrolls = true, changed = if (it < 0) it else 40) }, flatten) {
        repeat(12) { step { scroll(0f, 8f) } }
        repeat(12) { step { scroll(0f, -8f) } }
      }
    }
  }

  test("a change draws only the rows near the window") {
    val everything = rowsDrawnByAChange(drawsAll = true)
    assertTrue(everything >= ROWS, "$everything rows drawn")
    // The 5 rows of the window, the 256 px of room below it and the 30 px a bar reaches: 13 rows.
    assertEquals(everything / ROWS * 13, rowsDrawnByAChange(drawsAll = false))
  }

  test("a document that shows the time draws all of its rows") {
    // They would stop its ticks while they are away, and come back showing an old time.
    val clock = RcFloatWord(0x7fc00000 or RcSystemVariables.TIME_IN_SEC)
    assertEquals(RcSystemVariables.TIME_IN_SEC, clock.referencedId, "not a clock reference")
    val drawn = rowsDrawnByAChange(drawsAll = false, firstBar = clock)
    assertEquals(0, drawn % ROWS, "$drawn rows drawn")
  }

  test("a row that an offset moves into the window is drawn") {
    val moved = listOf<RcOperation>(RcOffsetModifier(word(0f), word(-ROW * 50)))
    compare({ list(scrolls = true, extra = mapOf(50 to moved), changed = it) }, flatten = false) {
      step {}
    }
  }

  for (flatten in listOf(false, true)) for ((name, drawing) in farDrawings) {
    test("a row far down that draws into the window is drawn, $name, flattened $flatten") {
      compare(
        { list(scrolls = true, canvas = true, drawings = mapOf(50 to drawing), changed = it) },
        flatten,
      ) {
        step {}
        step { scroll(0f, 3f) }
        step { scroll(0f, -3f) }
      }
    }
  }

  test("a child that its anchor puts far below its row is drawn") {
    fun anchored(id: Int, line: Float): List<RcOperation> =
      listOf(
        RcBoxLayout(id, -1, 1, 4),
        RcAlignByModifier(word(line), flags = 0),
        RcWidthModifier(RcDimensionType.EXACT, word(20f)),
        RcHeightModifier(RcDimensionType.EXACT, word(30f)),
        RcBorderModifier(
          flags = 0,
          colorId = 0,
          wireVersion = 1,
          reserved = 0,
          borderWidth = word(15f),
          roundedCorner = word(0f),
          red = word(1f),
          green = word(1f),
          blue = word(0f),
          alpha = word(1f),
          shapeType = RcBackgroundModifier.SHAPE_RECTANGLE,
        ),
        end,
      )
    val row =
      listOf(RcRowLayout(9001, -1, 1, 4, word(0f)), RcLayoutContent(9002)) +
        anchored(9003, line = 1200f) +
        anchored(9005, line = 0f) +
        listOf(end, end)
    // Over the rows it lands on, which are drawn after its own.
    val onTop = listOf(RcZIndexModifier(word(1f)))
    compare(
      { list(scrolls = true, contents = mapOf(2 to row), extra = mapOf(2 to onTop), changed = it) },
      flatten = false,
    ) {
      repeat(4) { step { scroll(0f, 26f) } }
    }
  }

  for ((name, moved) in movedRows) {
    test("a row that animates past the window is drawn all the way, $name") {
      compare(
        { list(scrolls = true, order = if (it < 0) (0 until ROWS).toList() else moved) },
        flatten = false,
      ) {
        repeat(4) { step { repeat(12) { see() } } }
      }
    }
  }

  for (flatten in listOf(false, true)) {
    test("a canvas's content that draws into the window is drawn, flattened $flatten") {
      val content =
        listOf(RcCanvasLayout(9001, -1), RcLayoutContent(9002), RcCanvasContent(9003)) +
          farDrawings.getValue("its coordinates") +
          listOf(end, end, end)
      compare(
        { list(scrolls = true, contents = mapOf(50 to content), changed = it) },
        flatten,
      ) {
        step {}
        step { scroll(0f, 3f) }
      }
    }

    test("a border centred on its row's edge is drawn as far as it reaches, flattened $flatten") {
      val border =
        RcBorderModifier(
          flags = 0,
          colorId = 0,
          wireVersion = 0,
          reserved = 0,
          borderWidth = word(3900f),
          roundedCorner = word(0f),
          red = word(1f),
          green = word(1f),
          blue = word(0f),
          alpha = word(0.5f),
          shapeType = RcBackgroundModifier.SHAPE_RECTANGLE,
        )
      compare(
        { list(scrolls = true, extra = mapOf(50 to listOf(border)), changed = it) },
        flatten,
      ) {
        step {}
        step { scroll(0f, 3f) }
      }
    }
  }

  test("a child that touches the window is in it") {
    val window = Rect(0f, 0f, 100f, 100f)
    assertFalse(window.leavesOut(Offset(0f, 100f), IntSize(10, 10), reach = 0f))
    assertFalse(window.leavesOut(Offset(0f, -10f), IntSize(10, 10), reach = 0f))
    assertTrue(window.leavesOut(Offset(0f, 101f), IntSize(10, 10), reach = 0f))
    assertTrue(window.leavesOut(Offset(-11f, 0f), IntSize(10, 10), reach = 0f))
    assertFalse(window.leavesOut(Offset(0f, 120f), IntSize(10, 10), reach = 20f))
    assertFalse(window.leavesOut(Offset(-30f, 0f), IntSize(10, 10), reach = 20f))
  }
}

private const val ROWS = 60
private const val ROW = 40f
private const val WIDTH = 120
private const val HEIGHT = 200

private val end = RcNoArg(RcOpcodes.CONTAINER_END)

private fun word(value: Float) = RcFloatWord.literal(value)

private fun bar(width: RcFloatWord): RcOperation =
  RcDraw4(RcOpcodes.DRAW_RECT, word(0f), word(0f), width, word(10f))

/** Orders of the rows in which one has gone far from where it was. */
private val movedRows =
  mapOf(
    "out of the window" to (0 until ROWS).toMutableList().apply { add(45, removeAt(1)) },
    "into the window" to (0 until ROWS).toMutableList().apply { add(1, removeAt(45)) },
  )

/** What row 50 draws near the top of the list, 2,000 px above its own box. */
private val farDrawings =
  mapOf(
    "its coordinates" to
      listOf<RcOperation>(
        RcDraw4(RcOpcodes.DRAW_RECT, word(40f), word(-1990f), word(90f), word(-1900f)),
      ),
    "a circle's radius" to listOf(RcDraw3(RcOpcodes.DRAW_CIRCLE, word(50f), word(0f), word(1950f))),
    "a transform" to
      listOf(
        RcNoArg(RcOpcodes.MATRIX_SAVE),
        RcTransform2(RcOpcodes.MATRIX_TRANSLATE, word(0f), word(-1990f)),
        RcDraw4(RcOpcodes.DRAW_RECT, word(40f), word(0f), word(90f), word(90f)),
        RcNoArg(RcOpcodes.MATRIX_RESTORE),
      ),
  )

/** [ROWS] rows of [ROW] px, no two alike: a colour each, and a number. */
private fun list(
  scrolls: Boolean,
  horizontal: Boolean = false,
  fillsHeight: Boolean = false,
  canvas: Boolean = false,
  drawings: Map<Int, List<RcOperation>> = emptyMap(),
  contents: Map<Int, List<RcOperation>> = emptyMap(),
  order: List<Int> = (0 until ROWS).toList(),
  changed: Int = -1,
  extra: Map<Int, List<RcOperation>> = emptyMap(),
): RcDocument =
  RcDocument(
    RcHeader(RcVersion(1, 1, 0), legacyWidth = WIDTH, legacyHeight = HEIGHT, modern = false),
    buildList {
      for (row in 0 until ROWS) add(RcTextData(1000 + row, "row $row"))
      add(RcRootLayout(1))
      add(RcLayoutContent(2))
      add(
        if (horizontal) RcRowLayout(3, -1, 1, 4, word(0f))
        else RcColumnLayout(3, -1, 1, 4, word(0f)),
      )
      if (scrolls || !horizontal) add(RcWidthModifier(RcDimensionType.FILL, word(1f)))
      if (scrolls || fillsHeight) add(RcHeightModifier(RcDimensionType.FILL, word(1f)))
      if (scrolls) {
        val direction = if (horizontal) RcScrollModifier.HORIZONTAL else RcScrollModifier.VERTICAL
        add(RcScrollModifier(direction, word(0f), word(0f), word(0f)))
        add(end)
      }
      add(RcLayoutContent(4))
      for (row in order) {
        val id = 100 + row * 10
        add(RcBoxLayout(id, -1, 1, 4))
        addAll(extra[row].orEmpty())
        add(RcWidthModifier(RcDimensionType.EXACT, word(if (horizontal) ROW else 100f)))
        add(RcHeightModifier(RcDimensionType.EXACT, word(ROW)))
        add(
          RcBackgroundModifier(
            flags = 0,
            colorId = 0,
            reserved1 = 0,
            reserved2 = 0,
            red = word(if (row == changed) 1f else row / 120f),
            green = word(row % 2 / 2f),
            blue = word(row % 7 / 7f),
            alpha = word(1f),
            shapeType = RcBackgroundModifier.SHAPE_RECTANGLE,
          ),
        )
        if (canvas) {
          add(RcNoArg(RcOpcodes.CANVAS_OPERATIONS))
          addAll(drawings[row] ?: listOf(bar(word(30f))))
          add(end)
        }
        add(RcLayoutContent(id + 1))
        addAll(contents[row].orEmpty())
        if (!canvas) {
          add(
            RcCoreText(
              textId = 1000 + row,
              properties =
                listOf(
                  RcTextStyleProperty.IntValue(1, id + 2),
                  RcTextStyleProperty.IntValue(2, id + 3),
                  RcTextStyleProperty.IntValue(3, 0xffffffff.toInt()),
                  RcTextStyleProperty.FloatValue(5, word(12f)),
                ),
            ),
          )
          add(end)
        }
        add(end)
        add(end)
      }
      repeat(4) { add(end) }
    },
  )

private class RowsPlayer(
  document: RcDocument,
  drawsAll: Boolean,
  flatten: Boolean = false,
  direction: LayoutDirection = LayoutDirection.Ltr,
  host: () -> Modifier = { Modifier.fillMaxSize() },
) {
  val live = RcLiveDocument(RcDocumentCodec.encode(document))
  private var time = 0L

  /** Where a step puts the frames it draws of its own ([see]). */
  var seen: MutableList<IntArray>? = null
  private val scene =
    ImageComposeScene(WIDTH, HEIGHT, Density(1f)) {
      CompositionLocalProvider(
        LocalLayoutDirection provides direction,
        LocalRcDeferLayoutAnimations provides flatten,
        LocalRcFlattenLayout provides flatten,
        LocalRcDrawObserver provides if (drawsAll) RcDrawObserver {} else null,
      ) {
        Box(host()) { RcComposePlayer(live) }
      }
    }

  /**
   * Drags the content by [x] and [y] lots of 12 px, towards its end when positive, and lets go once
   * it is still. All on the scene's clock: a mouse wheel's scroll goes by the real one, so that a
   * slow machine would scroll differently.
   */
  fun scroll(x: Float, y: Float) {
    val from = Offset(50f, 50f)
    val to = from - Offset(x, y) * 12f
    fun send(type: PointerEventType, at: Offset) {
      time += 100_000_000L
      scene.sendPointerEvent(type, at, timeMillis = time / 1_000_000, type = PointerType.Touch)
    }
    send(PointerEventType.Press, from)
    send(PointerEventType.Move, (from + to) / 2f)
    send(PointerEventType.Move, to)
    send(PointerEventType.Move, to)
    send(PointerEventType.Release, to)
  }

  /** Draws a frame within a step, to be compared like the others. */
  fun see() {
    seen?.add(frame())
  }

  fun frame(): IntArray {
    Snapshot.sendApplyNotifications()
    time += 16_000_000L
    val image = scene.render(time)
    val bitmap = Bitmap().apply { allocN32Pixels(WIDTH, HEIGHT) }
    check(image.readPixels(bitmap))
    image.close()
    return IntArray(WIDTH * HEIGHT) { bitmap.getColor(it % WIDTH, it / WIDTH) }
  }

  fun close() = scene.close()
}

/** How many rows' canvases are drawn, over a few frames, once one row near the top changes. */
private fun rowsDrawnByAChange(drawsAll: Boolean, firstBar: RcFloatWord = word(30f)): Int {
  fun document(changed: Int) =
    list(
      scrolls = true,
      canvas = true,
      drawings = mapOf(0 to listOf(bar(firstBar))),
      changed = changed,
    )
  val before = RcWireIndex.of(RcDocumentCodec.encode(document(changed = -1)))
  val after = RcWireIndex.of(RcDocumentCodec.encode(document(changed = 1)))
  val change = RcChangeset.derive(before, after, remap = false)
  val previous = RcTrace.recorder
  val recorder = RcTraceRecorder()
  RcTrace.recorder = recorder
  val player = RowsPlayer(document(changed = -1), drawsAll)
  try {
    // Each frame's count as its root draws, and what a layer recorded without the root adds to.
    fun counted() =
      recorder
        .counterSamples()
        .filter { it.name == RcFrameStats.DRAW_COMMANDS }
        .sumOf { it.value }
        .toInt() + (RcFrameStats.current?.drawCommands ?: 0)
    repeat(3) { player.frame() }
    val already = counted()
    player.live.applyChangeset(change)
    repeat(3) { player.frame() }
    return counted() - already
  } finally {
    RcTrace.recorder = previous
    RcFrameStats.current = null
    player.close()
  }
}

private class Steps {
  val steps = ArrayList<RowsPlayer.() -> Unit>()

  fun step(action: RowsPlayer.() -> Unit) {
    steps += action
  }
}

/**
 * Plays [script] on a player that skips and one that draws all: the same frames, one by one.
 *
 * Between steps a row of [document] changes (it is given which, or -1): the list is then drawn
 * again where it is, which is when rows are skipped, and the next step has to bring them back.
 */
private fun compare(
  document: (changed: Int) -> RcDocument,
  flatten: Boolean,
  direction: LayoutDirection = LayoutDirection.Ltr,
  host: () -> Modifier = { Modifier.fillMaxSize() },
  script: Steps.() -> Unit,
) {
  val steps = Steps().apply(script).steps
  val plain = RcWireIndex.of(RcDocumentCodec.encode(document(-1)))
  val changed = RcWireIndex.of(RcDocumentCodec.encode(document(1)))
  val change = RcChangeset.derive(plain, changed, remap = false)
  val back = RcChangeset.derive(changed, plain, remap = false)
  fun play(drawsAll: Boolean): List<IntArray> {
    val player = RowsPlayer(document(-1), drawsAll, flatten, direction, host)
    try {
      return buildList {
        repeat(2) { add(player.frame()) }
        steps.forEachIndexed { index, step ->
          player.live.applyChangeset(if (index % 2 == 0) change else back)
          repeat(2) { add(player.frame()) }
          player.seen = this
          step(player)
          // The frame the step lands on, and those of what it set moving.
          repeat(3) { add(player.frame()) }
        }
      }
    } finally {
      player.close()
    }
  }
  val all = play(drawsAll = true)
  val skipping = play(drawsAll = false)
  if (steps.size > 1) {
    // More than the two looks the changing row alone gives it.
    assertTrue(all.distinctBy { it.contentHashCode() }.size > 2, "nothing moved")
  }
  all.forEachIndexed { index, frame ->
    assertContentEquals(frame, skipping[index], "frame $index of ${all.size}")
  }
}
