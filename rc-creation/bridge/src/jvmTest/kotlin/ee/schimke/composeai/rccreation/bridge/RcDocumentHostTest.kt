package ee.schimke.composeai.rccreation.bridge

import androidx.compose.runtime.mutableIntStateOf
import ee.schimke.composeai.rccreation.compose.capture.RemoteCreationDisplayInfo
import ee.schimke.composeai.rccreation.compose.layout.RemoteColumn
import ee.schimke.composeai.rccreation.compose.layout.RemoteText
import ee.schimke.composeai.rccreation.compose.state.rs
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import ee.schimke.composeai.rcplayer.editstream.RcStreamReceiver
import ee.schimke.composeai.rcplayer.editstream.RcWireIndex
import ee.schimke.composeai.rcplayer.protocol.RcTextData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * [rcDocumentHost]: a document that keeps changing with no player connected, a player that comes
 * back after a gap and gets one changeset for everything it missed, and a close that ends every
 * player's stream for good.
 */
@OptIn(ExperimentalRcCreationApi::class)
class RcDocumentHostTest {
  @Test
  fun aPlayerThatComesBackAfterAGapGetsOneChangesetAndACloseEndsItForGood() = runBlocking {
    val count = mutableIntStateOf(0)
    val player = RcStreamReceiver()
    withTimeout(60_000) {
      val scope = CoroutineScope(coroutineContext)
      val host =
        scope.rcDocumentHost(RemoteCreationDisplayInfo(400, 300, 160)) {
          RemoteColumn {
            RemoteText("Title".rs)
            RemoteText("Count ${count.intValue}".rs)
          }
        }

      // Nobody connected: each change is still rendered, and kept.
      while (host.keptVersions() < 1) delay(5)
      for (n in 1..5) {
        count.intValue = n
        while (host.keptVersions() < n + 1) delay(5)
      }

      val first = follow(host, player, until = "Count 5")
      assertIs<RcStreamMessage.Start>(first.first())
      assertIs<RcStreamMessage.Document>(first[1])

      // The player leaves; ten more versions are made while it is away.
      for (n in 6..15) {
        count.intValue = n
        while (host.keptVersions() < n + 1) delay(5)
      }
      val back = follow(host, player, until = "Count 15")
      val versions = back.filter { it !is RcStreamMessage.Start }
      assertEquals(1, versions.size, "one message for the ten versions missed: $versions")
      val changeset = assertIs<RcStreamMessage.Changeset>(versions.single())
      assertTrue(changeset.changeset.size < player.current!!.bytes.size)

      // Closed while a player follows it: the player is told, and its stream completes.
      val upstream = Channel<RcStreamMessage.Upstream>(Channel.UNLIMITED)
      val received = ArrayList<RcStreamMessage.Downstream>()
      val following = launch {
        host.connect(upstream.receiveAsFlow()).collect { message ->
          received += message
          val update = player.receive(message)
          update.upstream.forEach { upstream.send(it) }
          player.ack(update)?.let { upstream.send(it) }
        }
      }
      while (received.isEmpty()) delay(5)
      host.close()
      following.join()
      assertEquals(RcStreamMessage.End(RcStreamMessage.END_DONE), received.last())
      assertEquals(RcStreamMessage.END_DONE, player.endReason)
      assertEquals(listOf("Title", "Count 15"), player.current!!.texts())

      // A player connecting after the close is told at once.
      assertEquals(
        listOf(RcStreamMessage.Start(host.stream), RcStreamMessage.End(RcStreamMessage.END_DONE)),
        host.connect().toList(),
      )
    }
  }

  /** Connects [player] to [host] until it shows [until], then leaves; what it was sent. */
  private suspend fun CoroutineScope.follow(
    host: RcDocumentHost,
    player: RcStreamReceiver,
    until: String,
  ): List<RcStreamMessage.Downstream> {
    val upstream = Channel<RcStreamMessage.Upstream>(Channel.UNLIMITED)
    val received = ArrayList<RcStreamMessage.Downstream>()
    val job = launch {
      host.connect(upstream.receiveAsFlow()).collect { message ->
        received += message
        val update = player.receive(message)
        update.upstream.forEach { upstream.send(it) }
        player.ack(update)?.let { upstream.send(it) }
      }
    }
    while (player.current?.texts()?.contains(until) != true) delay(5)
    job.cancel()
    job.join()
    return received
  }

  private fun RcWireIndex.texts(): List<String> =
    document().operations.filterIsInstance<RcTextData>().map { it.text }
}
