package ee.schimke.composeai.rcplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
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
import ee.schimke.composeai.rcplayer.protocol.RcAlignByModifier
import ee.schimke.composeai.rcplayer.protocol.RcBorderModifier
import ee.schimke.composeai.rcplayer.protocol.RcDimensionConstraintsModifier
import ee.schimke.composeai.rcplayer.protocol.RcDraw3
import ee.schimke.composeai.rcplayer.protocol.RcDraw4
import ee.schimke.composeai.rcplayer.protocol.RcDraw6
import ee.schimke.composeai.rcplayer.protocol.RcDrawBitmap
import ee.schimke.composeai.rcplayer.protocol.RcFloatWord
import ee.schimke.composeai.rcplayer.protocol.RcNoArg
import ee.schimke.composeai.rcplayer.protocol.RcOpcodes
import ee.schimke.composeai.rcplayer.protocol.RcPaintData
import ee.schimke.composeai.rcplayer.protocol.RcTextLayout
import ee.schimke.composeai.rcplayer.protocol.RcZIndexModifier
import ee.schimke.composeai.rcplayer.runtime.RcLayoutNode
import ee.schimke.composeai.rcplayer.runtime.RcLinkedNode
import ee.schimke.composeai.rcplayer.runtime.RcPlayerState
import kotlin.math.abs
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

/**
 * Whether a child of [size] at [topLeft], which draws up to [reach] px outside its box (see
 * [drawReach]), is outside [this]. One that only touches it is not.
 */
internal fun Rect.leavesOut(topLeft: Offset, size: IntSize, reach: Float): Boolean =
  (reach == DRAWS_INSIDE && (size.width == 0 || size.height == 0)) ||
    topLeft.x - reach > right ||
    topLeft.y - reach > bottom ||
    topLeft.x + size.width + reach < left ||
    topLeft.y + size.height + reach < top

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

/**
 * Skips drawing this child of [window]'s container while it is outside it. Inside the animation
 * that moves the child, so that one on its way out of the window is drawn until it has left.
 */
@Composable
internal fun Modifier.rcSkippedOutside(
  window: RcVisibleWindow?,
  child: RcLayoutNode,
  state: RcPlayerState,
): Modifier {
  if (window == null) return this
  val reach = remember(child) { child.drawReach() }
  if (reach == DRAWS_ANYWHERE) return this
  return then(RcSkippedChildElement(window, child, state, reach))
}

