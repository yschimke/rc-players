package ee.schimke.composeai.rcplayer.editstream

import ee.schimke.composeai.rcplayer.protocol.RcOpcodes

/**
 * A document held as Compose holds a composition: its operations in a gap buffer, each group's size
 * kept at its head, edited in place by a changeset ([RcChangeset]) through a cursor, as Compose's
 * `SlotWriter` edits its slot table. An edit moves the gap to the cursor and fills or widens it
 * there, so a change near the last one costs what it changes, not the document's length.
 *
 * Operation bytes live in an append-only arena: the previous document's bytes as they came, then
 * each operation a changeset inserted or rewrote. [bytes] writes the current document out.
 */
public class RcSlotTable private constructor(arena: ByteArray, capacity: Int) {
  private var arena = arena
  private var arenaSize = arena.size

  // Parallel gap buffers, one entry per operation: where its bytes are, and its item's size in
  // entries (a group's head counts its children and its CONTAINER_END; anything else is 1).
  private var starts = IntArray(capacity)
  private var lengths = IntArray(capacity)
  private var sizes = IntArray(capacity)
  private var keys = LongArray(capacity)
  private var gapStart = 0
  private var gapLength = capacity

  /** The operations in the document. */
  public val operationCount: Int
    get() = starts.size - gapLength

  private fun physical(i: Int): Int = if (i < gapStart) i else i + gapLength

  private fun size(i: Int): Int = sizes[physical(i)]

  /** The key operation [i] was matched by ([RcChangeset.key]), when it heads a changed group. */
  private fun keyOf(i: Int): Long = keys[physical(i)]

