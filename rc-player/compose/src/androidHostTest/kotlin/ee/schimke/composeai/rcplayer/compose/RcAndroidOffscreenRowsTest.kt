package ee.schimke.composeai.rcplayer.compose

import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.JUnit4RulesContext
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.integration.robolectric.RobolectricTestSuiteContent
import de.infix.testBalloon.integration.robolectric.robolectric
import de.infix.testBalloon.integration.robolectric.robolectricTestSuite
import ee.schimke.composeai.rcplayer.editstream.RcChangeset
import ee.schimke.composeai.rcplayer.editstream.RcWireIndex
import ee.schimke.composeai.rcplayer.protocol.RcBackgroundModifier
import ee.schimke.composeai.rcplayer.protocol.RcBoxLayout
import ee.schimke.composeai.rcplayer.protocol.RcColumnLayout
import ee.schimke.composeai.rcplayer.protocol.RcDimensionType
import ee.schimke.composeai.rcplayer.protocol.RcDocument
import ee.schimke.composeai.rcplayer.protocol.RcDocumentCodec
import ee.schimke.composeai.rcplayer.protocol.RcFloatWord
import ee.schimke.composeai.rcplayer.protocol.RcHeader
import ee.schimke.composeai.rcplayer.protocol.RcHeightModifier
import ee.schimke.composeai.rcplayer.protocol.RcLayoutContent
import ee.schimke.composeai.rcplayer.protocol.RcNoArg
import ee.schimke.composeai.rcplayer.protocol.RcOpcodes
import ee.schimke.composeai.rcplayer.protocol.RcRootLayout
import ee.schimke.composeai.rcplayer.protocol.RcVersion
import ee.schimke.composeai.rcplayer.protocol.RcWidthModifier
import kotlin.math.roundToInt
import kotlin.test.assertEquals

/**
 * On Android, whose layers are render nodes and whose draw is the view system's: a list's rows that
 * were skipped while off screen ([RcVisibleWindow]) are there on the first draw after a jump.
 */
val RcAndroidOffscreenRowsTest by testSuite {
  robolectricTestSuite<RcAndroidOffscreenRowsTestContent>(
    "API 35",
    testConfig =
      TestConfig.robolectric {
        sdk = 35
        qualifiers = "w200dp-h200dp-mdpi"
        application = android.app.Application::class
      },
  )
}

internal class RcAndroidOffscreenRowsTestContent :
  RobolectricTestSuiteContent({
    testFixture {
      object : JUnit4RulesContext() {
        val rule = rule(createAndroidComposeRule<ComponentActivity>())
      }
    } asContextForEach
      {
        test("a jump to skipped rows draws them") {
          val scroll = ScrollState(0)
          val plain = RcDocumentCodec.encode(rows(red = 0f))
          val red = RcDocumentCodec.encode(rows(red = 1f))
          val live = RcLiveDocument(plain)
          val change =
            RcChangeset.derive(RcWireIndex.of(plain), RcWireIndex.of(red), remap = false)
          val back = RcChangeset.derive(RcWireIndex.of(red), RcWireIndex.of(plain), remap = false)
          rule.setContent {
            Box(Modifier.size(100.dp, 200.dp).verticalScroll(scroll)) {
              RcComposePlayer(live)
            }
          }
          // Through the hardware renderer, which plays back the layers as they were last recorded.
          // `View.draw` into a bitmap would draw every one of them again.
          System.setProperty("robolectric.pixelCopyRenderMode", "hardware")
          fun draw(): PixelMap {
            rule.waitForIdle()
            return rule.onRoot().captureToImage().toPixelMap()
          }
          draw()
          listOf(0, 30, 3, 50, 0).forEachIndexed { step, row ->
            // The first row changes, so the list is drawn again where it is, skipping what is far.
            rule.runOnIdle { live.applyChangeset(if (step % 2 == 0) change else back) }
            draw()
            rule.runOnIdle { scroll.dispatchRawDelta((row * ROW - scroll.value).toFloat()) }
            val pixels = draw()
            // The 5 rows from the one scrolled to, in the colour each says it is.
            for (index in 0 until 5) {
              val green = (pixels[50, index * ROW + ROW / 2].green * 255).roundToInt()
              assertEquals((row + index) * 4, green, "row ${row + index} after a jump to $row")
            }
          }
        }
      }
  })

private const val ROWS = 60
private const val ROW = 40

/** [ROWS] rows, each with its number in its green; the first with [red] as well. */
private fun rows(red: Float): RcDocument {
  val end = RcNoArg(RcOpcodes.CONTAINER_END)
  fun word(value: Float) = RcFloatWord.literal(value)
  return RcDocument(
    RcHeader(RcVersion(1, 1, 0), legacyWidth = 100, legacyHeight = 200, modern = false),
    buildList {
      add(RcRootLayout(1))
      add(RcLayoutContent(2))
      add(RcColumnLayout(3, -1, 1, 4, word(0f)))
      add(RcLayoutContent(4))
      for (row in 0 until ROWS) {
        add(RcBoxLayout(100 + row * 2, -1, 1, 4))
        add(RcWidthModifier(RcDimensionType.EXACT, word(100f)))
        add(RcHeightModifier(RcDimensionType.EXACT, word(ROW.toFloat())))
        add(
          RcBackgroundModifier(
            flags = 0,
            colorId = 0,
            reserved1 = 0,
            reserved2 = 0,
            red = word(if (row == 0) red else 0f),
            green = word(row * 4 / 255f),
            blue = word(0f),
            alpha = word(1f),
            shapeType = RcBackgroundModifier.SHAPE_RECTANGLE,
          ),
        )
        add(RcLayoutContent(101 + row * 2))
        add(end)
        add(end)
      }
      repeat(4) { add(end) }
    },
  )
}
