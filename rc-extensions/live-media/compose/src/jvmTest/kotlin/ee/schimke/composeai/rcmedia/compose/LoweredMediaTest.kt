@file:OptIn(ExperimentalTestApi::class)

package ee.schimke.composeai.rcmedia.compose

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.rccreation.common.RcPlatformProfiles
import ee.schimke.composeai.rccreation.compose.capture.RemoteCreationDisplayInfo
import ee.schimke.composeai.rccreation.compose.capture.captureCommonRemoteDocument
import ee.schimke.composeai.rccreation.compose.layout.RemoteColumn
import ee.schimke.composeai.rccreation.compose.layout.RemoteComposable
import ee.schimke.composeai.rccreation.compose.layout.RemoteText
import ee.schimke.composeai.rccreation.compose.modifier.RemoteModifier
import ee.schimke.composeai.rccreation.compose.modifier.clickable
import ee.schimke.composeai.rccreation.compose.state.rf
import ee.schimke.composeai.rccreation.compose.state.rs
import ee.schimke.composeai.rclowering.RcLoweredDocument
import ee.schimke.composeai.rclowering.lowerExtensions
import ee.schimke.composeai.rcmedia.RcLiveMedia
import ee.schimke.composeai.rcmedia.RcMediaCommand
import ee.schimke.composeai.rcmedia.creation.rememberRemoteMedia
import ee.schimke.composeai.rcmedia.creation.rememberRemoteMediaControls
import ee.schimke.composeai.rcmedia.edit.RcLiveMediaLowering
import ee.schimke.composeai.rcmedia.edit.RcLoweredMediaNames
import ee.schimke.composeai.rcplayer.compose.RcComposePlayer
import ee.schimke.composeai.rcplayer.edit.RcTargetProfiles
import ee.schimke.composeai.rcplayer.protocol.RcDocument
import ee.schimke.composeai.rcplayer.protocol.RcDocumentCodec
import ee.schimke.composeai.rcplayer.protocol.RcWireExtensions
import ee.schimke.composeai.rcplayer.runtime.RcHostActionValue
import ee.schimke.composeai.rcplayer.runtime.RcNamedValue
import ee.schimke.composeai.rcplayer.runtime.RcPlayerEvent
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image

/** Documents with live media lowered to built-in operations, in a player without the extension. */
val LoweredMediaTest by testSuite {
  test("the still shows until the app sets a picture") {
    lowered({ DoorCard() }) { app ->
      assertEquals(STILL, pixel(50, 150))
      onNodeWithText("status 0, age -1").assertExists()
      val door = RcLoweredMediaNames("camera.door")
      app.values[door.picture] = RcNamedValue.Image(picture(Color.Red).png())
      app.values[door.status] = RcNamedValue.Integer(2)
      app.values[door.age] = RcNamedValue.Integer(0)
      waitUntil(timeoutMillis = 5_000) { pixel(50, 150) == Color.Red }
      onNodeWithText("status 2, age 0").assertExists()
    }
  }

  test("the app sets its own state, and gets its commands after their arguments") {
    lowered({ OwnControls() }) { app ->
      onNodeWithText("not liked by 0, 0 half stars by ").assertExists()
      val talk = RcLoweredMediaNames("talk")
      app.values[talk.customState("liked")] = RcNamedValue.Integer(1)
      app.values[talk.customState("likes")] = RcNamedValue.Integer(3)
      app.values[talk.customState("stars")] = RcNamedValue.FloatValue(4.5f)
      app.values[talk.customState("by")] = RcNamedValue.Text("Ada")
      app.values[talk.isCustomEnabled("rate")] = RcNamedValue.Integer(1)
      waitForIdle()
      onNodeWithText("liked by 3, 9 half stars by Ada").assertExists()
      tap("rate on")
      assertEquals(
        listOf<Pair<String, RcHostActionValue>>(
          talk.customArgument("rate", "stars") to RcHostActionValue.IntegerValue(5),
          talk.customArgument("rate", "weight") to RcHostActionValue.FloatValue(0.5f),
          talk.customArgument("rate", "public") to RcHostActionValue.IntegerValue(1),
          talk.customArgument("rate", "note") to RcHostActionValue.TextValue("Good"),
          talk.customAction("rate") to RcHostActionValue.None,
        ),
        app.actions,
      )
    }
  }

  test("a command is a named action with its value, and two readers of a value both have it") {
    lowered({ Commands() }) { app ->
      val talk = RcLoweredMediaNames("talk")
      app.values[talk.isEnabled(RcMediaCommand.PlayPause)] = RcNamedValue.Integer(1)
      waitForIdle()
      tap("play on")
      tap("again on")
      tap("minute")
      assertEquals(
        listOf<Pair<String, RcHostActionValue>>(
          talk.action(RcMediaCommand.PlayPause) to RcHostActionValue.None,
          talk.action(RcMediaCommand.PlayPause) to RcHostActionValue.None,
          talk.action(RcMediaCommand.SeekInCurrentMediaItem) to RcHostActionValue.FloatValue(60f),
        ),
        app.actions,
      )
    }
  }

  for ((name, content) in CARDS) {
    test("what $name is lowered to is all in one of API 36's widgets") {
      val before = document(content).operations.map { it.opcode }.toSet()
      val after = document(content).lowered().document.operations.map { it.opcode }.toSet()
      assertEquals(emptySet(), after - before - RcTargetProfiles.WIDGETS_V6.supportedOpcodes)
    }
  }
}

private val CARDS: Map<String, @Composable @RemoteComposable () -> Unit> =
  mapOf("a camera" to { DoorCard() }, "an app's own controls" to { OwnControls() })

/** What an app has to do for a lowered document: set values, and take actions. */
private class App {
  val values = mutableStateMapOf<String, RcNamedValue>()
  val actions = mutableListOf<Pair<String, RcHostActionValue>>()
}

@Composable
@RemoteComposable
private fun Commands() {
  val player = rememberRemoteMediaControls(rememberRemoteMedia("talk".rs))
  val again = rememberRemoteMediaControls(rememberRemoteMedia("talk".rs))
  RemoteColumn {
    ControlText(player.playPause, "play".rs)
    ControlText(again.playPause, "again".rs)
    RemoteText(
      "minute".rs,
      RemoteModifier.clickable(
        player.seekTo(60f.rf),
      ),
    )
  }
}

private fun document(content: @Composable @RemoteComposable () -> Unit) =
  RcDocumentCodec.decode(
    runBlocking {
      captureCommonRemoteDocument(
        RemoteCreationDisplayInfo(200, 200, 160),
        profile = RcPlatformProfiles.ANDROIDX.withVendorExtensions(),
      ) {
        content()
      }
    },
    RcWireExtensions(RcLiveMedia),
  )

private fun RcDocument.lowered(): RcLoweredDocument = lowerExtensions(listOf(RcLiveMediaLowering))

private fun lowered(
  content: @Composable @RemoteComposable () -> Unit,
  check: SkikoComposeUiTest.(App) -> Unit,
) =
  runSkikoComposeUiTest(Size(200f, 400f), Density(1f)) {
    val bytes = RcDocumentCodec.encode(document(content).lowered().document)
    val app = App()
    setContent {
      RcComposePlayer(
        bytes,
        Modifier.size(200.dp),
        namedValues = app.values,
        onEvent = { if (it is RcPlayerEvent.HostNamedAction) app.actions += it.name to it.value },
      )
    }
    waitForIdle()
    check(app)
  }

private fun ImageBitmap.png(): ByteArray =
  checkNotNull(Image.makeFromBitmap(asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)).bytes
