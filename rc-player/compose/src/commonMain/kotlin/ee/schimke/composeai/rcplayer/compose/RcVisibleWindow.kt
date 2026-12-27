package ee.schimke.composeai.rcplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.IntSize
import ee.schimke.composeai.rcplayer.protocol.RcBorderModifier
import ee.schimke.composeai.rcplayer.protocol.RcDraw3
import ee.schimke.composeai.rcplayer.protocol.RcDraw4
import ee.schimke.composeai.rcplayer.protocol.RcDraw6
import ee.schimke.composeai.rcplayer.protocol.RcDrawBitmap
import ee.schimke.composeai.rcplayer.protocol.RcDrawBitmapInt
import ee.schimke.composeai.rcplayer.protocol.RcDrawBitmapScaled
import ee.schimke.composeai.rcplayer.protocol.RcDrawText
import ee.schimke.composeai.rcplayer.protocol.RcDrawTextAnchored
import ee.schimke.composeai.rcplayer.protocol.RcNoArg
import ee.schimke.composeai.rcplayer.protocol.RcPaintData
import ee.schimke.composeai.rcplayer.protocol.RcTextLayout
import ee.schimke.composeai.rcplayer.protocol.RcTransform2
import ee.schimke.composeai.rcplayer.protocol.RcZIndexModifier
import ee.schimke.composeai.rcplayer.runtime.RcLayoutNode
import ee.schimke.composeai.rcplayer.runtime.RcLinkedNode
import ee.schimke.composeai.rcplayer.runtime.RcPlayerState
import kotlin.math.max

/**
 * The part of a row or column that can be seen, with room around it, so that its children outside
 * need not be drawn.
 *
 * Compose draws every placed child, wherever it is: a list of 1,000 rows recorded all of them each
 * time one changed. A `LazyColumn` leaves such rows out altogether, but a document's rows are all
 * composed and measured, and stay in the semantics tree, as AndroidX has them. So only the drawing
 * is skipped, and a skipped row is drawn again before the frame that shows it.
 *
 * A scroll moves the layer the children are recorded in, without recording it again. So [area]
 * reaches a whole window past each edge, and moves (which records the children again) only once
 * what is seen comes near its edge: about once per window scrolled, not once per frame.
 */
internal class RcVisibleWindow(
  /**
   * Called after a skipped child is drawn: it may have started an animation, which only the
   * player's root looks for otherwise, and the root need not draw on that frame.
   */
  val onShown: () -> Unit,
) {
  /** What is drawn, in the container's own coordinates; null until known, when everything is. */
  var area: Rect? = null
    private set

  var coordinates: LayoutCoordinates? = null
    private set

  private val children = LinkedHashSet<RcSkippedChildNode>()

  fun add(child: RcSkippedChildNode) {
    children += child
  }

  fun remove(child: RcSkippedChildNode) {
    children -= child
  }

  /** Takes where the container is now; true when [area] moved. */
  fun moveTo(container: LayoutCoordinates): Boolean {
    coordinates = container
    val seen = container.seenArea() ?: return false
    if (area?.serves(seen) == true) return false
    area = seen.withRoom(1f)
    children.forEach { it.recheck() }
    return true
  }

  fun detach() {
    coordinates = null
    area = null
  }

  /** Whether [this] still has room around [seen], and is not many times too large for it. */
  private fun Rect.serves(seen: Rect): Boolean {
    val near = seen.withRoom(ROOM_LEFT)
    val whole = seen.withRoom(1f)
    return left <= near.left &&
      top <= near.top &&
      right >= near.right &&
      bottom >= near.bottom &&
      width <= whole.width * TOO_LARGE &&
      height <= whole.height * TOO_LARGE
  }

  private fun Rect.withRoom(windows: Float): Rect {
    val x = max(width, MIN_ROOM_PX) * windows
    val y = max(height, MIN_ROOM_PX) * windows
    return Rect(left - x, top - y, right + x, bottom + y)
  }

  private companion object {
    /** A sliver of a window still gets this much room: more than any scroll container's bleed. */
    const val MIN_ROOM_PX = 256f
    /** The room, in windows, at which the area moves on. */
    const val ROOM_LEFT = 0.25f
    const val TOO_LARGE = 2f
  }
}

/**
 * The part of these coordinates no ancestor clips away, in their own space. Null when there is none
 * or it can't be told (a layer scaled to nothing): the caller then keeps what it knew.
 */
