package ee.schimke.composeai.rcplayer.aot.sample

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import ee.schimke.composeai.rcplayer.compose.RcComposePlayer
import ee.schimke.composeai.rcplayer.protocol.RcDocumentCodec
import java.io.File
import kotlin.math.abs
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Surface

/**
 * Draws each directly compiled document beside the player's drawing of the same `.rc` file and
 * reports the share of pixels that differ by more than [TOLERANCE] in any channel: the check that
 * the direct compiler draws what the player draws.
 */
object RcAotCompare {
  data class Result(val name: String, val width: Int, val height: Int, val differing: Double)

  fun compare(corpus: File, names: List<String>, out: File?): List<Result> =
    names
      .filter { it in RcAotDirect.players }
      .map { name ->
        val bytes = File(corpus, name).readBytes()
        val header = RcDocumentCodec.decode(bytes).header
        val width = header.width.coerceIn(1, 1024)
        val height = header.height.coerceIn(1, 1024)
        val player = render(width, height) { RcComposePlayer(bytes, Modifier.fillMaxSize()) }
        val direct =
          render(width, height) { RcAotDirect.players.getValue(name)(Modifier.fillMaxSize()) }
        val differing = differing(player, direct)
        if (out != null) {
          out.mkdirs()
          File(out, name.removeSuffix(".rc") + ".png").writeBytes(sideBySide(player, direct))
        }
        Result(name, width, height, differing)
      }

  private fun render(width: Int, height: Int, content: @Composable () -> Unit): Image {
    val scene = RcAotBenchmarkMain.scene(width, height, content)
    try {
      scene.render(0)
      return scene.render(16_666_667L)
    } finally {
      scene.close()
    }
  }

  private fun pixels(image: Image): IntArray {
    val bitmap = Bitmap.makeFromImage(image)
    return IntArray(image.width * image.height) { i ->
      bitmap.getColor(i % image.width, i / image.width)
    }
  }

  private fun differing(a: Image, b: Image): Double {
    val pa = pixels(a)
    val pb = pixels(b)
    var count = 0
    for (i in pa.indices) {
      val x = pa[i]
      val y = pb[i]
      if (
        (0..24 step 8).any { shift ->
          abs(((x shr shift) and 0xff) - ((y shr shift) and 0xff)) > TOLERANCE
        }
      )
        count++
    }
    return count * 100.0 / pa.size
  }

  private fun sideBySide(a: Image, b: Image): ByteArray {
    val surface = Surface.makeRasterN32Premul(a.width * 2 + 8, a.height)
    val canvas: Canvas = surface.canvas
    canvas.clear(0xffff00ff.toInt())
    canvas.drawImage(a, 0f, 0f, Paint())
    canvas.drawImage(b, a.width + 8f, 0f, Paint())
    return surface.makeImageSnapshot().encodeToData(EncodedImageFormat.PNG)!!.bytes
  }

  private const val TOLERANCE = 24
}

object RcAotCompareMain {
  @JvmStatic
  fun main(args: Array<String>) {
    val out = File(args[0])
    val results = RcAotCompare.compare(File(args[1]), args.drop(2), out)
    for (r in results) println(
      "%-60s %4dx%-4d %6.2f%% differ".format(r.name, r.width, r.height, r.differing),
    )
  }
}
