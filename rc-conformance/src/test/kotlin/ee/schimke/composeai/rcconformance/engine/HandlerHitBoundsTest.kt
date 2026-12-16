package ee.schimke.composeai.rcconformance.engine

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.unit.IntSize
import kotlin.test.Test
import kotlin.test.assertEquals

/** `handlesAt`'s hit box for one node: [handlerHitBounds]. */
class HandlerHitBoundsTest {
  /** A 100px component at (0, 0), its click inside 20px of padding written before it. */
  private val press = Rect(20f, 20f, 80f, 80f)
  private val size = IntSize(100, 100)
  private val whole = Rect(0f, 0f, 100f, 100f)

  @Test
  fun aClickAnswersInsideThePaddingWrittenBeforeIt() {
    for (action in listOf(SemanticsActions.OnClick, SemanticsActions.OnLongClick)) {
      assertEquals(press, handlerHitBounds(action, press, Offset.Zero, size, whole))
    }
  }

  /** `scroll -> padding -> onClick`: the scroll is pressed over the whole viewport. */
  @Test
  fun aScrollKeepsTheNodesBounds() {
    assertEquals(
      whole,
      handlerHitBounds(SemanticsActions.ScrollBy, press, Offset.Zero, size, whole),
    )
  }

  /** A scroll viewport above shows only the top 50px: the press box is cut there too. */
  @Test
  fun anAncestorsClipCutsThePressBox() {
    val clipped = Rect(0f, 0f, 100f, 50f)
    assertEquals(
      Rect(20f, 20f, 80f, 50f),
      handlerHitBounds(SemanticsActions.OnClick, press, Offset.Zero, size, clipped),
    )
  }

  /** `offset(40, 40) -> onClick` on an unclipped node: the press box stays past the node's box. */
  @Test
  fun anOffsetPastAnUnclippedNodeIsKept() {
    val moved = Rect(40f, 40f, 140f, 140f)
    assertEquals(
      Rect(50f, 50f, 150f, 150f),
      handlerHitBounds(
        SemanticsActions.OnClick,
        moved,
        Offset(10f, 10f),
        size,
        whole.translate(10f, 10f),
      ),
    )
  }
}