private fun LayoutCoordinates.seenArea(): Rect? {
  if (!isAttached) return null
  val root = findRootCoordinates()
  val seen =
    root
      .localBoundingBoxOf(this, clipBounds = true)
      .intersect(Rect(0f, 0f, root.size.width.toFloat(), root.size.height.toFloat()))
  if (seen.width <= 0f || seen.height <= 0f) return null
  var left = Float.POSITIVE_INFINITY
  var top = Float.POSITIVE_INFINITY
  var right = Float.NEGATIVE_INFINITY
  var bottom = Float.NEGATIVE_INFINITY
  for (corner in arrayOf(seen.topLeft, seen.topRight, seen.bottomLeft, seen.bottomRight)) {
    val own = localPositionOf(root, corner)
    if (!own.x.isFinite() || !own.y.isFinite()) return null
    left = minOf(left, own.x)
    top = minOf(top, own.y)
    right = maxOf(right, own.x)
    bottom = maxOf(bottom, own.y)
  }
  return Rect(left, top, right, bottom)
}

/** Whether a child of [size] at [topLeft] is outside [this]. One that only touches it is not. */
internal fun Rect.leavesOut(topLeft: Offset, size: IntSize): Boolean =
  topLeft.x > right ||
    topLeft.y > bottom ||
    topLeft.x + size.width < left ||
    topLeft.y + size.height < top

/**
 * What a player's [RcVisibleWindow]s call when they show something; null when the player draws
 * everything: a component capture or a host's draw observer sees what is off screen too.
 */
internal val LocalRcOnRowsShown = staticCompositionLocalOf<(() -> Unit)?> { null }

/**
 * Fewer children than this are not worth telling apart: a card in a feed has a few, and each would
 * pay for a modifier.
 */
internal const val RC_WINDOWED_CHILDREN = 8

/** The window for a container of [count] children, or null when it draws all of them. */
@Composable
internal fun rememberRcVisibleWindow(count: Int): RcVisibleWindow? {
  val onShown = LocalRcOnRowsShown.current
  if (onShown == null || count < RC_WINDOWED_CHILDREN) return null
  return remember(onShown) { RcVisibleWindow(onShown) }
}

/**
 * Last on a container's chain, inside its scroll and padding: keeps [window] at what is seen of it.
 */
internal fun Modifier.rcVisibleWindow(window: RcVisibleWindow?): Modifier =
  if (window == null) this else then(RcVisibleWindowElement(window))

private data class RcVisibleWindowElement(val window: RcVisibleWindow) :
  ModifierNodeElement<RcVisibleWindowNode>() {
  override fun create() = RcVisibleWindowNode(window)

  override fun update(node: RcVisibleWindowNode) {
    node.window = window
  }

  override fun InspectorInfo.inspectableProperties() {
    name = "rcVisibleWindow"
  }
}

private class RcVisibleWindowNode(var window: RcVisibleWindow) :
  Modifier.Node(), GlobalPositionAwareModifierNode, DrawModifierNode {
  // Called after layout and before the draw of the same frame, for any move of the container or an
  // ancestor: a jump far down a list never shows a gap. The draw is invalidated here rather than
  // through snapshot state, which could take effect a frame later.
  override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
    if (window.moveTo(coordinates)) invalidateDraw()
  }

  override fun onDetach() {
    window.detach()
  }

  override fun ContentDrawScope.draw() {
    drawContent()
  }
}

/** Skips drawing this child of [window]'s container while it is outside it. */
@Composable
internal fun Modifier.rcSkippedOutside(
  window: RcVisibleWindow?,
  child: RcLayoutNode,
  state: RcPlayerState,
): Modifier {
  if (window == null) return this
  val reach = remember(child) { child.drawReach() }
  if (reach == RcDrawReach.Anywhere) return this
  return then(RcSkippedChildElement(window, child, state, reach))
}

private data class RcSkippedChildElement(
  val window: RcVisibleWindow,
  val child: RcLayoutNode,
  val state: RcPlayerState,
  val reach: RcDrawReach,
) : ModifierNodeElement<RcSkippedChildNode>() {
  override fun create() = RcSkippedChildNode(window, state, reach)

  override fun update(node: RcSkippedChildNode) = node.follow(window, state, reach)

  // By identity: a component a new version left alone keeps its node.
  override fun equals(other: Any?): Boolean =
    other is RcSkippedChildElement &&
      other.window === window &&
      other.child === child &&
      other.state === state

  override fun hashCode(): Int = child.componentId

  override fun InspectorInfo.inspectableProperties() {
    name = "rcSkippedOutside"
  }
}

