package ee.schimke.composeai.rccreation.bridge

import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import ee.schimke.composeai.rccreation.compose.capture.RemoteCreationDisplayInfo
import ee.schimke.composeai.rccreation.compose.layout.RemoteBox
import ee.schimke.composeai.rccreation.compose.layout.RemoteColumn
import ee.schimke.composeai.rccreation.compose.layout.RemoteText
import ee.schimke.composeai.rccreation.compose.modifier.RemoteModifier
import ee.schimke.composeai.rccreation.compose.modifier.background
import ee.schimke.composeai.rccreation.compose.modifier.width
import ee.schimke.composeai.rccreation.compose.state.DeclaredRemoteColor
import ee.schimke.composeai.rccreation.compose.state.DeclaredRemoteFloat
import ee.schimke.composeai.rccreation.compose.state.rs
import ee.schimke.composeai.rcplayer.editstream.RcEditSummary
import ee.schimke.composeai.rcplayer.editstream.RcEdits
import ee.schimke.composeai.rcplayer.editstream.RcStreamEvent
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import ee.schimke.composeai.rcplayer.editstream.RcStreamReceiver
import ee.schimke.composeai.rcplayer.protocol.RcColorConstant
import ee.schimke.composeai.rcplayer.protocol.RcFloatConstant
import ee.schimke.composeai.rcplayer.protocol.RcOperation
import ee.schimke.composeai.rcplayer.protocol.RcTextData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * [rcDocumentStream] end to end against a player's [RcStreamReceiver]: the player's hello gets the
 * first version whole, a state change goes out as edits, a player event changes state in the
 * composition, and a new display composes the content again for it.
 */
class RcDocumentStreamTest {
  @Test
  fun aPlayerFollowsTheCompositionAndItsEventsChangeIt() = runBlocking {
    val count = mutableIntStateOf(0)
    val upstream = Channel<RcStreamMessage.Upstream>(Channel.UNLIMITED)
    val player = RcStreamReceiver()
    val stream =
      rcDocumentStream(
        RemoteCreationDisplayInfo(400, 300, 160),
        upstream = upstream.receiveAsFlow(),
        onPlayerEvent = { event ->
          if (event is RcStreamEvent.HostAction && event.actionId == 7) count.intValue++
        },
      ) {
        RemoteColumn {
          RemoteText("Title".rs)
          RemoteText("Count ${count.intValue}".rs)
        }
      }
    val received = ArrayList<RcStreamMessage.Downstream>()
    val texts = ArrayList<List<String>>()
    withTimeout(30_000) {
      val job = launch {
        stream.collect { message ->
          received += message
          val update = player.receive(message)
          update.upstream.forEach { upstream.send(it) }
          player.ack(update)?.let { upstream.send(it) }
          update.version?.let { texts += it.texts() }
        }
      }
      suspend fun awaitText(text: String) {
        while (texts.lastOrNull()?.contains(text) != true) kotlinx.coroutines.delay(5)
      }
      awaitText("Count 0")
      count.intValue = 1
      awaitText("Count 1")
      upstream.send(RcStreamMessage.Event(RcStreamEvent.HostAction(7)))
      awaitText("Count 2")
      upstream.send(RcStreamMessage.Display(800, 600, 2f))
      while (player.current?.document()?.header?.width != 800) kotlinx.coroutines.delay(5)
      job.cancel()
    }
    assertIs<RcStreamMessage.Start>(received.first())
    assertIs<RcStreamMessage.Document>(received[1])
    val versions = received.drop(2)
    assertTrue(versions.any { it is RcStreamMessage.Edits }, "$versions")
    assertEquals(listOf("Title", "Count 2"), texts.last())
  }