  /**
   * Applies [changeset] in place, checking it makes the document it names; returns the keys of the
   * groups it changed (component ids for a layout group, see [RcChangeset.key]), innermost first:
   * what a player rebuilds, keeping every other group as it was.
   */
  public fun apply(changeset: ByteArray): RcChangesetResult {
    require(RcChangeset.isChangeset(changeset)) { "Not a changeset" }
    val r = RcEditReader(changeset, 1)
    val previousCount = r.varint()
    require(previousCount == operationCount) {
      "Changeset is for $previousCount operations, the table holds $operationCount"
    }
    val nextHash = r.int32()
    val nextLength = r.varint()
    val remap = r.remap()
    // Ids move first, in every operation the table holds, as [RcEdits]' COPY_REMAPPED moves the
    // ones it copies: a renumbering is not a change of any group.
    if (!remap.isIdentity) {
      val index = RcWireIndex.of(bytes())
      val moved = RcByteBuffer(index.bytes.size)
      for (i in 0 until index.operationCount) {
        val op = index.operationBytes(i, remap)
        moved.bytes(op, 0, op.size)
      }
      load(moved.toByteArray())
    }
    val heads = ArrayList<Int>()
    val changed = LinkedHashSet<Long>()
    var topChanged = false
    fun touched() {
      if (heads.isEmpty()) topChanged = true else changed += keyOf(heads.last())
    }
    var c = 0
    fun parentEnd(): Int =
      if (heads.isEmpty()) operationCount else heads.last() + size(heads.last()) - 1
    while (r.remaining() > 0) {
      val word = r.varint()
      val n = word ushr 3
      when (word and 7) {
        RcChangeset.SKIP ->
          repeat(n) {
            require(c < parentEnd()) { "Skip past the group's end" }
            c += size(c)
          }
        RcChangeset.DOWN -> {
          require(c < parentEnd() && size(c) > 1) { "Down into an operation that is not a group" }
          heads += c
          c++
        }
        RcChangeset.UP -> {
          require(heads.isNotEmpty()) { "Up from the top level" }
          val head = heads.removeAt(heads.size - 1)
          c = head + size(head)
        }
        RcChangeset.REMOVE -> {
          var span = 0
          repeat(n) {
            require(c + span < parentEnd()) { "Remove past the group's end" }
            span += size(c + span)
          }
          remove(c, span)
          grow(heads, -span)
          touched()
        }
        RcChangeset.MOVE -> {
          var from = c
          repeat(n) {
            require(from < parentEnd()) { "Move from past the group's end" }
            from += size(from)
          }
          require(from < parentEnd()) { "Move from past the group's end" }
          val span = size(from)
          val moved =
            (from until from + span).map { physical(it) }.let { at -> at.map { slot(it) } }
          remove(from, span)
          insertSlots(c, moved)
          touched()
        }
        RcChangeset.INSERT -> {
          require(n <= r.remaining()) { "Insert past the changeset's end" }
          val slots = scan(changeset, r.position, r.position + n)
          r.position += n
          insertSlots(c, slots)
          c += slots.size
          grow(heads, slots.size)
          touched()
        }
        RcChangeset.UPDATE -> {
          require(n <= r.remaining()) { "Update past the changeset's end" }
          require(c < parentEnd()) { "Update past the group's end" }
          val slots = scan(changeset, r.position, r.position + n, head = true)
          r.position += n
          require(slots.size == 1) { "An update is one operation, not ${slots.size}" }
          val p = physical(c)
          starts[p] = slots[0].start
          lengths[p] = slots[0].length
          if (size(c) > 1) changed += keyOf(c) else touched()
          keys[p] = if (size(c) > 1) keys[p] else slots[0].key
        }
        RcChangeset.PATCH -> {
          val prefix = r.varint()
          val suffix = r.varint()
          require(n <= r.remaining()) { "Patch past the changeset's end" }
          require(c < parentEnd()) { "Patch past the group's end" }
          val p = physical(c)
          require(prefix + suffix <= lengths[p]) { "Patch keeps more than the operation" }
          val op = ByteArray(prefix + n + suffix)
          arena.copyInto(op, 0, starts[p], starts[p] + prefix)
          changeset.copyInto(op, prefix, r.position, r.position + n)
          arena.copyInto(op, prefix + n, starts[p] + lengths[p] - suffix, starts[p] + lengths[p])
          r.position += n
          val slots = scan(op, 0, op.size, head = true)
          require(slots.size == 1) { "A patch makes one operation, not ${slots.size}" }
          starts[p] = slots[0].start
          lengths[p] = slots[0].length
          if (size(c) > 1) changed += keyOf(c) else touched()
          keys[p] = if (size(c) > 1) keys[p] else slots[0].key
        }
        else -> error("Unknown changeset operation ${word and 7}")
      }
    }
    require(heads.isEmpty()) { "Changeset ends inside a group" }
    val out = bytes()
    require(out.size == nextLength && RcWireIndex.contentHash(out, 0, out.size) == nextHash) {
      "Changeset made a different document"
    }
    return RcChangesetResult(changed.toList(), topChanged)
  }

  /** The document's bytes. */
  public fun bytes(): ByteArray {
    var total = 0
    for (i in 0 until operationCount) total += lengths[physical(i)]
    val out = ByteArray(total)
    var at = 0
    for (i in 0 until operationCount) {
      val p = physical(i)
      arena.copyInto(out, at, starts[p], starts[p] + lengths[p])
      at += lengths[p]
    }
    return out
  }

  private class Slot(val start: Int, val length: Int, val size: Int, val key: Long)

  private fun slot(p: Int) = Slot(starts[p], lengths[p], sizes[p], keys[p])

  /** Every open group's size changes by [delta]: they all contain the cursor. */
  private fun grow(heads: List<Int>, delta: Int) {
    for (head in heads) sizes[physical(head)] += delta
  }

  /** [from, to) of [source], whole operations, appended to the arena as slots with their sizes. */
  private fun scan(source: ByteArray, from: Int, to: Int, head: Boolean = false): List<Slot> {
    val fragment = source.copyOfRange(from, to)
    val index = RcWireIndex.of(fragment)
    val tree = RcGroupTree(index, head)
    val base = append(fragment)
    return List(index.operationCount) {
      Slot(
        base + index.start(it),
        tree.end(it + 1) - index.start(it),
        if (tree.opens[it]) tree.itemEnd[it] - it else 1,
        tree.key(it),
      )
    }
  }

