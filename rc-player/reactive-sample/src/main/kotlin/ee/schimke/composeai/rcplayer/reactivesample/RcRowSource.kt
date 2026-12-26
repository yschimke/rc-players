package ee.schimke.composeai.rcplayer.reactivesample

import androidx.compose.runtime.snapshots.SnapshotStateMap
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull

/** One row of a live query: column name to value. */
typealias Row = Map<String, JsonElement>

/**
 * All this experiment needs of a reactive database: a live query's rows as snapshot state, by key,
 * and a way to call the writes the database exposes. Both halves read the same [rows]: a client
 * binds them to a playing document's named values, and a server composes them.
 */
interface RcRowSource {
  /** The live rows of [table], by primary key; the source writes it, on any thread. */
  fun rows(table: String): SnapshotStateMap<String, Row>

  /**
   * Calls a reducer, mutation or function. Returns once it is sent; [rows] says when it is done.
   */
  suspend fun call(name: String, args: Map<String, JsonElement>)

  /** Bytes received since the start, for the measurements. */
  val bytesReceived: Long
}

fun Row.text(column: String): String = (this[column] as? JsonPrimitive)?.contentOrNull.orEmpty()

fun Row.int(column: String): Int =
  (this[column] as? JsonPrimitive)?.let { it.intOrNull ?: it.floatOrNull?.toInt() } ?: 0

fun Row.flag(column: String): Boolean = (this[column] as? JsonPrimitive)?.booleanOrNull ?: false
