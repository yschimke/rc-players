package ee.schimke.composeai.rcplayer.protocol

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals

/** How a host name resolves: `RcPlayerState.namedVariable` and the Apple controller both use it. */
val RcHostNamesTest by testSuite {
  test("aNamespacedNameIsTakenAsWrittenEvenWhenItsUserFormIsDeclared") {
    val declared = setOf(RcHostNames.userName(SYSTEM_SCALE))

    assertEquals(
      expected = SYSTEM_SCALE,
      actual = RcHostNames.resolve(name = SYSTEM_SCALE, declaredNames = declared),
    )
  }

  test("aBareNameResolvesToItsUserDeclarationFirst") {
    val declared = setOf(COUNT, RcHostNames.userName(COUNT))

    assertEquals(
      expected = RcHostNames.userName(COUNT),
      actual = RcHostNames.resolve(name = COUNT, declaredNames = declared),
    )
  }

  test("aBareNameWithoutAUserDeclarationStaysBare") {
    assertEquals(
      expected = COUNT,
      actual = RcHostNames.resolve(name = COUNT, declaredNames = setOf(COUNT)),
    )
    assertEquals(
      expected = COUNT,
      actual = RcHostNames.resolve(name = COUNT, declaredNames = emptySet()),
    )
  }

  test("qualifiedPutsOnlyABareNameInTheUserNamespace") {
    assertEquals(expected = USER_COUNT, actual = RcHostNames.qualified(COUNT))
    assertEquals(expected = SYSTEM_SCALE, actual = RcHostNames.qualified(SYSTEM_SCALE))
  }
}

private const val COUNT = "count"

/** As a document declares it: the user namespace, `:`, the name. */
private const val USER_COUNT = "USER:count"
private const val SYSTEM_SCALE = "SYSTEM:scale"
