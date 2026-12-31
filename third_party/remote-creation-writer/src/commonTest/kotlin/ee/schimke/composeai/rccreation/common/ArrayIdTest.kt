package ee.schimke.composeai.rccreation.common

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals

/** A player reads a NaN in an expression as an array only when its id is in this range. */
private const val ARRAY_RANGE = 0x200000

val ArrayIdTest by testSuite {
  for ((where, scope) in listOf("outside a scope" to 0L, "in a scope" to 7L)) {
    test("lists and arrays $where have ids in the array range") {
      val writer = RemoteDocumentWriter(100, 100)
      writer.dataIdScope(scope)
      val ids =
        listOf(
            writer.addFloatArray(floatArrayOf(1f)),
            writer.addDynamicFloatArray(2f),
            writer.addList(intArrayOf(1)),
          )
          .map(Utils::idFromNan)
      assertEquals(List(3) { ARRAY_RANGE }, ids.map { it and ARRAY_RANGE })
      assertEquals(3, ids.toSet().size)
      assertEquals(0, writer.addText("text") and ARRAY_RANGE)
    }
  }
}
