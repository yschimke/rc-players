package ee.schimke.composeai.rcplayer.compose

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.unit.Density
import ee.schimke.composeai.rcplayer.protocol.RcBitmapData
import ee.schimke.composeai.rcplayer.protocol.RcCanvasLayout
import ee.schimke.composeai.rcplayer.protocol.RcDimensionType
import ee.schimke.composeai.rcplayer.protocol.RcDocument
import ee.schimke.composeai.rcplayer.protocol.RcDrawBitmap
import ee.schimke.composeai.rcplayer.protocol.RcDrawBitmapInt
import ee.schimke.composeai.rcplayer.protocol.RcDrawBitmapScaled
import ee.schimke.composeai.rcplayer.protocol.RcFloatWord
import ee.schimke.composeai.rcplayer.protocol.RcHeader
import ee.schimke.composeai.rcplayer.protocol.RcHeightModifier
import ee.schimke.composeai.rcplayer.protocol.RcLayoutContent
import ee.schimke.composeai.rcplayer.protocol.RcNamedVariable
import ee.schimke.composeai.rcplayer.protocol.RcNoArg
import ee.schimke.composeai.rcplayer.protocol.RcOpcodes
import ee.schimke.composeai.rcplayer.protocol.RcOperation
import ee.schimke.composeai.rcplayer.protocol.RcRootLayout
import ee.schimke.composeai.rcplayer.protocol.RcVersion
import ee.schimke.composeai.rcplayer.protocol.RcWidthModifier
import ee.schimke.composeai.rcplayer.runtime.RcNamedValue
import ee.schimke.composeai.rcplayer.runtime.RcPlayerState
import kotlin.test.Test
import kotlin.test.assertEquals
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Color
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image

/**
 * A host sets a named bitmap (`IMAGE_TYPE`) as encoded bytes, [RcNamedValue.Image], and the player
 * draws it wherever the document draws that bitmap: a watch face's photo or a hand the wearer
 * picks, swapped without capturing the document again. Clearing it brings the document's back.
 */
class RcNamedImageOverrideTest {
  private fun png(color: Int, size: Int = 4): ByteArray {
    val bitmap =
      Bitmap().apply {
        allocN32Pixels(size, size)
        erase(color)
      }
    return Image.makeFromBitmap(bitmap).encodeToData(EncodedImageFormat.PNG)!!.bytes
  }

  private val document =
    RcDocument(
      RcHeader(RcVersion(1, 0, 0), legacyWidth = SIZE, legacyHeight = SIZE, modern = false),
      listOf(
        RcBitmapData(
          IMAGE_ID,
          4,
          4,
          RcBitmapData.TYPE_PNG,
          RcBitmapData.ENCODING_INLINE,
          png(Color.RED),
        ),
        RcNamedVariable(IMAGE_ID, RcNamedVariable.IMAGE_TYPE, "USER:photo"),
        RcDrawBitmap(
          IMAGE_ID,
          RcFloatWord.literal(0f),
          RcFloatWord.literal(0f),
          RcFloatWord.literal(SIZE.toFloat()),
          RcFloatWord.literal(SIZE.toFloat()),
          0,
        ),
      ),
    )

  @Test
  fun aHostImageDrawsInPlaceOfTheDocumentsAndClearingRestoresIt() {
    val namedValues = mutableStateMapOf<String, RcNamedValue>()
    val scene =
      ImageComposeScene(SIZE, SIZE, Density(1f)) {
        RcComposePlayer(document, Modifier.fillMaxSize(), namedValues = namedValues)
      }
    try {
      assertEquals(Color.RED, scene.centre(0L), "the document's own bitmap")
      namedValues["USER:photo"] = RcNamedValue.Image(png(Color.BLUE))
      assertEquals(Color.BLUE, scene.centre(FRAME), "the host's bitmap, set by name")
      namedValues.remove("USER:photo")
      assertEquals(Color.RED, scene.centre(2 * FRAME), "the document's again, once cleared")
    } finally {
      scene.close()
    }
  }

  /**
   * A layout document redraws per value: only what read a value draws again when it moves. The
   * canvas drawing the bitmap reads the image id, so setting and clearing the image redraws it.
   */
  @Test
  fun aLayoutDocumentRedrawsTheCanvasThatDrawsTheNamedImage() {
    val size = RcFloatWord.literal(SIZE.toFloat())
    val end = RcNoArg(RcOpcodes.CONTAINER_END)
    val layout =
      RcDocument(
        RcHeader(RcVersion(1, 0, 0), legacyWidth = SIZE, legacyHeight = SIZE, modern = false),
        document.operations.take(2) +
          listOf(
            RcRootLayout(1),
            RcLayoutContent(2),
            RcCanvasLayout(3, animationId = -1),
            RcWidthModifier(RcDimensionType.EXACT, size),
            RcHeightModifier(RcDimensionType.EXACT, size),
            RcNoArg(RcOpcodes.CANVAS_OPERATIONS),
            document.operations[2],
            end,
            end,
            end,
            end,
          ),
      )
    val namedValues = mutableStateMapOf<String, RcNamedValue>()
    val scene =
      ImageComposeScene(SIZE, SIZE, Density(1f)) {
        RcComposePlayer(layout, Modifier.fillMaxSize(), namedValues = namedValues)
      }
    try {
      assertEquals(Color.RED, scene.centre(0L), "the document's own bitmap")
      namedValues["USER:photo"] = RcNamedValue.Image(png(Color.BLUE))
      assertEquals(Color.BLUE, scene.centre(FRAME), "the host's bitmap, set by name")
      namedValues.remove("USER:photo")
      assertEquals(Color.RED, scene.centre(2 * FRAME), "the document's again, once cleared")
    } finally {
      scene.close()
    }
  }

