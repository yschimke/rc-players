package ee.schimke.composeai.rccreation.bridge

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import ee.schimke.composeai.rccreation.compose.capture.RemoteCreationDisplayInfo
import ee.schimke.composeai.rccreation.compose.capture.captureCommonRemoteDocument
import ee.schimke.composeai.rccreation.compose.layout.RemoteBox
import ee.schimke.composeai.rccreation.compose.layout.RemoteColumn
import ee.schimke.composeai.rccreation.compose.layout.RemoteComposable
import ee.schimke.composeai.rccreation.compose.layout.RemoteRow
import ee.schimke.composeai.rccreation.compose.layout.RemoteText
import ee.schimke.composeai.rccreation.compose.modifier.LocalKeyedComponentIds
import ee.schimke.composeai.rccreation.compose.modifier.RemoteModifier
import ee.schimke.composeai.rccreation.compose.modifier.clickable
import ee.schimke.composeai.rccreation.compose.state.rs
import ee.schimke.composeai.rcplayer.editstream.RcChangeset
import ee.schimke.composeai.rcplayer.editstream.RcSlotTable
import ee.schimke.composeai.rcplayer.editstream.RcStreamEvent
import ee.schimke.composeai.rcplayer.editstream.RcStreamValue
import ee.schimke.composeai.rcplayer.editstream.RcWireIndex
import ee.schimke.composeai.rcplayer.protocol.RcTextData
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Remote Compose cards as AT Protocol records (docs/design/RC_ATPROTO.md): the three things an
 * `ee.schimke.rc.card` record and its live stream carry, measured on a poll card.
 *
 * 1. **Template + data.** A card is a changeset against a template document that every reader
 *    caches by hash: the record carries the template's reference and a changeset of about the size
 *    of the card's text, and the changeset refuses any other template.
 * 2. **An edit** is a changeset from the version before it, so the record's history is a chain of
 *    small, hash-checked steps.
 * 3. **A live poll.** While the poll is open its creator hosts it as a stream: a vote is an event
 *    up the stream, the tallies come back down as changesets, and closing the poll finishes the
 *    stream with the version the record then stores.
 */
@OptIn(ExperimentalRcCreationApi::class)
class RcAtprotoCardTest {
  private data class Poll(
    val question: String,
    val options: List<String>,
    val tallies: List<Int> = options.map { 0 },
    val closed: Boolean = false,
  )

  /** The card. Keyed rows, so a changed option or tally rewrites that row alone. */
  @Composable
  @RemoteComposable
  private fun PollCard(poll: Poll, vote: (Int) -> Unit = {}) {
    val bridge = LocalRcHostBridge.current
    RemoteColumn {
      RemoteText(poll.question.rs)
      poll.options.forEachIndexed { i, option ->
        key(i) {
          val action = bridge.action("vote$i") { vote(i) }
          val modifier = if (poll.closed) RemoteModifier else RemoteModifier.clickable(action)
          RemoteRow(modifier) {
            RemoteBox { RemoteText(option.rs) }
            RemoteText(poll.tallies[i].toString().rs)
          }
        }
      }
      RemoteText((if (poll.closed) "Final results" else "Tap to vote").rs)
    }
  }

  private val display = RemoteCreationDisplayInfo(400, 600, 160)

  private fun capture(poll: Poll): ByteArray = runBlocking {
    captureCommonRemoteDocument(display) {
      CompositionLocalProvider(LocalKeyedComponentIds provides true) { PollCard(poll) }
    }
  }

  private fun texts(bytes: ByteArray) =
    RcWireIndex.of(bytes).document().operations.filterIsInstance<RcTextData>().map { it.text }

  private fun hash(bytes: ByteArray) = RcWireIndex.of(bytes).contentHash64.toULong()

  /** The JSON a PDS stores for the card, as `ee.schimke.rc.card` defines it. */
  private fun record(
    templateHash: ULong,
    changeset: ByteArray,
    cardHash: ULong,
    fallback: String,
  ): String {
    val bytes = Base64.getEncoder().withoutPadding().encodeToString(changeset)
    return """{"${'$'}type":"ee.schimke.rc.card",""" +
      """"template":{"uri":"https://rc.example/t/poll4.rc","hash":"$templateHash"},""" +
      """"changeset":{"${'$'}bytes":"$bytes"},"hash":"$cardHash",""" +
      """"text":"$fallback","createdAt":"2026-12-09T12:00:00Z"}"""
  }

  private val template =
    Poll("Question", listOf("Option one", "Option two", "Option three", "Option four"))

