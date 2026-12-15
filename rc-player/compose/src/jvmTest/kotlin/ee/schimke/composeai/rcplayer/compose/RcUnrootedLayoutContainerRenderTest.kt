package ee.schimke.composeai.rcplayer.compose

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import ee.schimke.composeai.rcplayer.protocol.RcDocument
import ee.schimke.composeai.rcplayer.protocol.RcDraw4
import ee.schimke.composeai.rcplayer.protocol.RcFloatWord
import ee.schimke.composeai.rcplayer.protocol.RcHeader
import ee.schimke.composeai.rcplayer.protocol.RcNoArg
import ee.schimke.composeai.rcplayer.protocol.RcOpcodes
import ee.schimke.composeai.rcplayer.protocol.RcTextData
import ee.schimke.composeai.rcplayer.protocol.RcTextLayout
import ee.schimke.composeai.rcplayer.protocol.RcTouchCancelModifier
import ee.schimke.composeai.rcplayer.protocol.RcTouchDownModifier
import ee.schimke.composeai.rcplayer.protocol.RcTouchUpModifier
import ee.schimke.composeai.rcplayer.protocol.RcValueFloatChangeAction
import ee.schimke.composeai.rcplayer.protocol.RcVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import org.jetbrains.skia.Bitmap

/**
 * Component and modifier containers with no `RootLayoutComponent` around them
 * (`interactivity_touch_down_up_cancel`, `text_style_and_layout_text`). AndroidX applies them in
 * its paint loop without measuring them, so they paint at zero size and their event actions never
 * run; the canvas operations around them still draw.
 */
class RcUnrootedLayoutContainerRenderTest {
  @Test
  fun unrootedComponentsAndModifiersDrawNothingAndTheCanvasStillDraws() {
    val end = RcNoArg(RcOpcodes.CONTAINER_END)
    val document =
      RcDocument(
        RcHeader(RcVersion(1, 0, 0), legacyWidth = 100, legacyHeight = 100, modern = false),
        listOf(
          RcTouchDownModifier,
          RcValueFloatChangeAction(61, RcFloatWord.literal(21f)),
          end,
          RcTouchUpModifier,
          end,
          RcTouchCancelModifier,
          end,
          RcTextData(1, "unrooted"),
          RcTextLayout(
            componentId = 20,
            animationId = 0,
            textId = 1,
            color = -1,
            fontSize = RcFloatWord.literal(18f),
            fontStyle = 0,
            fontWeight = RcFloatWord.literal(400f),
            fontFamilyId = 0,
            textAlignAndFlags = 1,
            overflow = 0,
            maxLines = 1,
          ),
          end,
          RcDraw4(
            RcOpcodes.DRAW_RECT,
            RcFloatWord.literal(0f),
            RcFloatWord.literal(0f),
            RcFloatWord.literal(50f),
            RcFloatWord.literal(50f),
          ),
        ),
      )

    val scene =
      ImageComposeScene(width = 100, height = 100, density = Density(1f)) {
        RcComposePlayer(document)
      }
    try {
      val bitmap = Bitmap().apply { allocN32Pixels(100, 100) }
      check(scene.render(0L).readPixels(bitmap))
      assertNotEquals(0, bitmap.getColor(10, 10))
      assertEquals(0, bitmap.getColor(80, 80))
    } finally {
      scene.close()
    }
  }
}
