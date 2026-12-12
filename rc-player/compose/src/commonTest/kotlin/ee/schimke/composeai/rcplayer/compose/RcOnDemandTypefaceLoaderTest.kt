package ee.schimke.composeai.rcplayer.compose

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

class RcOnDemandTypefaceLoaderTest {
  private val manifest =
    """
    {
      "version": 1,
      "families": [
        { "name": "lato", "role": "named",
          "fonts": [
            { "file": "400.ttf", "weight": 400 },
            { "file": "700.ttf", "weight": 700 }
          ] }
      ]
    }
    """
      .trimIndent()

  @Test
  fun aFamilyIsFetchedOnceAndDrawnWhenItArrives() = runTest {
    val asked = mutableListOf<String>()
    val loader =
      RcOnDemandTypefaceLoader(RcTypefaceLoader.Empty, this) { family ->
        asked += family
        if (family != "lato") null
        else
          RcManifestTypefaceLoader { url ->
              if (url.endsWith("fonts.json")) manifest.encodeToByteArray() else ByteArray(4)
            }
            .load("./google/$family/")
      }

    // A miss draws the fallback face and asks for the family; asking again does not fetch again.
    assertNull(loader.typeface("lato"))
    assertNull(loader.typeface("lato"))
    assertNull(loader.typeface("unknown"))
    // A generic family is never fetched.
    assertNull(loader.typeface("sans-serif"))
    assertNull(loader.typeface("default"))
    advanceUntilIdle()
    assertEquals(listOf("lato", "unknown"), asked)

    assertNotNull(loader.typeface("lato"))
    assertTrue("lato" in loader.families)
    // A family that could not be fetched keeps its fallback face, and is not asked for again.
    assertNull(loader.typeface("unknown"))
    advanceUntilIdle()
    assertEquals(listOf("lato", "unknown"), asked)
  }

  @Test
  fun aDocumentsFamiliesArePrefetchedBeforeItIsChecked() = runTest {
    val asked = mutableListOf<String>()
    val loader =
      RcOnDemandTypefaceLoader(RcTypefaceLoader.Empty, this) { family ->
        asked += family
        RcManifestTypefaceLoader { url ->
            if (url.endsWith("fonts.json")) manifest.encodeToByteArray() else ByteArray(4)
          }
          .load("./google/$family/")
      }
    loader.prefetch(listOf("google:Lato", "Lato", "sans-serif"))
    assertTrue("lato" in loader.families)
    assertNotNull(loader.typeface("lato"))
    assertEquals(listOf("lato"), asked)
  }

  @Test
  fun theBaseLoaderAnswersFirst() = runTest {
    val base = RcManifestTypefaceLoader { url ->
      if (url.endsWith("fonts.json")) manifest.encodeToByteArray() else ByteArray(4)
    }
      .load("./fonts/")
    val asked = mutableListOf<String>()
    val loader =
      RcOnDemandTypefaceLoader(base, this) {
        asked += it
        null
      }
    assertNotNull(loader.typeface("lato"))
    advanceUntilIdle()
    assertEquals(emptyList(), asked)
  }
}