  private val polls =
    listOf(
      Poll("Lunch today?", listOf("Ramen", "Tacos", "Salad", "Skip it")),
      Poll(
        "Which player should ship next?",
        listOf("Swift native", "Wasm in Heron", "Wear tiles", "GPUI desktop"),
      ),
      Poll("Best season for a run?", listOf("Spring", "Summer", "Autumn", "Winter")),
    )

  @Test
  fun aCardIsAChangesetAgainstACachedTemplate() {
    val templateBytes = capture(template)
    println("template ${templateBytes.size} B, hash ${hash(templateBytes)}")
    for (poll in polls) {
      val card = capture(poll)
      val changeset = RcChangeset.derive(templateBytes, card)
      // A reader holding the template makes the card byte for byte.
      assertContentEquals(card, RcChangeset.apply(templateBytes, changeset))
      assertTrue(texts(card).containsAll(listOf(poll.question) + poll.options))
      val json = record(hash(templateBytes), changeset, hash(card), poll.question)
      println(
        "%-32s card %5d B  changeset %4d B  record JSON %4d B"
          .format(poll.question, card.size, changeset.size, json.length),
      )
      assertTrue(changeset.size * 4 < card.size, "a card costs well under its document")
    }
    // A changeset names the document it makes, by length and hash, and never makes another one.
    // Against a template that differs only where the card overwrites it, it still makes the card;
    // against a template of another shape (three options), it fails.
    val card = capture(polls[0])
    val changeset = RcChangeset.derive(templateBytes, card)
    val retitled = capture(template.copy(question = "Another question"))
    assertContentEquals(card, RcChangeset.apply(retitled, changeset))
    val threeOptions = capture(template.copy(options = template.options.take(3)))
    assertFailsWith<IllegalArgumentException> { RcChangeset.apply(threeOptions, changeset) }
  }

  @Test
  fun anEditIsAChangesetFromTheVersionBeforeIt() {
    val v1 = capture(Poll("Lunch tday?", listOf("Ramen", "Tacos", "Salad", "Skip it")))
    val v2 = capture(Poll("Lunch today?", listOf("Ramen", "Tacos", "Salad", "Skip it")))
    val v3 = capture(Poll("Lunch today?", listOf("Ramen", "Tacos", "Poke", "Skip it")))
    val table = RcSlotTable.of(v1)
    for ((name, pair) in listOf("fix typo" to (v1 to v2), "swap an option" to (v2 to v3))) {
      val (previous, next) = pair
      val changeset = RcChangeset.derive(previous, next)
      val result = table.apply(changeset)
      assertContentEquals(next, table.bytes(), name)
      println(
        "%-16s doc %5d B  changeset %3d B  groups changed %d"
          .format(name, next.size, changeset.size, result.changedGroups.size),
      )
    }
  }

  @Test
  fun aLivePollTakesVotesAsEventsAndFinishesFixed() = runBlocking {
    val scope = CoroutineScope(coroutineContext + Job())
    val poll = mutableStateOf(polls[0])
    val host =
      scope.rcDocumentHost(display) {
        PollCard(poll.value) { i ->
          poll.value =
            poll.value.copy(
              tallies = poll.value.tallies.mapIndexed { j, n -> if (j == i) n + 1 else n },
            )
        }
      }
    withTimeout(60_000) {
      suspend fun settled(expect: (List<String>) -> Boolean): ByteArray {
        while (true) {
          val latest = host.latest()
          if (latest != null && expect(texts(latest))) return latest
          delay(5)
        }
      }
      val versions = mutableListOf(settled { "Tap to vote" in it })
      // Votes from three readers: each a named action up the stream, as a tap would send.
      for ((vote, expected) in listOf(1 to "1", 1 to "2", 3 to "1")) {
        host.event(RcStreamEvent.HostNamedAction("vote$vote", RcStreamValue.None))
        versions += settled { texts ->
          texts.getOrNull(texts.indexOf(poll.value.options[vote]) + 1) == expected
        }
      }
      // Closing the poll: the last version has the final tallies and takes no more votes.
      Snapshot.withMutableSnapshot { poll.value = poll.value.copy(closed = true) }
      host.finish()
      val final = host.latest()!!
      assertTrue("Final results" in texts(final))
      assertEquals(listOf(0, 2, 0, 1), poll.value.tallies)
      versions += final

      val table = RcSlotTable.of(versions.first())
      for (k in 1 until versions.size) {
        val changeset = RcChangeset.derive(versions[k - 1], versions[k])
        table.apply(changeset)
        assertContentEquals(versions[k], table.bytes())
        println(
          "version %d  doc %5d B  changeset %3d B".format(k, versions[k].size, changeset.size),
        )
      }
    }
    scope.cancel()
  }
}
