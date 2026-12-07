package ee.schimke.composeai.rcplayer.edit

import ee.schimke.composeai.rcplayer.editstream.RcChangeset
import ee.schimke.composeai.rcplayer.editstream.RcSlotTable
import ee.schimke.composeai.rcplayer.editstream.RcWireIndex
import ee.schimke.composeai.rcplayer.editstream.applyEdits
import ee.schimke.composeai.rcplayer.editstream.editsTo
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The changeset trial (docs/design/RC_CHANGESETS.md) against the byte edits on the edit stream's
 * scenarios: every changeset makes the next frame byte for byte on one table, and the table's index
 * of it decodes as the frame does while decoding only what the changeset wrote. Each scenario's
 * total size, operations decoded and replay time (to an index a player can read) are printed beside
 * the byte edits'.
 */
class RcChangesetScenarioTest {
  @Test
  fun changesetsReplayEveryScenarioExactly() {
    println(
      "%-10s %9s %9s %9s %9s %9s %10s %10s"
        .format(
          "scenario",
          "edits B",
          "chset B",
          "ops",
          "edits dec",
          "chset dec",
          "edits us",
          "chset us",
        ),
    )
    for ((name, frames) in RcEditStreamScenarios.all) {
      val edits = (1 until frames.size).map { rcEditsOf(frames[it - 1], frames[it]) }
      val changesets = (1 until frames.size).map { RcChangeset.derive(frames[it - 1], frames[it]) }
      val table = RcSlotTable.of(frames[0])
      var previous = RcWireIndex.of(frames[0])
      val indexed = RcSlotTable.of(previous)
      var operations = 0
      var decoded = 0
      for (k in changesets.indices) {
        table.apply(changesets[k])
        assertContentEquals(frames[k + 1], table.bytes(), "$name frame ${k + 1}")
        indexed.apply(changesets[k])
        val index = indexed.index()
        assertContentEquals(frames[k + 1], index.bytes, "$name frame ${k + 1}")
        assertEquals(
          RcWireIndex.of(frames[k + 1]).document(),
          index.document(),
          "$name frame ${k + 1} decodes as the frame does",
        )
        operations += index.operationCount
        decoded += decodedAfresh(previous, index)
        previous = index
      }
      // The byte edits' replay, measured alike: it decodes what they insert, patch or renumber.
      var byEdits = 0
      var last = RcWireIndex.of(frames[0])
      for (e in edits) {
        val next = last.applyEdits(e)
        byEdits += decodedAfresh(last, next)
        last = next
      }
      // A changeset decodes what it inserts or rewrites: never much more than the byte edits.
      assertTrue(
        decoded <= byEdits * 2 + changesets.size,
        "$name: changesets decoded $decoded operations, byte edits $byEdits",
      )
      val editMicros = median {
        var index = RcWireIndex.of(frames[0])
        // As a stream's receiver does, each version's hash checked.
        for (e in edits) index = index.applyEdits(e).also { it.contentHash64 }
      }
      val changesetMicros = median {
        val t = RcSlotTable.of(RcWireIndex.of(frames[0]))
        for (c in changesets) {
          t.apply(c)
          t.index().contentHash64
        }
      }
      println(
        "%-10s %9d %9d %9d %9d %9d %10.0f %10.0f"
          .format(
            name,
            edits.sumOf { it.size },
            changesets.sumOf { it.size },
            operations,
            byEdits,
            decoded,
            editMicros,
            changesetMicros,
          ),
      )
    }
  }

  /** Operations of [next] that are not [previous]'s decoded instances: decoded for [next]. */
  private fun decodedAfresh(previous: RcWireIndex, next: RcWireIndex): Int {
    next.document()
    val kept = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
    for (i in 0 until previous.operationCount) kept += previous.operation(i)
    return (0 until next.operationCount).count { next.operation(it) !in kept }
  }

  private fun rcEditsOf(previous: ByteArray, next: ByteArray): ByteArray =
    RcWireIndex.of(previous).editsTo(RcWireIndex.of(next))

  /** The median wall time of [block] in microseconds, after warming up. */
  private fun median(block: () -> Unit): Double {
    repeat(20) { block() }
    val times = List(31) { kotlin.system.measureNanoTime(block) / 1000.0 }.sorted()
    return times[times.size / 2]
  }
}