  private fun append(bytes: ByteArray): Int {
    if (arenaSize + bytes.size > arena.size) {
      arena = arena.copyOf(maxOf(arena.size * 2, arenaSize + bytes.size))
    }
    bytes.copyInto(arena, arenaSize)
    arenaSize += bytes.size
    return arenaSize - bytes.size
  }

  /** Moves the gap to logical index [to]. */
  private fun moveGap(to: Int) {
    if (to == gapStart) return
    if (to < gapStart) {
      val n = gapStart - to
      for (array in intArrays()) array.copyInto(array, to + gapLength, to, gapStart)
      keys.copyInto(keys, to + gapLength, to, gapStart)
      gapStart -= n
    } else {
      val n = to - gapStart
      val from = gapStart + gapLength
      for (array in intArrays()) array.copyInto(array, gapStart, from, from + n)
      keys.copyInto(keys, gapStart, from, from + n)
      gapStart += n
    }
  }

  private fun intArrays() = arrayOf(starts, lengths, sizes)

  private fun remove(at: Int, count: Int) {
    moveGap(at)
    gapLength += count
  }

  private fun insertSlots(at: Int, slots: List<Slot>) {
    if (slots.size > gapLength) widen(slots.size)
    moveGap(at)
    for (slot in slots) {
      starts[gapStart] = slot.start
      lengths[gapStart] = slot.length
      sizes[gapStart] = slot.size
      keys[gapStart] = slot.key
      gapStart++
      gapLength--
    }
  }

  private fun widen(atLeast: Int) {
    val capacity = maxOf(starts.size * 2, operationCount + atLeast + 16)
    val extra = capacity - starts.size
    val tail = starts.size - (gapStart + gapLength)
    fun IntArray.widened() =
      IntArray(capacity).also {
        copyInto(it, 0, 0, gapStart)
        copyInto(it, capacity - tail, size - tail, size)
      }
    starts = starts.widened()
    lengths = lengths.widened()
    sizes = sizes.widened()
    keys =
      LongArray(capacity).also {
        keys.copyInto(it, 0, 0, gapStart)
        keys.copyInto(it, capacity - tail, keys.size - tail, keys.size)
      }
    gapLength += extra
  }

  /** Holds [document] alone, every slot and the arena made afresh. */
  private fun load(document: ByteArray) {
    val index = RcWireIndex.of(document)
    val tree = RcGroupTree(index)
    val count = index.operationCount
    val capacity = count + 16
    arena = document.copyOf()
    arenaSize = document.size
    starts = IntArray(capacity)
    lengths = IntArray(capacity)
    sizes = IntArray(capacity)
    keys = LongArray(capacity)
    for (i in 0 until count) {
      starts[i] = index.start(i)
      lengths[i] = tree.end(i + 1) - index.start(i)
      sizes[i] = if (tree.opens[i]) tree.itemEnd[i] - i else 1
      keys[i] = tree.key(i)
    }
    // The gap starts after the operations, as an empty Compose slot table's does.
    gapStart = count
    gapLength = capacity - count
  }

  public companion object {
    /** [document]'s operations as a table, ready for changesets. */
    public fun of(document: ByteArray): RcSlotTable =
      RcSlotTable(document, 0).apply { load(document) }
  }
}

/**
 * What [RcSlotTable.apply] changed: the keys of the groups whose own children or head it edited,
 * innermost first, and whether it edited the document's top level.
 */
public data class RcChangesetResult(val changedGroups: List<Long>, val topLevelChanged: Boolean)

/** The component id in a layout group's key ([RcChangeset.key]), or null for another group. */
public fun rcComponentIdOfKey(key: Long): Int? =
  if (key < 0 || (key ushr 32).toInt() !in RcOpcodes.CONTAINER_STARTS) null else key.toInt()
