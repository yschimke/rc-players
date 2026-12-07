package ee.schimke.composeai.rcplayer.compose

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import ee.schimke.composeai.rcplayer.editstream.RcEditEncoder
import ee.schimke.composeai.rcplayer.protocol.RcCanvasLayout
import ee.schimke.composeai.rcplayer.protocol.RcClickModifier
import ee.schimke.composeai.rcplayer.protocol.RcDimensionType
import ee.schimke.composeai.rcplayer.protocol.RcDocument
import ee.schimke.composeai.rcplayer.protocol.RcDocumentCodec
import ee.schimke.composeai.rcplayer.protocol.RcDraw4
import ee.schimke.composeai.rcplayer.protocol.RcFloatWord
import ee.schimke.composeai.rcplayer.protocol.RcHeader
import ee.schimke.composeai.rcplayer.protocol.RcHeightModifier
import ee.schimke.composeai.rcplayer.protocol.RcIntegerConstant
import ee.schimke.composeai.rcplayer.protocol.RcLayoutContent
import ee.schimke.composeai.rcplayer.protocol.RcNoArg
import ee.schimke.composeai.rcplayer.protocol.RcOpcodes
import ee.schimke.composeai.rcplayer.protocol.RcPaintData
import ee.schimke.composeai.rcplayer.protocol.RcRootLayout
import ee.schimke.composeai.rcplayer.protocol.RcTextData
import ee.schimke.composeai.rcplayer.protocol.RcValueIntegerChangeAction
import ee.schimke.composeai.rcplayer.protocol.RcVersion
import ee.schimke.composeai.rcplayer.protocol.RcVisibilityModifier
import ee.schimke.composeai.rcplayer.protocol.RcWidthModifier
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The player's own state outlives the versions of an [RcLiveDocument]: a box a click hid stays
 * hidden when an edit changes something else (docs/design/RC_STREAM.md, "Keep the player's state").
 */
@OptIn(ExperimentalRcPlayerApi::class, ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class RcLiveDocumentStateTest {
  /** A red box that hides itself when clicked; [label] is a text nothing draws. */
  private fun version(label: String): ByteArray {
    val end = RcNoArg(RcOpcodes.CONTAINER_END)
    return RcDocumentCodec.encode(
      RcDocument(
        RcHeader(RcVersion(1, 0, 0), legacyWidth = 20, legacyHeight = 20, modern = false),
        listOf(
          RcIntegerConstant(60, 1),
          RcTextData(200, label),
          RcRootLayout(1),
          RcLayoutContent(2),
          RcCanvasLayout(3, 30),
          RcWidthModifier(RcDimensionType.EXACT, RcFloatWord.literal(20f)),
          RcHeightModifier(RcDimensionType.EXACT, RcFloatWord.literal(20f)),
          RcVisibilityModifier(60),
          RcClickModifier,
          RcValueIntegerChangeAction(60, 0),
          end,
          RcNoArg(RcOpcodes.CANVAS_OPERATIONS),
          RcPaintData(listOf(4, 0xffff0000.toInt())),
          RcDraw4(
            RcOpcodes.DRAW_RECT,
            RcFloatWord.literal(0f),
            RcFloatWord.literal(0f),
            RcFloatWord.literal(20f),
            RcFloatWord.literal(20f),
          ),
          end,
          end,
          end,
          end,
        ),
      ),
    )
  }

  private fun SkikoComposeUiTest.settle() {
    mainClock.advanceTimeBy(1_000)
    waitForIdle()
  }

  private fun SkikoComposeUiTest.boxAlpha(): Float =
    onRoot().captureToImage().toPixelMap()[10, 10].alpha

  /** Plays version 1, clicks the box away, then moves to version 2 by [next]. */
  private fun hiddenThen(next: (RcLiveDocument, ByteArray, ByteArray) -> Unit): Float {
    var alpha = Float.NaN
    runSkikoComposeUiTest(size = Size(20f, 20f), density = Density(1f)) {
      mainClock.autoAdvance = false
      val v1 = version("one")
      val v2 = version("two")
      val live = RcLiveDocument(v1)
      setContent { RcComposePlayer(live, Modifier.fillMaxSize()) }
      settle()
      assertTrue(boxAlpha() > .95f, "the box starts visible")
      onNode(hasClickAction()).performTouchInput { click() }
      settle()
      assertTrue(boxAlpha() < .05f, "the click hid the box")
      next(live, v1, v2)
      settle()
      alpha = boxAlpha()
    }
    return alpha
  }

  @Test
  fun anEditKeepsWhatAClickChanged() {
    val alpha = hiddenThen { live, v1, v2 ->
      val encoder = RcEditEncoder()
      encoder.encode(v1)
      live.applyEdits(encoder.encode(v2))
    }
    assertTrue(alpha < .05f, "the edit brought the hidden box back")
  }

  @Test
  fun aReplacedDocumentStartsAfresh() {
    val alpha = hiddenThen { live, _, v2 -> live.replace(v2) }
    assertTrue(alpha > .95f, "a replaced document kept the last one's state")
  }
}
