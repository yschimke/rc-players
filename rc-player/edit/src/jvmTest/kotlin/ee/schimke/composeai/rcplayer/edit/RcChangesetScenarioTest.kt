package ee.schimke.composeai.rcplayer.edit

import ee.schimke.composeai.rcplayer.editstream.RcChangeset
import ee.schimke.composeai.rcplayer.editstream.RcSlotTable
import ee.schimke.composeai.rcplayer.editstream.RcWireIndex
import ee.schimke.composeai.rcplayer.editstream.applyEdits
import ee.schimke.composeai.rcplayer.editstream.editsTo
import kotlin.test.Test
import kotlin.test.assertContentEquals

/**
 * The changeset trial (docs/design/RC_CHANGESETS.md) against the byte edits on the edit stream's
 * scenarios: every changeset makes the next frame byte for byte on one table, and each scenario's
 * total size and replay time are printed beside the byte edits'.
 */
class RcChangesetScenarioTest {
  @Test
  fun changesetsReplayEveryScenarioExactly() {
    println(
      "%-10s %9s %9s %10s %10s".format("scenario", "edits B", "chset B", "edits us", "chset us"),
    )
    for ((name, frames) in RcEditStreamScenarios.all) {
      val edits = (1 until frames.size).map { rcEditsOf(frames[it - 1], frames[it]) }
      val changesets = (1 until frames.size).map { RcChangeset.derive(frames[it - 1], frames[it]) }
      val table = RcSlotTable.of(frames[0])
      for (k in changesets.indices) {
        table.apply(changesets[k])
        assertContentEquals(frames[k + 1], table.bytes(), "$name frame ${k + 1}")
      }
      val editMicros = median {
        var index = RcWireIndex.of(frames[0])
        for (e in edits) index = index.applyEdits(e)
      }
      val changesetMicros = median {
        val t = RcSlotTable.of(frames[0])
        for (c in changesets) t.apply(c)
      }
      println(
        "%-10s %9d %9d %10.0f %10.0f"
          .format(
            name,
            edits.sumOf { it.size },
            changesets.sumOf { it.size },
            editMicros,
            changesetMicros,
          ),
      )
    }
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