  /**
   * A text, a colour and a width that come from state, the colour and width declared
   * ([DeclaredRemoteColor], [DeclaredRemoteFloat]): a change of state is a version whose only
   * changed operations are those declarations, at the ids they had, which a player takes in place.
   */
  @Test
  fun aValueDeclaredFromStateChangesOnlyItsDeclaration() = runBlocking {
    val on = mutableStateOf(false)
    val upstream = Channel<RcStreamMessage.Upstream>(Channel.UNLIMITED)
    val player = RcStreamReceiver()
    val stream =
      rcDocumentStream(RemoteCreationDisplayInfo(400, 300, 160), upstream.receiveAsFlow()) {
        RemoteColumn {
          RemoteText(if (on.value) "On".rs else "Off".rs)
          RemoteBox(
            RemoteModifier.width(DeclaredRemoteFloat(if (on.value) 20f else 10f))
              .background(DeclaredRemoteColor(if (on.value) 0xff0000ff.toInt() else -1)),
          ) {}
        }
      }
    val versions = ArrayList<List<RcOperation>>()
    withTimeout(30_000) {
      val job = launch {
        stream.collect { message ->
          val update = player.receive(message)
          update.upstream.forEach { upstream.send(it) }
          player.ack(update)?.let { upstream.send(it) }
          update.version?.let { versions += it.document().operations }
        }
      }
      while (versions.isEmpty()) delay(5)
      on.value = true
      while (versions.last().none { it is RcTextData && it.text == "On" }) delay(5)
      job.cancel()
    }
    val before = versions[versions.size - 2]
    val after = versions.last()
    assertEquals(before.size, after.size)
    val changed = before.indices.filter { before[it] != after[it] }.map { after[it] }
    assertEquals(
      listOf(RcTextData::class, RcFloatConstant::class, RcColorConstant::class),
      changed.map { it::class },
      "$changed",
    )
  }

  private fun ee.schimke.composeai.rcplayer.editstream.RcWireIndex.texts(): List<String> =
    document()
      .operations
      .filterIsInstance<ee.schimke.composeai.rcplayer.protocol.RcTextData>()
      .map { it.text }

  /**
   * Removing the third of five keyed items: with keyed component ids the edits only skip its
   * operations (and move the data ids after it), copying every other component as it was; with
   * positional ids every later component's operations are rewritten.
   */
  @Test
  fun removingAKeyedItemSkipsItAndKeepsEveryOtherComponent() {
    val keyed = removeThirdItem(keyedComponentIds = true)
    assertEquals(0, keyed.insertedBytes, "$keyed")
    assertEquals(0, keyed.patchedOperations, "$keyed")
    assertTrue(keyed.skippedOperations > 0, "$keyed")
    val positional = removeThirdItem(keyedComponentIds = false)
    assertTrue(positional.patchedOperations + positional.insertedBytes > 0, "$positional")
  }

  private fun removeThirdItem(keyedComponentIds: Boolean): RcEditSummary = runBlocking {
    val items = mutableStateListOf("Apples", "Bread", "Cheese", "Dates", "Eggs")
    val upstream = Channel<RcStreamMessage.Upstream>(Channel.UNLIMITED)
    val player = RcStreamReceiver()
    val stream =
      rcDocumentStream(
        RemoteCreationDisplayInfo(400, 300, 160),
        upstream = upstream.receiveAsFlow(),
        keyedComponentIds = keyedComponentIds,
      ) {
        RemoteColumn {
          for (item in items) key(item) { RemoteBox { RemoteText(item.rs) } }
        }
      }
    val edits = ArrayList<RcStreamMessage.Edits>()
    withTimeout(30_000) {
      val job = launch {
        stream.collect { message ->
          if (message is RcStreamMessage.Edits) edits += message
          val update = player.receive(message)
          update.upstream.forEach { upstream.send(it) }
          player.ack(update)?.let { upstream.send(it) }
        }
      }
      while (player.current?.texts()?.contains("Cheese") != true) delay(5)
      items.removeAt(2)
      while (player.current?.texts()?.contains("Cheese") != false) delay(5)
      job.cancel()
    }
    RcEdits.summarize(edits.single().edits)
  }
}
