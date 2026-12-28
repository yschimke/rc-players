package ee.schimke.composeai.rclocalised.compose

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.rclocalised.RcTimePattern
import kotlin.test.assertEquals

/** What only the browser's formatter has to work around. */
val IntlLocaleFormatterTest by testSuite {
  test("a month that has no number is its name") {
    val formatter = platformLocaleFormatter(RcLocaleSettings("he-u-ca-hebrew", "UTC"))
    val april = 1_776_693_900_000 // 2026-04-20T14:05:00Z
    assertEquals("אייר", formatter.dateTime(april, RcTimePattern("MM"), null))
  }
}
