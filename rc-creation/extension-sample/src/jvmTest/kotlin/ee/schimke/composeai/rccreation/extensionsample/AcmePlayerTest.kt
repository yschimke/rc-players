@file:OptIn(ExperimentalTestApi::class, ExperimentalRcPlayerApi::class)

package ee.schimke.composeai.rccreation.extensionsample

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.rccreation.bridge.rcDocumentHost
import ee.schimke.composeai.rccreation.compose.capture.captureCommonRemoteDocument
import ee.schimke.composeai.rccreation.compose.layout.RemoteColumn
import ee.schimke.composeai.rccreation.compose.layout.RemoteComposable
import ee.schimke.composeai.rccreation.compose.layout.RemoteText
import ee.schimke.composeai.rccreation.compose.layout.rememberRemoteItemState
import ee.schimke.composeai.rccreation.compose.modifier.RemoteModifier
import ee.schimke.composeai.rccreation.compose.modifier.clickable
import ee.schimke.composeai.rccreation.compose.modifier.fillMaxSize as remoteFillMaxSize
import ee.schimke.composeai.rccreation.compose.state.MutableRemoteFloat
import ee.schimke.composeai.rccreation.compose.state.rs
import ee.schimke.composeai.rcplayer.compose.ExperimentalRcPlayerApi
import ee.schimke.composeai.rcplayer.compose.LocalRcPlayerExtensions
import ee.schimke.composeai.rcplayer.compose.RcComposePlayer
import ee.schimke.composeai.rcplayer.compose.RcLiveDocument
import ee.schimke.composeai.rcplayer.compose.RcPlayerExtension
import ee.schimke.composeai.rcplayer.compose.RcPlayerExtensions
import ee.schimke.composeai.rcplayer.compose.RcStreamPlayer
import ee.schimke.composeai.rcplayer.editstream.RcChangeset
import ee.schimke.composeai.rcplayer.editstream.RcStreamOptions
import ee.schimke.composeai.rcplayer.editstream.RcWireIndex
import ee.schimke.composeai.rcplayer.embedded.RcEmbeddedPlayer
import ee.schimke.composeai.rcplayer.protocol.RcExtensionBody
import ee.schimke.composeai.rcplayer.protocol.RcExtensionOperation
import ee.schimke.composeai.rcplayer.runtime.RcExtensionExpansion
import java.io.File
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image

