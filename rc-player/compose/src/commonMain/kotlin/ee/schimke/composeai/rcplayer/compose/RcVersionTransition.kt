package ee.schimke.composeai.rcplayer.compose

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.BoundsTransform
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.SharedTransitionScope.ResizeMode
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import ee.schimke.composeai.rcplayer.runtime.RcLayoutNode

/**
 * How an [RcLiveDocument]'s player moves from one version to the next when the version changes the
 * document's structure: the same motion a `StateLayout` plays between its alternatives
 * ([RcAnimatedAlternatives]), played between versions of the whole document.
 *
 * A version that changes only values is taken in place, as without a transition, and never animates
 * here: what reads the value redraws. A version that changes structure — a recomposition that
 * inserted, removed, moved or rewrote components — cross-fades from the version shown to the new
 * one, and a component present in both, under the same key, **morphs** between its two bounds
 * instead of fading out in one place and in at another.
 *
 * The key is the component's id. A keyed creator (`rcDocumentStream`, `LocalKeyedComponentIds`)
 * takes a component's id from its composition key, so a component keeps its id from one version to
 * the next exactly when Compose would have kept the node: a title written by the same call site, a
 * list item under `key(item.id)`. A component the document names with an animation id
 * (`RemoteModifier.animationSpec(id)`) is matched by that instead, as a `StateLayout` matches its
 * shared elements, so a creator can pair components across call sites on purpose.
 *
 * Components are matched only between versions of one stream — a version made by a changeset, or
 * shown by a stream's receiver, whose ids continue the last version's. A [RcLiveDocument.replace]
 * starts afresh: its ids mean nothing against the last version's, so it cross-fades whole.
 *
 * Nothing about the motion depends on which version came first: going from B back to A plays the
 * same morph as A to B, reversed. A creator therefore writes each state of its content once, as an
 * ordinary composition, and never writes the transition between two of them.
 */
@Immutable
@ExperimentalRcPlayerApi
public class RcVersionTransition(
  /** How long the cross-fade and every morph run; 0 shows each version at once. */
  public val durationMillis: Int = 450,
  /**
   * Whether components present in both versions morph between their bounds. Off, a structural
   * version is a plain cross-fade.
   */
  public val shareComponents: Boolean = true,
) {
  override fun equals(other: Any?): Boolean =
    other is RcVersionTransition &&
      other.durationMillis == durationMillis &&
      other.shareComponents == shareComponents

  override fun hashCode(): Int = durationMillis * 31 + shareComponents.hashCode()

  override fun toString(): String =
    "RcVersionTransition(durationMillis=$durationMillis, shareComponents=$shareComponents)"

  public companion object {
    /** Every version shown at once, as a player without a transition does. */
    public val None: RcVersionTransition = RcVersionTransition(durationMillis = 0)
  }
}

/** Material's standard curve: a version settles rather than stops. */
private val VersionEasing: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

/**
 * The incoming version's fade: over the first half. With [fadeOutAfter] this is a fade-through —
 * the incoming version is opaque before the outgoing one starts to go, so two full-bleed
 * backgrounds never both sit at half alpha and dim what is behind them mid-move.
 */
private fun fadeInFirst(duration: Int): FiniteAnimationSpec<Float> =
  tween(durationMillis = duration / 2, easing = LinearEasing)

/** The outgoing version's fade: over the second half, under the now opaque incoming one. */
private fun fadeOutAfter(duration: Int): FiniteAnimationSpec<Float> =
  tween(durationMillis = duration - duration / 2, delayMillis = duration / 2, easing = LinearEasing)

/**
 * The transition a version's components are composed under, or null outside one (and inside a
 * `StateLayout`'s alternatives, whose own shared transition owns what is in them).
 */
@OptIn(ExperimentalSharedTransitionApi::class)
internal class RcVersionScope(
  val sharedTransitionScope: SharedTransitionScope,
  val animatedVisibilityScope: AnimatedVisibilityScope,
  val durationMillis: Int,
  /** The keys each component of the version being composed shares under ([versionKeys]). */
  val keys: Map<Int, Any>,
  /**
   * Keys whose component is the same in both versions of the transition running: drawn once, at its
   * morphing bounds, rather than cross-faded with an identical copy of itself.
   */
  val unchanged: Set<Any>,
)

internal val LocalRcVersionScope = compositionLocalOf<RcVersionScope?> { null }

/** What a version's components are keyed by in a transition: see [RcVersionTransition]. */
internal fun versionKeys(version: RcPreparedDocument?): Map<Int, Any> {
  val root = version?.layout ?: return emptyMap()
  val seen = HashMap<Any, Int>()
  val keys = HashMap<Int, Any>()
  rcVisitLayout(root) { node ->
    if (node is RcLayoutNode.Root || node is RcLayoutNode.Content) return@rcVisitLayout
    val animationId = node.sharedAnimationId?.takeIf { it != 0 && it != -1 }
    val key: Any =
      if (animationId != null) RcVersionKey.Animation(animationId)
      // Through the version's stable key, not the wire id: a changeset that renumbers ids (an
      // insert ahead of a component) moves a component's id, and [RcPreparedDocument.inheritKeys]
      // keeps what it was. Matching raw ids would pair it with whatever took its old id.
      else if (node.componentId != -1) RcVersionKey.Component(version.stableKey(node.componentId))
      else return@rcVisitLayout
    seen[key] = (seen[key] ?: 0) + 1
    keys[node.componentId] = key
  }
  // A key two components carry in one version names neither: `sharedBounds` must not see a key
  // twice in one branch (see [LocalRcSharedElementComponents]).
  return keys.filterValues { seen[it] == 1 }
}

