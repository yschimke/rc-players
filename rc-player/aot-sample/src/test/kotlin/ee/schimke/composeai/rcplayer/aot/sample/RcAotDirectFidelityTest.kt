package ee.schimke.composeai.rcplayer.aot.sample

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Every document the direct compiler accepted draws what the player draws: under 1% of its pixels
 * differ by more than a rounding error. The direct compiler re-implements the player's semantics
 * for the operations it accepts, so this is what keeps the two from drifting apart.
 */
class RcAotDirectFidelityTest {
  private val corpus = File(System.getProperty("rc.aot.corpus"))
  private val names = System.getProperty("rc.aot.documents").split(',')

  @Test
  fun directDocumentsDrawWhatThePlayerDraws() {
    val results = RcAotCompare.compare(corpus, names, out = null)
    assertTrue(results.isNotEmpty(), "the direct compiler accepted none of the sample documents")
    val drifted = results.filter { it.differing >= 1.0 }
    assertTrue(drifted.isEmpty(), "drawn differently from the player: $drifted")
  }
}
