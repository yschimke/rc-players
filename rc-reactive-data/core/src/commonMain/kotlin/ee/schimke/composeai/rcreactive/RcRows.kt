package ee.schimke.composeai.rcreactive

import ee.schimke.composeai.rcdata.RcDataChange
import ee.schimke.composeai.rcdata.RcDataScalar
import ee.schimke.composeai.rcdata.RcDataStep

/**
 * One row of a query's result: its [key], and the whole of it in the source's format, as an element
 * of the list it is shown in. [fields] are the scalars directly in it that may change on their own;
 * when nothing else in [bytes] differs, a change of the row is those that do. Without them it is
 * the row again.
 */
public class RcRow(
  public val key: String,
  public val bytes: ByteArray,
  public val fields: Map<RcDataStep, RcDataScalar>? = null,
)

/**
 * The changes that make the list at [list], whose elements have their keys at [by] and are
 * [before], into [after]: the fewest rows moved, and nothing for one that is the same. A key may be
 * in each only once.
 */
public fun rcRowChanges(
  list: List<RcDataStep>,
  by: RcDataStep,
  before: List<RcRow>,
  after: List<RcRow>,
): List<RcDataChange> {
  fun at(key: String) = list + RcDataStep.Key(by, key)
  val places = HashMap<String, Int>(before.size * 2)
  before.forEachIndexed { index, row ->
    require(places.put(row.key, index) == null) { "Two rows have the key \"${row.key}\"" }
  }
  val keys = HashSet<String>(after.size * 2)
  for (row in after) require(keys.add(row.key)) { "Two rows have the key \"${row.key}\"" }

  val changes = ArrayList<RcDataChange>()
  for (row in before) if (row.key !in keys) changes += RcDataChange.Remove(at(row.key))
  val stays = increasing(IntArray(after.size) { places[after[it].key] ?: -1 })
  // From the end, so the row that each goes before is in its place.
  for (index in after.indices.reversed()) {
    val row = after[index]
    val next = after.getOrNull(index + 1)?.key
    val last = places[row.key]?.let(before::get)
    if (last == null) {
      changes += RcDataChange.Put(at(row.key), row.bytes, next)
      continue
    }
    if (!stays[index]) changes += RcDataChange.Move(at(row.key), next)
    if (last === row || last.bytes.contentEquals(row.bytes)) continue
    val fields = row.fields
    val were = last.fields
    if (fields != null && were != null && fields.keys == were.keys) {
      for ((step, value) in fields) {
        if (were[step] != value) changes += RcDataChange.Set(at(row.key) + step, value)
      }
    } else {
      changes += RcDataChange.Put(at(row.key), row.bytes)
    }
  }
  return changes
}

/** Which of [places] are in the longest run that only goes up; one below 0 never is. */
private fun increasing(places: IntArray): BooleanArray {
  val ends = IntArray(places.size)
  val previous = IntArray(places.size) { -1 }
  var length = 0
  for (index in places.indices) {
    if (places[index] < 0) continue
    var low = 0
    var high = length
    while (low < high) {
      val middle = (low + high) / 2
      if (places[ends[middle]] < places[index]) low = middle + 1 else high = middle
    }
    if (low > 0) previous[index] = ends[low - 1]
    ends[low] = index
    if (low == length) length++
  }
  val kept = BooleanArray(places.size)
  var index = if (length == 0) -1 else ends[length - 1]
  while (index >= 0) {
    kept[index] = true
    index = previous[index]
  }
  return kept
}
