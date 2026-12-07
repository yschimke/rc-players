package ee.schimke.composeai.rcplayer.compose

import ee.schimke.composeai.rcplayer.runtime.RcLayoutNode

/**
 * [next] with every node equal to [previous]'s node of the same component id replaced by that node:
 * a version of a stream that changed one row hands the player the same instances for every other
 * row, so the player skips composing them (Compose compares a layout node by identity).
 *
 * Children are taken over first, so comparing a parent compares its children by identity: the walk
 * costs one comparison of each node's own fields, not of its subtree.
 */
internal fun rcReuseLayout(
  next: RcLayoutNode.Root,
  previous: RcLayoutNode.Root,
): RcLayoutNode.Root {
  val before = HashMap<Int, RcLayoutNode>()
  rcVisitLayout(previous) { if (it.componentId !in before) before[it.componentId] = it }
  return reuse(next, before) as RcLayoutNode.Root
}

private fun reuse(node: RcLayoutNode, before: Map<Int, RcLayoutNode>): RcLayoutNode {
  fun content(content: RcLayoutNode.Content): RcLayoutNode.Content =
    reuse(content, before) as RcLayoutNode.Content
  fun children(children: List<RcLayoutNode>): List<RcLayoutNode> {
    val reused = children.map { reuse(it, before) }
    return if (reused.indices.all { reused[it] === children[it] }) children else reused
  }
  val rebuilt: RcLayoutNode =
    when (node) {
      is RcLayoutNode.Root -> node.copy(children = children(node.children))
      is RcLayoutNode.Content -> node.copy(children = children(node.children))
      is RcLayoutNode.Custom ->
        RcLayoutNode.Custom(node.operation, node.modifiers, children(node.children))
      is RcLayoutNode.Canvas -> node.copy(content = node.content?.let(::content))
      is RcLayoutNode.Box -> node.copy(content = node.content?.let(::content))
      is RcLayoutNode.Row -> node.copy(content = content(node.content))
      is RcLayoutNode.Column -> node.copy(content = content(node.content))
      is RcLayoutNode.Flow -> node.copy(content = content(node.content))
      is RcLayoutNode.State -> node.copy(content = content(node.content))
      is RcLayoutNode.CollapsibleRow -> node.copy(content = content(node.content))
      is RcLayoutNode.CollapsibleColumn -> node.copy(content = content(node.content))
      is RcLayoutNode.FitBox -> node.copy(content = content(node.content))
      is RcLayoutNode.CanvasContent,
      is RcLayoutNode.Image,
      is RcLayoutNode.EmbeddedDoc,
      is RcLayoutNode.Text,
      is RcLayoutNode.CoreText -> node
    }
  val old = before[node.componentId] ?: return rebuilt
  return if (old == rebuilt) old else rebuilt
}

/** Calls [visit] for every node under [root], as the player renders them. */
internal fun rcVisitLayout(root: RcLayoutNode, visit: (RcLayoutNode) -> Unit) {
  val pending = ArrayDeque<RcLayoutNode>().apply { add(root) }
  while (pending.isNotEmpty()) {
    val node = pending.removeLast()
    visit(node)
    pending.addAll(node.layoutChildren())
    when (node) {
      is RcLayoutNode.Canvas -> node.content?.let(pending::add)
      is RcLayoutNode.Custom -> pending.addAll(node.children)
      else -> Unit
    }
  }
}

/**
 * What a component reads of the version shown through a composition local, kept in one object
 * across the versions a player takes in place ([RcPreparedDocument.stateBase]): providing a new
 * value would compose every component again, though a component the version did not change gets the
 * same answer from either version.
 */
internal class RcVersionView {
  /** The version shown; set each composition, before any component reads it. */
  lateinit var prepared: RcPreparedDocument

  /** [RcPreparedDocument.stableKey] of the version shown. */
  val stableKey: (Int) -> Long = { prepared.stableKey(it) }

  /** [RcPreparedDocument.plainComponents] of the version shown. */
  val plainComponents: Set<Int> =
    object : AbstractSet<Int>() {
      private val identity = Any()

      override val size: Int
        get() = prepared.plainComponents.size

      override fun contains(element: Int): Boolean = element in prepared.plainComponents

      override fun iterator(): Iterator<Int> = prepared.plainComponents.iterator()

      // One view, equal only to itself: the composition local it is provided through compares
      // the value it had with the value it has, and both are this view.
      override fun equals(other: Any?): Boolean = other === this

      override fun hashCode(): Int = identity.hashCode()
    }
}
