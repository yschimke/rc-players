package ee.schimke.composeai.rcplayer.aot

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RcAotMainTest {
  @Test
  fun internalVisibilityRewritesTopLevelDeclarationsOnly() {
    val source =
      """
      public object CardRcDocument {
        public const val WIDTH: Int = 1
      }

      @Composable
      public fun CardRc(modifier: Modifier = Modifier) {
        val text = "public fun"
      }
      """
        .trimIndent()
    val internal = RcAotMain.withVisibility(source, "internal")
    assertTrue(internal.contains("internal object CardRcDocument {"))
    assertTrue(internal.contains("internal fun CardRc("))
    assertTrue(internal.contains("  public const val WIDTH: Int = 1"))
    assertTrue(internal.contains("\"public fun\""))
    assertEquals(source, RcAotMain.withVisibility(source, "public"))
  }

  @Test
  fun aStrictRefusalNamesEveryDocumentAndTheWayOut() {
    val message =
      RcAotMain.refusalMessage(
        linkedMapOf("a.rc" to "layout Image", "b.rc" to "modifier graphics layer"),
      )
    assertTrue(message.contains("2 document(s) cannot be compiled straight to Compose"))
    assertTrue(message.contains("  a.rc: layout Image"))
    assertTrue(message.contains("  b.rc: modifier graphics layer"))
    assertTrue(message.contains("mode = \"player\""))
  }
}