  /**
   * A host image of another size than the document's draws whole: the document's draws name source
   * rectangles in its own bitmap's pixels (a 64 x 64 placeholder frame, say), which an 8 x 8 icon
   * from a provider does not have. Both the int and the scaled draws, as a watch face uses them.
   */
  @Test
  fun aHostImageOfAnotherSizeDrawsWhole() {
    val big = RcFloatWord.literal(SIZE.toFloat())
    val zero = RcFloatWord.literal(0f)
    val doc = { draw: RcOperation ->
      RcDocument(
        RcHeader(RcVersion(1, 0, 0), legacyWidth = SIZE, legacyHeight = SIZE, modern = false),
        listOf(
          RcBitmapData(
            IMAGE_ID,
            SIZE,
            SIZE,
            RcBitmapData.TYPE_PNG,
            RcBitmapData.ENCODING_INLINE,
            png(Color.RED, SIZE),
          ),
          RcNamedVariable(IMAGE_ID, RcNamedVariable.IMAGE_TYPE, "USER:photo"),
          draw,
        ),
      )
    }
    val draws =
      listOf(
        RcDrawBitmapInt(IMAGE_ID, 0, 0, SIZE, SIZE, 0, 0, SIZE, SIZE, 0),
        RcDrawBitmapScaled(
          IMAGE_ID,
          zero,
          zero,
          big,
          big,
          zero,
          zero,
          big,
          big,
          0,
          RcFloatWord.literal(1f),
          0,
        ),
      )
    for (draw in draws) {
      val namedValues =
        mutableStateMapOf<String, RcNamedValue>(
          "USER:photo" to RcNamedValue.Image(png(Color.BLUE, 2)),
        )
      val scene =
        ImageComposeScene(SIZE, SIZE, Density(1f)) {
          RcComposePlayer(doc(draw), Modifier.fillMaxSize(), namedValues = namedValues)
        }
      try {
        assertEquals(
          Color.BLUE,
          scene.centre(0L),
          "a 2 x 2 host image through ${draw::class.simpleName}",
        )
        assertEquals(
          Color.BLUE,
          scene.corner(0L),
          "the whole of it, to the corner, through ${draw::class.simpleName}",
        )
      } finally {
        scene.close()
      }
    }
  }

  /**
   * The host image keeps its own size and aspect: what reads it whole (an `ImageLayout` sizing to
   * its content, or fitting it) sees a 2:1 photo as 2:1, not squeezed into the document's square.
   * Only draws in the document bitmap's pixels scale their source rectangle.
   */
  @Test
  fun aHostImageKeepsItsOwnSizeForWholeImageReaders() {
    val wide =
      Image.makeFromBitmap(
          Bitmap().apply {
            allocN32Pixels(8, 4)
            erase(Color.BLUE)
          },
        )
        .encodeToData(EncodedImageFormat.PNG)!!
        .bytes
    val state = RcPlayerState(document)
    state.setNamedValue("USER:photo", RcNamedValue.Image(wide))
    val square =
      Bitmap()
        .apply {
          allocN32Pixels(SIZE, SIZE)
          erase(Color.RED)
        }
        .asComposeImageBitmap()
    val images = RcHostImages(mutableMapOf(IMAGE_ID to square), state)
    val drawn = checkNotNull(images[IMAGE_ID])
    assertEquals(8 to 4, drawn.width to drawn.height, "the host image at its own size")
    assertEquals(8f / SIZE to 4f / SIZE, images.sourceScale(IMAGE_ID))
  }

  @Test
  fun bytesThatDoNotDecodeLeaveTheDocumentsBitmap() {
    val namedValues =
      mutableStateMapOf<String, RcNamedValue>(
        "USER:photo" to RcNamedValue.Image(byteArrayOf(1, 2, 3)),
      )
    val scene =
      ImageComposeScene(SIZE, SIZE, Density(1f)) {
        RcComposePlayer(document, Modifier.fillMaxSize(), namedValues = namedValues)
      }
    try {
      assertEquals(Color.RED, scene.centre(0L))
    } finally {
      scene.close()
    }
  }

  private fun ImageComposeScene.corner(nanos: Long): Int {
    val pixels = Bitmap().apply { allocN32Pixels(SIZE, SIZE) }
    check(render(nanos).readPixels(pixels))
    return pixels.getColor(SIZE - 2, SIZE - 2)
  }

  private fun ImageComposeScene.centre(nanos: Long): Int {
    val pixels = Bitmap().apply { allocN32Pixels(SIZE, SIZE) }
    check(render(nanos).readPixels(pixels))
    return pixels.getColor(SIZE / 2, SIZE / 2)
  }

  private companion object {
    const val SIZE = 20
    const val IMAGE_ID = 42
    const val FRAME = 16_000_000L
  }
}