/** The rating card in the player, whole, streamed and composed in place. */
val AcmePlayerTest by testSuite {
  test("the player works out the vendor's values and draws its block and drawing") {
    playing({ Card() }) {
      val texts = listOf("AL", "GH") + SPEAKERS
      assertEquals(texts.associateWith { 1 }, texts.associateWith { count(it) })
      assertStar(filled = 0.25f)
      evidence("extension")
    }
  }

  test("a tap runs the vendor's action, whose value the drawing reads") {
    playing({ Card() }) {
      for (filled in listOf(0.5f, 0.75f, 1f, 0f, 0.25f, 0.5f)) {
        tapStar()
        assertStar(filled)
      }
      evidence("tapped")
    }
  }

  test("a player without the extension leaves out the vendor's parts alone") {
    playing({ Card(RcPlayerExtensions()) }) {
      assertEquals(0, count("AL"), "initials nobody works out")
      assertEquals(0, starWidth())
      evidence("none")
    }
  }

  test("a streamed list gains a row, and keeps the rating the user gave") {
    var speakers by mutableStateOf(SPEAKERS)
    val scope = CoroutineScope(Dispatchers.Default)
    val host =
      scope.rcDocumentHost(
        DISPLAY,
        options = RcStreamOptions(extensions = AcmeExtension.wire),
        profile = PROFILE,
      ) {
        RatingCard(speakers)
      }
    val downstream = host.connect(oneWay = true)
    playing({
      RcStreamPlayer(downstream, {}, Modifier.fillMaxSize())
    }) {
      waitUntil(timeoutMillis = 10_000) { count("GH") == 1 }
      tapStar()
      assertStar(0.5f)
      speakers = SPEAKERS + "Mary Jackson"
      waitUntil(timeoutMillis = 10_000) { count("MJ") == 1 }
      assertStar(0.5f)
    }
    scope.cancel()
  }

  test("the embedded player plays content that writes the vendor's operations") {
    var speakers by mutableStateOf(SPEAKERS)
    var failure: Throwable? = null
    playing({
      RcEmbeddedPlayer(
        DISPLAY,
        Modifier.fillMaxSize(),
        onFailure = { failure = it },
        key = speakers,
      ) {
        RatingCard(speakers)
      }
    }) {
      waitUntil(timeoutMillis = 10_000) { failure != null || count("GH") == 1 }
      assertEquals(null, failure)
      tapStar()
      assertStar(0.5f)
      speakers = listOf("Mary Jackson")
      waitUntil(timeoutMillis = 10_000) { failure != null || count("MJ") == 1 }
      assertEquals(null, failure)
      assertEquals(0, count("GH"))
      assertStar(0.5f)
    }
  }

  for (live in listOf(false, true)) {
    val player = if (live) "a live document" else "a document"
    test("the host picks the rows of $player as it plays, and each row keeps its state") {
      val shown = mutableStateOf(listOf(0, 1))
      val bytes = capture {
        RemoteColumn(RemoteModifier.remoteFillMaxSize()) {
          EachText((SPEAKERS + "Mary Jackson").map { it.rs }) { speaker ->
            val taps = rememberRemoteItemState { MutableRemoteFloat(0f) }
            RemoteText(
              rememberInitials(speaker) + " " + taps.toRemoteInt().toRemoteString(),
              RemoteModifier.clickable(cycle(taps, step = 1f, last = 9f)),
            )
          }
        }
      }
      playing({
        val extensions = remember { RcPlayerExtensions(PickedRows { shown.value }) }
        CompositionLocalProvider(LocalRcPlayerExtensions provides extensions) {
          if (live) {
            val document = remember { RcLiveDocument(bytes, AcmeExtension.wire) }
            RcComposePlayer(document, Modifier.fillMaxSize())
          } else {
            RcComposePlayer(bytes, Modifier.fillMaxSize())
          }
        }
      }) {
        assertEquals(listOf("AL 0", "GH 0"), texts())
        onNode(hasText("GH 0")).performTouchInput { click() }
        waitForIdle()
        assertEquals(listOf("AL 0", "GH 1"), texts())
        shown.value = listOf(2, 1)
        waitForIdle()
        assertEquals(listOf("MJ 0", "GH 1"), texts())
        // A row that went starts again.
        shown.value = listOf(0, 1, 2)
        waitForIdle()
        assertEquals(listOf("AL 0", "GH 1", "MJ 0"), texts())
        shown.value = emptyList()
        waitForIdle()
        assertEquals(emptyList(), texts())
      }
    }
  }

  test("each row keeps its state when the host's list and the document change together") {
    val shown = mutableStateOf(listOf(0, 1, 2))
    val versions = listOf(null, "Speakers", null).map(::tapsCard)
    val changesets =
      versions
        .map { RcWireIndex.of(it, AcmeExtension.wire) }
        .zipWithNext { a, b ->
          RcChangeset.derive(a, b)
        }
    val document = RcLiveDocument(versions[0], AcmeExtension.wire)
    playing({
      val extensions = remember { RcPlayerExtensions(PickedRows { shown.value }) }
      CompositionLocalProvider(LocalRcPlayerExtensions provides extensions) {
        RcComposePlayer(document, Modifier.fillMaxSize())
      }
    }) {
      onNode(hasText("MJ 0")).performTouchInput { click() }
      waitForIdle()
      runOnIdle {
        shown.value = listOf(2, 0, 1)
        document.applyChangeset(changesets[0])
      }
      waitForIdle()
      assertEquals(listOf("Speakers", "MJ 1", "AL 0", "GH 0"), texts())
      onNode(hasText("GH 0")).performTouchInput { click() }
      waitForIdle()
      runOnIdle {
        shown.value = listOf(1, 0, 2)
        document.applyChangeset(changesets[1])
      }
      waitForIdle()
      assertEquals(listOf("GH 1", "AL 0", "MJ 1"), texts())
    }
  }
}

private val ACME = RcPlayerExtensions(AcmePlayerExtension)

/** Has [RcEachText] play only the texts the host has [picked], by their place in the document. */
private class PickedRows(private val picked: () -> List<Int>) :
  RcPlayerExtension by AcmePlayerExtension {
  override fun createExpansion() =
    object : RcExtensionExpansion {
      override fun expand(operation: RcExtensionOperation, body: RcExtensionBody) {
        operation as RcEachText
        for (row in picked()) {
          body.repeat(mapOf(operation.itemId to operation.textIds[row]), key = row)
        }
      }
    }
}