internal class RcSkippedChildNode(
  private var window: RcVisibleWindow,
  private var state: RcPlayerState,
  private var reach: RcDrawReach,
) : Modifier.Node(), DrawModifierNode, LayoutAwareModifierNode {
  /**
   * Whether it has drawn since it last changed. It draws once wherever it is: that tells the player
   * what the drawing reads, such as the clock ([RcPlayerState.clockReadCount]).
   */
  private var drawn = false
  private var skipped = false

  fun follow(window: RcVisibleWindow, state: RcPlayerState, reach: RcDrawReach) {
    if (window !== this.window) {
      this.window.remove(this)
      window.add(this)
      this.window = window
    }
    this.state = state
    this.reach = reach
    drawn = false
  }

  override fun onAttach() {
    window.add(this)
  }

  override fun onDetach() {
    window.remove(this)
    drawn = false
    skipped = false
  }

  /** The window moved, or this child did: draws again if that shows or hides it. */
  fun recheck() {
    if (isAttached && drawn && isOutside() != skipped) invalidateDraw()
  }

  override fun onPlaced(coordinates: LayoutCoordinates) = recheck()

  private fun isOutside(): Boolean {
    val container = window.coordinates?.takeIf { it.isAttached } ?: return false
    val area = window.area ?: return false
    val own = requireLayoutCoordinates()
    if (!own.isAttached) return false
    val size = own.size
    if (reach == RcDrawReach.Inside && (size.width == 0 || size.height == 0)) return true
    return area.leavesOut(container.localPositionOf(own, Offset.Zero), size)
  }

  override fun ContentDrawScope.draw() {
    // A document that shows the time is drawn on each of its ticks, which stop when nothing drawn
    // reads the clock: a skipped row would come back showing an old time.
    if (drawn && state.clockReadCount == 0L && isOutside()) {
      skipped = true
      return
    }
    drawContent()
    drawn = true
    if (skipped) {
      skipped = false
      window.onShown()
    }
  }
}

/** Where a component draws, as far as its modifiers and what it holds can tell. */
internal enum class RcDrawReach {
  /** Inside its bounds: nothing at all when they are empty, as a row past a full column's are. */
  Inside,
  /** In and around its bounds: a border's stroke, text that overflows, a canvas. */
  Around,
  /** Not told by its bounds, or drawing it does more than draw. */
  Anywhere,
}

internal fun RcLayoutNode.drawReach(): RcDrawReach {
  val own =
    when (this) {
      is RcLayoutNode.Box -> decorationReach(canvasOperations)
      is RcLayoutNode.Row -> decorationReach(canvasOperations)
      is RcLayoutNode.Column -> decorationReach(canvasOperations)
      is RcLayoutNode.Flow -> maxOf(RcDrawReach.Around, decorationReach(canvasOperations))
      is RcLayoutNode.Content -> RcDrawReach.Inside
      is RcLayoutNode.CoreText ->
        if (
          resolvedStyle.intProperty(CORE_TEXT_OVERFLOW, RcTextLayout.OVERFLOW_CLIP) !=
            RcTextLayout.OVERFLOW_VISIBLE
        )
          RcDrawReach.Inside
        else RcDrawReach.Around
      is RcLayoutNode.Text,
      is RcLayoutNode.Image -> RcDrawReach.Around
      is RcLayoutNode.Canvas ->
        maxOf(
          canvasReach(canvasOperations),
          canvasReach(content?.operations),
          RcDrawReach.Around,
        )
      is RcLayoutNode.CanvasContent -> canvasReach(operations)
      // A state layout and the layouts that pick between children animate the change; a custom or
      // embedded component is a player, or a host's code, of its own.
      else -> RcDrawReach.Anywhere
    }
  var reach = maxOf(own, modifierReach())
  for (child in layoutChildren()) {
    if (reach == RcDrawReach.Anywhere) return reach
    reach = maxOf(reach, child.drawReach())
  }
  return reach
}

/** `CoreText`'s overflow style property. */
private const val CORE_TEXT_OVERFLOW = 10

private fun RcLayoutNode.modifierReach(): RcDrawReach =
  with(modifiers) {
    when {
      // A layer or an offset moves what it draws; a marquee and a layout computation run on.
      graphicsLayer != null ||
        marquee != null ||
        layoutComputes.isNotEmpty() ||
        placementModifiers.any { it !is RcZIndexModifier } -> RcDrawReach.Anywhere
      dimensionConstraints.isNotEmpty() || ordered.any { it is RcBorderModifier } ->
        RcDrawReach.Around
      else -> RcDrawReach.Inside
    }
  }

/** A canvas stream that only repeats the component's modifiers draws nothing of its own. */
private fun RcLayoutNode.decorationReach(operations: List<RcLinkedNode>?): RcDrawReach =
  if (drawsCanvasOperations(operations)) canvasReach(operations) else RcDrawReach.Inside

/**
 * [RcDrawReach.Around] for a canvas that only draws. One that evaluates (an expression, a loop, a
 * sound, a wake) does so as it is drawn, and other components may read what it wrote.
 */
private fun RcLayoutNode.canvasReach(operations: List<RcLinkedNode>?): RcDrawReach =
  if (
    operations.orEmpty().all { child ->
      when (val operation = (child as? RcLinkedNode.Operation)?.operation) {
        is RcNoArg,
        is RcPaintData,
        is RcDraw3,
        is RcDraw4,
        is RcDraw6,
        is RcTransform2,
        is RcDrawText,
        is RcDrawTextAnchored,
        is RcDrawBitmap,
        is RcDrawBitmapInt,
        is RcDrawBitmapScaled -> true
        else -> operation != null && operation in modifiers.ordered
      }
    }
  )
    RcDrawReach.Around
  else RcDrawReach.Anywhere
