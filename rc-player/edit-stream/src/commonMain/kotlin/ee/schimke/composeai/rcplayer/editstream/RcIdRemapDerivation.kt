package ee.schimke.composeai.rcplayer.editstream

/**
 * How [next] renumbered [previous]'s ids: the remap a changeset carries ([RcChangeset.derive]).
 *
 * Remote Compose allocates ids in the order a writer declares things, so one declaration early in a
 * document renumbers every id after it. Operations are aligned by their shape
 * ([RcWireIndex.shapeHash], their bytes with ids blanked), so a renumbering does not hide a match,
 * and the ids the aligned operations name give the remap. The alignment is the longest common run
 * of shapes (Myers), and gives up past [maxEditDistance] edits, moving nothing: two unrelated
 * documents share no ids worth moving.
 */
internal fun rcIdRemap(
  previous: RcWireIndex,
  next: RcWireIndex,
  maxEditDistance: Int = 2_000,
): RcIdRemap =
  if (previous.bytes.contentEquals(next.bytes)) RcIdRemap.Identity
  else RcIdRemapDerivation(previous, next, maxEditDistance).derive()

private class RcIdRemapDerivation(
  private val a: RcWireIndex,
  private val b: RcWireIndex,
  private val maxEditDistance: Int,
) {
  private val n = a.operationCount
  private val m = b.operationCount
  /** For each operation of [b], the operation of [a] it was aligned with, or -1. */
  private val matchOf = IntArray(m) { -1 }

  fun derive(): RcIdRemap {
    align()
    return remap()
  }

  /** Matches operations of equal shape: the common prefix and suffix, then Myers between them. */
  private fun align() {
    var prefix = 0
    while (prefix < n && prefix < m && a.shapeHash(prefix) == b.shapeHash(prefix)) {
      matchOf[prefix] = prefix
      prefix++
    }
    var suffix = 0
    while (
      suffix < n - prefix &&
        suffix < m - prefix &&
        a.shapeHash(n - 1 - suffix) == b.shapeHash(m - 1 - suffix)
    ) {
      matchOf[m - 1 - suffix] = n - 1 - suffix
      suffix++
    }
    val x = LongArray(n - prefix - suffix) { a.shapeHash(prefix + it) }
    val y = LongArray(m - prefix - suffix) { b.shapeHash(prefix + it) }
    myers(x, y) { i, j -> matchOf[prefix + j] = prefix + i }
  }

  /**
   * Myers' O((N+M)D) diff of [x] and [y], reporting each matched pair to [match]. Gives up,
   * matching nothing, past [maxEditDistance] edits: two unrelated documents are sent whole anyway.
   */
  private inline fun myers(x: LongArray, y: LongArray, match: (Int, Int) -> Unit) {
    val nx = x.size
    val ny = y.size
    if (nx == 0 || ny == 0) return
    val max = nx + ny
    val limit = minOf(max, maxEditDistance)
    val offset = max + 1
    val v = IntArray(2 * max + 3)
    // trace[d] is v for k in -d..d before round d.
    val trace = ArrayList<IntArray>()
    var found = -1
    rounds@ for (d in 0..limit) {
      trace += v.copyOfRange(offset - d, offset + d + 1)
      var k = -d
      while (k <= d) {
        var i =
          if (k == -d || (k != d && v[offset + k - 1] < v[offset + k + 1])) v[offset + k + 1]
          else v[offset + k - 1] + 1
        var j = i - k
        while (i < nx && j < ny && x[i] == y[j]) {
          i++
          j++
        }
        v[offset + k] = i
        if (i >= nx && j >= ny) {
          found = d
          break@rounds
        }
        k += 2
      }
    }
    if (found < 0) return
    var i = nx
    var j = ny
    for (d in found downTo 1) {
      val before = trace[d]
      val k = i - j
      val previousK =
        if (k == -d || (k != d && before[k - 1 + d] < before[k + 1 + d])) k + 1 else k - 1
      val previousI = before[previousK + d]
      val previousJ = previousI - previousK
      while (i > previousI && j > previousJ) {
        i--
        j--
        match(i, j)
      }
      i = previousI
      j = previousJ
    }
    while (i > 0 && j > 0) {
      i--
      j--
      match(i, j)
    }
  }

  /**
   * The id remap the matched operations agree on: each document id a matched operation of [a]
   * names, moved to the id its match in [b] names in the same field.
   */
  private fun remap(): RcIdRemap {
    val moves = HashMap<Int, Int>()
    var moved = false
    for (j in 0 until m) {
      val i = matchOf[j]
      if (i < 0) continue
      val fields = a.idFieldCount(i)
      if (fields == 0 || fields != b.idFieldCount(j)) continue
      for (f in 0 until fields) {
        if (a.idFieldKind(i, f) != b.idFieldKind(j, f)) continue
        val from = a.idFieldValue(i, f)
        if (from < RcIdRemap.FIRST_ID || from >= RcIdRemap.FIRST_OPERATOR) continue
        val to = b.idFieldValue(j, f)
        if (to < RcIdRemap.FIRST_ID || to >= RcIdRemap.FIRST_OPERATOR) continue
        if (from !in moves) {
          moves[from] = to
          if (from != to) moved = true
        }
      }
    }
    if (!moved) return RcIdRemap.Identity
    val from = moves.keys.toIntArray().apply { sort() }
    val to = IntArray(from.size) { moves.getValue(from[it]) }
    return RcIdRemap.of(from, to)
  }
}
