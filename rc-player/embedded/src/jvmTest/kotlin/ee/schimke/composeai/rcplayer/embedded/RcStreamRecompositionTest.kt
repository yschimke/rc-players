package ee.schimke.composeai.rcplayer.embedded

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import ee.schimke.composeai.rccreation.bridge.rcDocumentStream
import ee.schimke.composeai.rccreation.compose.capture.RemoteCreationDisplayInfo
import ee.schimke.composeai.rccreation.compose.layout.RemoteBox
import ee.schimke.composeai.rccreation.compose.layout.RemoteColumn
import ee.schimke.composeai.rccreation.compose.layout.RemoteText
import ee.schimke.composeai.rccreation.compose.modifier.RemoteModifier
import ee.schimke.composeai.rccreation.compose.modifier.background
import ee.schimke.composeai.rccreation.compose.modifier.height
import ee.schimke.composeai.rccreation.compose.modifier.width
import ee.schimke.composeai.rccreation.compose.state.DeclaredRemoteColor
import ee.schimke.composeai.rccreation.compose.state.DeclaredRemoteFloat
import ee.schimke.composeai.rccreation.compose.state.RemoteColor
import ee.schimke.composeai.rccreation.compose.state.rf
import ee.schimke.composeai.rccreation.compose.state.rs
import ee.schimke.composeai.rcplayer.compose.RcStreamPlayer
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * What a creator's recomposition costs a player that follows it as a stream (`RC_STREAM.md`): a
 * colour and a size that come from state, declared with [DeclaredRemoteColor] and
 * [DeclaredRemoteFloat], change only their declarations, so the player takes the version in place
 * and recomposes none of the layout; written as literals, they change the layout's operations and
 * the player recomposes every component.
 */
@OptIn(ExperimentalTestApi::class)
class RcStreamRecompositionTest {
  @Test
  fun declaredValuesFromStateRecomposeNoLayout() {
    val (declared, literal) = recompositions(declared = true) to recompositions(declared = false)
    assertTrue(literal >= LABELS, "literal values recomposed only $literal layout nodes")
    assertEquals(0, declared, "declared values recomposed $declared layout nodes")
  }

  /** Layout nodes the player recomposed for a change of the swatch's colour and width. */
  private fun recompositions(declared: Boolean): Int {
    var result = -1
    runSkikoComposeUiTest(Size(200f, 200f), Density(1f)) {
      val wide = mutableIntStateOf(0)
      val upstream = Channel<RcStreamMessage.Upstream>(Channel.UNLIMITED)
      val stream =
        rcDocumentStream(RemoteCreationDisplayInfo(200, 200, 160), upstream.receiveAsFlow()) {
          val on = wide.intValue == 1
          val argb = (if (on) Color.Blue else Color.Red).toArgb()
          val width = if (on) 150f else 50f
          RemoteColumn {
            RemoteBox(
              RemoteModifier.width(if (declared) DeclaredRemoteFloat(width) else width.rf)
                .height(40.rf)
                .background(if (declared) DeclaredRemoteColor(argb) else RemoteColor(argb)),
            ) {}
            repeat(LABELS) { RemoteText("Label $it".rs) }
          }
        }
      setContent {
        RcStreamPlayer(stream, onUpstream = { upstream.trySend(it) }, Modifier.fillMaxSize())
      }
      awaitPixel(10, 10, Color.Red)
      settle()
      result = countingLayoutNodes {
        wide.intValue = 1
        awaitPixel(100, 10, Color.Blue)
        settle()
      }
    }
    return result
  }

  private fun SkikoComposeUiTest.pixel(x: Int, y: Int): Color =
    onRoot().captureToImage().toPixelMap()[x, y]

  private fun SkikoComposeUiTest.awaitPixel(x: Int, y: Int, color: Color) =
    waitUntil(timeoutMillis = 10_000) { pixel(x, y) == color }

  /** The stream and its acks run off the test's clock: real time for what they still owe. */
  private fun SkikoComposeUiTest.settle() {
    repeat(3) {
      Thread.sleep(150)
      waitForIdle()
    }
  }

  @OptIn(InternalComposeTracingApi::class)
  private fun countingLayoutNodes(block: () -> Unit): Int {
    var count = 0
    Composer.setTracer(
      object : CompositionTracer {
        override fun isTraceInProgress() = true

        override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {
          if (info.substringBefore(" (") == RENDER_LAYOUT_NODE) count++
        }

        override fun traceEventEnd() {}
      },
    )
    try {
      block()
    } finally {
      Composer.setTracer(
        object : CompositionTracer {
          override fun isTraceInProgress() = false

          override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {}

          override fun traceEventEnd() {}
        },
      )
    }
    return count
  }

  private companion object {
    const val LABELS = 5
    const val RENDER_LAYOUT_NODE = "ee.schimke.composeai.rcplayer.compose.RenderLayoutNode"
  }
}
