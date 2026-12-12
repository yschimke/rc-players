package ee.schimke.composeai.rcplayer.compose

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.text.font.FontFamily
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/**
 * An [RcTypefaceLoader] that fetches a family the first time a document names one [base] does not
 * have, and keeps it for its own life.
 *
 * **Why.** A stream's documents can name a family no manifest listed when the player started: a
 * device's screen whose app downloads a Google Font after launch (android-simulator names such text
 * `google:<Family>`). [base] answers what it can, as before; for anything else this asks [fetch]
 * once, in [scope], and answers null — the player's fallback face — until the family arrives.
 *
 * **Drawn again when it arrives.** The fetched families are snapshot state, so the composition or
 * draw that read a miss is invalidated when the family lands, rather than waiting for the next
 * document.
 *
 * **Cached.** A family is fetched once per loader, whether it came or not: a family [fetch] could
 * not supply stays in its fallback face rather than being asked for on every draw. A family that
 * came without a face text later asks for is fetched again, once per face, as a host's list of
 * faces can grow (an app downloads its bold after its regular). Keep the loader for the life of the
 * page or screen so the cache is worth having; HTTP caching of the files themselves is the host's
 * business.
 *
 * [typeface] is called during composition and draw, on the main thread, as for any loader.
 *
 * @param fetch the family's loader, or null where there is none. [family] arrives as
 *   [rcResolveTypeface] normalised it: lowercased, `google:` stripped.
 */
public class RcOnDemandTypefaceLoader(
  private val base: RcTypefaceLoader,
  private val scope: CoroutineScope,
  private val fetch: suspend (family: String) -> RcTypefaceLoader?,
) : RcTypefaceLoader {
  private val fetched = mutableStateMapOf<String, RcTypefaceLoader>()
  private val asked = mutableMapOf<String, Deferred<Unit>>()
  /** The faces (`family|weight|i`) a fetched family lacked and was fetched again for. */
  private val refetched = mutableSetOf<String>()

  /** [base]'s families and those fetched so far. */
  override val families: Set<String>
    get() = base.families + fetched.keys

  override fun typeface(family: String, variations: RcFontVariations?): FontFamily? {
    base.typeface(family, variations)?.let {
      return it
    }
    fetched[family]?.let {
      return it.typeface(family, variations)
    }
    ask(family)
    return null
  }

  /**
   * Fetches each of [families] (any case, `google:` or not) that [base] lacks, and returns once all
   * have come or failed, for a host that checks a document's families before it draws:
   * `composeSupportReport` would otherwise refuse a family no draw has asked for yet. A family
   * already fetched or asked for is not fetched again.
   */
  public suspend fun prefetch(families: Collection<String>) {
    families
      .map { it.trim().lowercase().removePrefix("google:").trim() }
      .filter { it.isNotEmpty() && it !in base.families }
      .mapNotNull(::ask)
      .forEach { it.await() }
  }

  /**
   * Notes that text asks for [family] at [weight] and [italic]. A family already fetched without
   * that face (the app downloaded its bold after its regular) is fetched again, once per face, and
   * drawn again when it comes; until then the nearest face it has stands in.
   */
  internal fun wants(family: String, weight: Int, italic: Boolean) {
    val loader = fetched[family] as? RcBundledTypefaceLoader ?: return
    val faces = loader.facesFor(family) ?: return
    if (faces.has(weight, italic)) return
    if (!refetched.add("$family|$weight|${if (italic) "i" else ""}")) return
    val previous = asked[family]
    asked[family] = scope.async {
      previous?.await()
      val again =
        try {
          fetch(family)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          null
        }
      if (again != null && family in again.families) fetched[family] = again
    }
  }

  /** Test-only: the faces fetched for [family]. */
  internal fun fetchedFaces(family: String): RcFontFaces? =
    (fetched[family] as? RcBundledTypefaceLoader)?.facesFor(family)

  /** The fetch of [family], started once; null for a family never to fetch. */
  private fun ask(family: String): Deferred<Unit>? {
    // A generic family is the host's or the built-in face: never a family to fetch.
    if (family in RC_GENERIC_FAMILIES) return null
    return asked.getOrPut(family) {
      scope.async {
        val loader =
          try {
            fetch(family)
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            null
          }
        if (loader != null && family in loader.families) fetched[family] = loader
      }
    }
  }
}
