package ee.schimke.composeai.rcplayer.compose

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import ee.schimke.composeai.rcplayer.edit.RcEditStreamScenarios
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import ee.schimke.composeai.rcplayer.editstream.RcStreamOptions
import ee.schimke.composeai.rcplayer.editstream.RcStreamSource
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import org.jetbrains.skia.Image

/**
 * [RcStreamPlayer] against a real creator end ([RcStreamSource]) over an in-memory channel that
 * encodes every frame: it says hello and reports its display, follows each version by edits,
 * acknowledges what it drew, and draws what a full reload of the same version draws.
 */
@OptIn(ExperimentalRcPlayerApi::class)
class RcStreamPlayerTest {
  private class Creator {
    val source = RcStreamSource(RcStreamOptions(maxInFlight = 2))
    val sender = source.connect()
    val channel = Channel<RcStreamMessage.Downstream>(Channel.UNLIMITED)
    val upstream = ArrayList<RcStreamMessage.Upstream>()
    val sent = ArrayList<RcStreamMessage.Downstream>()

    fun send(messages: List<RcStreamMessage.Downstream>) {
      for (message in messages) {
        val frame = RcStreamMessage.decodeDownstream(message.encode())!!
        sent += frame
        channel.trySend(frame)
      }
    }

    fun publish(bytes: ByteArray) = send(source.publish(bytes)[sender].orEmpty())

    fun fromPlayer(message: RcStreamMessage.Upstream) {
      val frame = RcStreamMessage.decodeUpstream(message.encode())!!
      upstream += frame
      send(sender.onUpstream(frame))
    }
  }

  @Test
  fun aStreamPlayerFollowsTheCreatorAndDrawsWhatAReloadDraws() {
    for (name in listOf("toggle", "insert-row", "typing")) {
      val frames = RcEditStreamScenarios.all.getValue(name)
      val creator = Creator()
      creator.publish(frames[0])
      creator.send(creator.sender.start())
      var bytes by mutableStateOf(frames[0])
      val player = scene {
        RcStreamPlayer(creator.channel.receiveAsFlow(), creator::fromPlayer)
      }
      val reload = scene { RcComposePlayer(bytes) }
      var time = 0L
      fun settle(version: ByteArray) {
        val hash = ee.schimke.composeai.rcplayer.editstream.RcWireIndex.of(version).contentHash64
        repeat(200) {
          player.render(time++ * FRAME_NANOS).close()
          if (creator.upstream.any { it is RcStreamMessage.Ack && it.version == hash }) return
          Thread.sleep(1)
        }
        error("$name: no ack for the version")
      }
      try {
        settle(frames[0])
        for (k in 1 until 8) {
          creator.publish(frames[k])
          settle(frames[k])
          bytes = frames[k]
          val expected = reload.render(time * FRAME_NANOS).pixels()
          val actual = player.render(time * FRAME_NANOS).pixels()
          assertContentEquals(expected, actual, "$name/$k: pixels differ")
        }
      } finally {
        player.close()
        reload.close()
      }
      val hello = creator.upstream.first()
      assertEquals(
        RcStreamMessage.Hello(
          creator.source.stream,
          held = 0L,
          features = RcStreamMessage.FEATURE_REMAP or RcStreamMessage.FEATURE_CHANGESET,
        ),
        hello,
      )
      val display = creator.upstream.filterIsInstance<RcStreamMessage.Display>().last()
      assertEquals(
        RcStreamMessage.Display(540, 1200, 1f, 1f, dark = false, display.locale),
        display,
      )
      val versions = creator.sent.filter { it !is RcStreamMessage.Start }
      assertTrue(versions.first() is RcStreamMessage.Document, "$name: $versions")
      assertTrue(
        versions.drop(1).all { it is RcStreamMessage.Edits },
        "$name: every later version is edits: $versions",
      )
      assertTrue(creator.upstream.none { it is RcStreamMessage.Resync }, "${creator.upstream}")
    }
  }

  private fun scene(content: @androidx.compose.runtime.Composable () -> Unit): ImageComposeScene =
    ImageComposeScene(width = 540, height = 1200, density = Density(1f)) {
      CompositionLocalProvider(LocalRcImageLoader provides RcLiveDocumentTest.SOLID) { content() }
    }

  private fun Image.pixels(): ByteArray = use {
    org.jetbrains.skia.Bitmap.makeFromImage(it).readPixels()!!
  }

  private companion object {
    const val FRAME_NANOS = 16_666_667L
  }
}
