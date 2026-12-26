package ee.schimke.composeai.rcplayer.reactivesample

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateMap
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * SpacetimeDB over its v1 JSON WebSocket, because it has no Kotlin client. [columns] gives each
 * subscribed table's columns in order, its key first: a transaction's rows arrive as arrays.
 */
class SpacetimeRowSource
private constructor(
  private val session: DefaultClientWebSocketSession,
  private val columns: Map<String, List<String>>,
) : RcRowSource {
  private val tables = ConcurrentHashMap<String, SnapshotStateMap<String, Row>>()
  private val received = AtomicLong()

  override val bytesReceived: Long
    get() = received.get()

  override fun rows(table: String) = tables.getOrPut(table) { mutableStateMapOf() }

  override suspend fun call(name: String, args: Map<String, JsonElement>) {
    // Reducer arguments are positional.
    session.send(
      buildJsonObject {
        putJsonObject("CallReducer") {
          // SpacetimeDB names a TypeScript `addSession` `add_session`.
          put("reducer", name.replace(Regex("[A-Z]")) { "_" + it.value.lowercase() })
          put("args", JsonArray(args.values.toList()).toString())
          put("request_id", 0)
          put("flags", 0)
        }
      }
        .toString(),
    )
  }

  private suspend fun subscribe() {
    session.send(
      buildJsonObject {
        putJsonObject("SubscribeMulti") {
          putJsonArray("query_strings") {
            for (table in columns.keys) add(JsonPrimitive("SELECT * FROM $table"))
          }
          put("request_id", 0)
          putJsonObject("query_id") { put("id", 1) }
        }
      }
        .toString(),
    )
  }

  private suspend fun follow() {
    for (frame in session.incoming) {
      if (frame !is Frame.Text) continue
      val text = frame.readText()
      received.addAndGet(text.length.toLong())
      val message = Json.parseToJsonElement(text).jsonObject
      val update =
        message["SubscribeMultiApplied"]?.jsonObject?.get("update")?.jsonObject
          ?: message["TransactionUpdate"]
            ?.jsonObject
            ?.get("status")
            ?.jsonObject
            ?.get("Committed")
            ?.jsonObject
          ?: message["TransactionUpdateLight"]?.jsonObject?.get("update")?.jsonObject
          ?: continue
      // One transaction is one snapshot: no reader sees half of it.
      Snapshot.withMutableSnapshot {
        for (table in update["tables"]?.jsonArray.orEmpty()) apply(table.jsonObject)
      }
    }
  }

  private fun apply(table: JsonObject) {
    val name = table.getValue("table_name").jsonPrimitive.content
    val columns = columns[name] ?: return
    val rows = rows(name)
    for (update in table.getValue("updates").jsonArray) {
      val inserts = update.jsonObject.rows("inserts", columns)
      val kept = inserts.mapTo(HashSet()) { it.text(columns.first()) }
      for (row in update.jsonObject.rows("deletes", columns)) {
        val key = row.text(columns.first())
        if (key !in kept) rows.remove(key)
      }
      for (row in inserts) rows[row.text(columns.first())] = row
    }
  }

  private fun JsonObject.rows(field: String, columns: List<String>): List<Row> =
    this[field]?.jsonArray.orEmpty().map { encoded ->
      when (val row = Json.parseToJsonElement(encoded.jsonPrimitive.content)) {
        is JsonArray -> columns.zip(row).toMap()
        else -> row.jsonObject
      }
    }

  companion object {
    suspend fun connect(
      scope: CoroutineScope,
      server: String,
      database: String,
      columns: Map<String, List<String>>,
    ): SpacetimeRowSource {
      val client = HttpClient(CIO) { install(WebSockets) }
      val session =
        client.webSocketSession("$server/v1/database/$database/subscribe?compression=None") {
          header(HttpHeaders.SecWebSocketProtocol, "v1.json.spacetimedb")
        }
      val source = SpacetimeRowSource(session, columns)
      source.subscribe()
      scope.launch {
        try {
          source.follow()
        } finally {
          client.close()
        }
      }
      return source
    }
  }
}