private data class RcSkippedChildElement(
  val window: RcVisibleWindow,
  val child: RcLayoutNode,
  val state: RcPlayerState,
  val reach: Float,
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
  private var reach: Float,
) : Modifier.Node(), DrawModifierNode, LayoutAwareModifierNode {
  /**
   * Whether it has drawn since it last changed. It draws once wherever it is: that tells the player
   * what the drawing reads, such as the clock ([RcPlayerState.clockReadCount]).
   */
  private var drawn = false
  private var skipped = false

  fun follow(window: RcVisibleWindow, state: RcPlayerState, reach: Float) {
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
    return area.leavesOut(container.localPositionOf(own, Offset.Zero), own.size, reach)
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

/** Inside its bounds: nothing at all when they are empty, as a row past a full column's are. */
internal const val DRAWS_INSIDE = 0f

/** At the edge of its bounds, like text and images: something even when they are empty. */
private const val DRAWS_AT_EDGE = 1f

/** Not told by its bounds, or drawing it does more than draw. */
internal const val DRAWS_ANYWHERE = Float.POSITIVE_INFINITY

/**
 * How many px outside its bounds a component draws at most, as far as its modifiers and what it
 * holds can tell: from [DRAWS_INSIDE] to [DRAWS_ANYWHERE].
 */
internal fun RcLayoutNode.drawReach(): Float {
  val own =
    when (this) {
      is RcLayoutNode.Box -> decorationReach(canvasOperations)
      is RcLayoutNode.Row -> decorationReach(canvasOperations)
      is RcLayoutNode.Column -> decorationReach(canvasOperations)
      is RcLayoutNode.Content -> DRAWS_INSIDE
      is RcLayoutNode.CoreText ->
        textReach(resolvedStyle.intProperty(CORE_TEXT_OVERFLOW, RcTextLayout.OVERFLOW_CLIP))
      is RcLayoutNode.Text -> textReach(operation.overflow)
      is RcLayoutNode.Image -> DRAWS_AT_EDGE
      is RcLayoutNode.Canvas ->
        maxOf(
          canvasReach(canvasOperations),
          canvasReach(content?.operations),
          content?.drawReach() ?: 0f,
        )
      is RcLayoutNode.CanvasContent -> canvasReach(operations)
      // A flow's lines can run past it; a state layout and the layouts that pick between children
      // animate the change; a custom or embedded component is a player, or a host's code, of its
      // own.
      else -> DRAWS_ANYWHERE
    }
  var reach = maxOf(own, modifierReach())
  for (child in layoutChildren()) {
    if (reach == DRAWS_ANYWHERE) return reach
    reach = maxOf(reach, child.drawReach())
  }
  return reach
}

/** `CoreText`'s overflow style property. */
private const val CORE_TEXT_OVERFLOW = 10

/** Text that may show past its box has as many lines there as it needs. */
private fun textReach(overflow: Int): Float =
  if (overflow == RcTextLayout.OVERFLOW_VISIBLE) DRAWS_ANYWHERE else DRAWS_AT_EDGE

private fun RcLayoutNode.modifierReach(): Float =
  with(modifiers) {
    when {
      // A layer or an offset moves what it draws, and so does a visibility transition; a marquee
      // and a layout computation run on; a
      // required size can be larger than the box around it.
      graphicsLayer != null ||
        visibility != null ||
        alignBy?.isBaseline() == false ||
        marquee != null ||
        layoutComputes.isNotEmpty() ||
        placementModifiers.any { it !is RcZIndexModifier } ||
        dimensionConstraints.any {
          it is RcDimensionConstraintsModifier &&
            (it.type == RcDimensionConstraintsModifier.REQUIRED_HORIZONTAL ||
              it.type == RcDimensionConstraintsModifier.REQUIRED_VERTICAL)
        } -> DRAWS_ANYWHERE
      else ->
        ordered.maxOfOrNull { (it as? RcBorderModifier)?.reach() ?: DRAWS_INSIDE } ?: DRAWS_INSIDE
    }
  }

/**
 * A border is inside the bounds, but version 0's is centred on them. Its width may be in dp: half
 * of it, at a density of 8, which no screen has.
 */
private fun RcBorderModifier.reach(): Float =
  if (wireVersion != 0) DRAWS_AT_EDGE else maxOf(DRAWS_AT_EDGE, borderWidth.distance() * 4f)

/** A text's baseline is within it, unlike an anchor the document gives as a number. */
private fun RcAlignByModifier.isBaseline(): Boolean =
  line.referencedId == RcAlignByModifier.FIRST_BASELINE_ID ||
    line.referencedId == RcAlignByModifier.LAST_BASELINE_ID

/** A canvas stream that only repeats the component's modifiers draws nothing of its own. */
private fun RcLayoutNode.decorationReach(operations: List<RcLinkedNode>?): Float =
  if (drawsCanvasOperations(operations)) canvasReach(operations) else DRAWS_INSIDE

/**
 * How far a canvas draws from its box, which doesn't clip it: known only when every coordinate is a
 * number in the document and nothing moves them. One that evaluates (an expression, a loop, a
 * sound, a wake) does so as it is drawn, and other components may read what it wrote.
 */
private fun RcLayoutNode.canvasReach(operations: List<RcLinkedNode>?): Float {
  var farthest = 0f
  var stroke = 0f
  // How many strokes a sharp corner may reach: a sector's centre, with Compose's limit of 4 if the
  // canvas sets none.
  var miter = Stroke.DefaultMiter
  for (child in operations.orEmpty()) {
    val operation = (child as? RcLinkedNode.Operation)?.operation ?: return DRAWS_ANYWHERE
    if (operation in modifiers.ordered) continue
    when (operation) {
      is RcNoArg -> Unit
      is RcPaintData -> {
        stroke = maxOf(stroke, operation.largest(PAINT_STROKE_WIDTH))
        miter = maxOf(miter, operation.largest(PAINT_STROKE_MITER))
      }
      is RcDraw3 ->
        if (operation.opcode != RcOpcodes.DRAW_CIRCLE) return DRAWS_ANYWHERE
        else
          farthest =
            maxOf(
              farthest,
              maxOf(operation.first.distance(), operation.second.distance()) +
                operation.third.distance(),
            )
      is RcDraw4 ->
        when (operation.opcode) {
          RcOpcodes.DRAW_RECT,
          RcOpcodes.DRAW_OVAL,
          RcOpcodes.DRAW_LINE,
          RcOpcodes.CLIP_RECT ->
            farthest =
              maxOf(
                farthest,
                farthest(operation.first, operation.second, operation.third, operation.fourth),
              )
          else -> return DRAWS_ANYWHERE
        }
      is RcDraw6 ->
        farthest =
          maxOf(
            farthest,
            farthest(operation.first, operation.second, operation.third, operation.fourth),
            // Radii or angles: they don't reach further, but an expression is evaluated.
            if (operation.fifth.isLiteral() && operation.sixth.isLiteral()) 0f else DRAWS_ANYWHERE,
          )
      is RcDrawBitmap ->
        farthest =
          maxOf(
            farthest,
            farthest(operation.left, operation.top, operation.right, operation.bottom),
          )
      // A transform, text (as long as it is), and all that evaluates.
      else -> return DRAWS_ANYWHERE
    }
  }
  return maxOf(DRAWS_AT_EDGE, farthest + stroke * miter)
}

private fun RcFloatWord.isLiteral(): Boolean = value.isFinite()

/** How far this coordinate is from 0, when it is a number. */
private fun RcFloatWord.distance(): Float = if (isLiteral()) abs(value) else DRAWS_ANYWHERE

private fun farthest(a: RcFloatWord, b: RcFloatWord, c: RcFloatWord, d: RcFloatWord): Float =
  maxOf(maxOf(a.distance(), b.distance()), maxOf(c.distance(), d.distance()))

/**
 * The largest number these paint commands set with [command]. A word that only looks like the
 * command makes the reach too large, never too small.
 */
private fun RcPaintData.largest(command: Int): Float {
  var largest = 0f
  for (index in 0 until words.lastIndex) {
    if (words[index] and 0xffff == command) {
      largest = maxOf(largest, RcFloatWord(words[index + 1]).distance())
    }
  }
  return largest
}