internal sealed interface RcVersionKey {
  data class Component(val key: Long) : RcVersionKey

  data class Animation(val id: Int) : RcVersionKey
}

/** Keys whose component is equal in [from] and [to]. */
internal fun unchangedKeys(from: RcPreparedDocument?, to: RcPreparedDocument?): Set<Any> {
  val fromRoot = from?.layout ?: return emptySet()
  val toRoot = to?.layout ?: return emptySet()
  val before = HashMap<Any, RcLayoutNode>()
  val fromKeys = versionKeys(from)
  rcVisitLayout(fromRoot) { node -> fromKeys[node.componentId]?.let { before[it] = node } }
  val toKeys = versionKeys(to)
  val unchanged = HashSet<Any>()
  rcVisitLayout(toRoot) { node ->
    val key = toKeys[node.componentId] ?: return@rcVisitLayout
    val old = before[key] ?: return@rcVisitLayout
    if (old === node || old == node) unchanged += key
  }
  return unchanged
}

/**
 * Plays [shown] and, while a structural version arrives, the one it replaces: both composed by
 * [content], cross-faded, with their shared components morphing.
 */
@OptIn(ExperimentalSharedTransitionApi::class, ExperimentalRcPlayerApi::class)
@Composable
internal fun RcVersionTransitionHost(
  shown: RcPreparedDocument,
  transition: RcVersionTransition,
  modifier: Modifier,
  content: @Composable (version: RcPreparedDocument, modifier: Modifier) -> Unit,
) {
  val duration = if (LocalRcLayoutAnimations.current) transition.durationMillis else 0
  if (duration <= 0) {
    content(shown, modifier)
    return
  }
  // The pair the transition running goes between, kept for the components of both versions.
  val pair = remember { arrayOfNulls<RcPreparedDocument>(2) }
  val unchanged = remember { arrayOf<Set<Any>>(emptySet()) }
  if (pair[1] !== shown) {
    pair[0] = pair[1]
    pair[1] = shown
    // A version that continues the last one shares its components; a replacement only fades.
    unchanged[0] =
      if (transition.shareComponents && shown.continues != null) {
        unchangedKeys(pair[0], shown)
      } else emptySet()
  }
  SharedTransitionLayout(modifier) {
    AnimatedContent(
      targetState = shown,
      label = "rcVersion",
      transitionSpec = {
        (fadeIn(fadeInFirst(duration)) togetherWith fadeOut(fadeOutAfter(duration))).using(
          SizeTransform(clip = false) { _, _ -> tween(duration, easing = VersionEasing) },
        )
      },
    ) { version ->
      // Both sides share when the target continues the version it replaces: their ids agree.
      val shares = transition.shareComponents && pair[1]?.continues != null
      val keys = remember(version, shares) { if (shares) versionKeys(version) else emptyMap() }
      val scope =
        RcVersionScope(
          sharedTransitionScope = this@SharedTransitionLayout,
          animatedVisibilityScope = this@AnimatedContent,
          durationMillis = duration,
          keys = keys,
          unchanged = unchanged[0],
        )
      CompositionLocalProvider(LocalRcVersionScope provides scope) { content(version, Modifier) }
    }
  }
}

/**
 * The shared-bounds modifier a component takes in a version transition, or null outside one or for
 * a component with no key of its own. A component the other version has too morphs between its two
 * bounds; one that is the same in both is drawn once, at the morphing bounds.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun rcVersionSharedModifier(componentId: Int): Modifier? {
  val scope = LocalRcVersionScope.current ?: return null
  val key = scope.keys[componentId] ?: return null
  val duration = scope.durationMillis
  val boundsTransform =
    remember(duration) {
      BoundsTransform { _, _ -> tween(durationMillis = duration, easing = VersionEasing) }
    }
  with(scope.sharedTransitionScope) {
    val state = rememberSharedContentState(key = key)
    return if (key in scope.unchanged) {
      Modifier.sharedElement(
        sharedContentState = state,
        animatedVisibilityScope = scope.animatedVisibilityScope,
        boundsTransform = boundsTransform,
      )
    } else {
      Modifier.sharedBounds(
        sharedContentState = state,
        animatedVisibilityScope = scope.animatedVisibilityScope,
        enter = fadeIn(fadeInFirst(duration)),
        exit = fadeOut(fadeOutAfter(duration)),
        boundsTransform = boundsTransform,
        resizeMode = ResizeMode.RemeasureToBounds,
      )
    }
  }
}
