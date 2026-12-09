package ee.schimke.composeai.rcplayer.editstream

/**
 * What a creator saw change between the version it published before and the one it publishes now,
 * as Compose recomposed it, for [RcStreamSource.publish]: a changeset from the version before skips
 * each component the creator says did not change without comparing it, and derives no id remap when
 * ids do not move.
 *
 * Only a hint: a wrong one makes a changeset that fails the player's `to` check, which costs a
 * resync and a whole document, never a wrong one on screen.
 */
public class RcCapturedChanges(
  /**
   * The component ids the creator keyed (from composition keys, so a component keeps its id from
   * one version to the next). Only these are trusted: any other is compared.
   */
  public val keyedComponents: Set<Int>,
  /** Of every component, each that may have changed and each that contains one that may have. */
  public val changedComponents: Set<Int>,
  /** Whether every id keeps its meaning from the version before: no remap is derived. */
  public val stableIds: Boolean = true,
) {
  /**
   * What changed from the version before this one to the version after [next]: a component is
   * unchanged only if it was keyed and unchanged in both, and ids are stable only if both kept
   * them. This is how changes buffered over several versions make one changeset across all of them.
   */
  public fun then(next: RcCapturedChanges): RcCapturedChanges =
    RcCapturedChanges(
      keyedComponents = keyedComponents intersect next.keyedComponents,
      changedComponents = changedComponents union next.changedComponents,
      stableIds = stableIds && next.stableIds,
    )

  /** Whether the component with id [componentId], and everything in it, is unchanged. */
  internal fun unchanged(componentId: Int): Boolean =
    componentId in keyedComponents && componentId !in changedComponents
}