/** A row for each speaker with a count of its taps, under [title]. */
private fun tapsCard(title: String?): ByteArray = capture {
  RemoteColumn(RemoteModifier.remoteFillMaxSize()) {
    if (title != null) RemoteText(title.rs)
    EachText((SPEAKERS + "Mary Jackson").map { it.rs }) { speaker ->
      val taps = rememberRemoteItemState { MutableRemoteFloat(0f) }
      RemoteText(
        rememberInitials(speaker) + " " + taps.toRemoteInt().toRemoteString(),
        RemoteModifier.clickable(cycle(taps, step = 1f, last = 9f)),
      )
    }
  }
}

private fun capture(content: @Composable @RemoteComposable () -> Unit): ByteArray = runBlocking {
  captureCommonRemoteDocument(DISPLAY, profile = PROFILE, content = content)
}

@Composable
private fun Card(extensions: RcPlayerExtensions = ACME) {
  val bytes = remember { runBlocking { ratingCard(SPEAKERS) } }
  CompositionLocalProvider(LocalRcPlayerExtensions provides extensions) {
    RcComposePlayer(bytes, Modifier.fillMaxSize())
  }
}

private fun playing(content: @Composable () -> Unit, block: SkikoComposeUiTest.() -> Unit) =
  runSkikoComposeUiTest(Size(280f, 220f), Density(1f)) {
    setContent {
      CompositionLocalProvider(LocalRcPlayerExtensions provides ACME, content = content)
    }
    waitForIdle()
    block()
  }

private fun SkikoComposeUiTest.count(text: String): Int =
  onAllNodes(hasText(text)).fetchSemanticsNodes().size

/** The texts shown, in document order. */
private fun SkikoComposeUiTest.texts(): List<String> =
  onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
    .fetchSemanticsNodes()
    .map { node -> node.config[SemanticsProperties.Text].joinToString("") }

private fun SkikoComposeUiTest.image(): ImageBitmap {
  waitForIdle()
  return onRoot().captureToImage()
}

/** The pixels of the star's own colour, by column: none where it isn't drawn. */
private fun ImageBitmap.starColumns(): Map<Int, Int> {
  val pixels = toPixelMap()
  return buildMap {
    for (x in 0 until width) {
      val lit = (0 until height).count { y -> pixels[x, y].isStar() }
      if (lit > 0) put(x, lit)
    }
  }
}

private fun Color.isStar() =
  abs(red - 1f) < 0.05f && abs(green - 0.79f) < 0.05f && abs(blue - 0.3f) < 0.06f

private fun SkikoComposeUiTest.starWidth(): Int = image().starColumns().size

private fun SkikoComposeUiTest.tapStar() {
  val image = image()
  val pixels = image.toPixelMap()
  val columns = image.starColumns().keys
  val rows = (0 until image.height).filter { y -> columns.any { x -> pixels[x, y].isStar() } }
  val center = Offset(columns.average().toFloat(), rows.average().toFloat())
  onRoot().performTouchInput { click(center) }
}

/** The star's outline is always there; what is filled, by row through its middle, is [filled]. */
private fun SkikoComposeUiTest.assertStar(filled: Float) {
  val image = image()
  val pixels = image.toPixelMap()
  val columns = image.starColumns().keys
  assertTrue(columns.size in 60..72, "the star is ${columns.size} wide")
  val left = columns.min()
  // Inside the outline, a column is filled when the pixel at its middle is the star's colour.
  val rows = (0 until image.height).filter { y -> columns.any { x -> pixels[x, y].isStar() } }
  val middle = (rows.first() + rows.last()) / 2
  fun isFilled(fraction: Float) = pixels[left + (columns.size * fraction).toInt(), middle].isStar()
  val shown = listOf(0.32f, 0.6f, 0.68f).map(::isFilled)
  assertEquals(listOf(filled > 0.32f, filled > 0.6f, filled > 0.68f), shown, "filled $filled")
}

/** Writes what is drawn to `<RC_EXTENSION_EVIDENCE_DIR>/<name>.png`, when that is set. */
private fun SkikoComposeUiTest.evidence(name: String) {
  val directory = System.getenv("RC_EXTENSION_EVIDENCE_DIR")?.let(::File) ?: return
  directory.mkdirs()
  val png = Image.makeFromBitmap(image().asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)!!
  File(directory, "$name.png").writeBytes(png.bytes)
}
