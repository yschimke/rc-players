package ee.schimke.composeai.rcreactive.sample

import ee.schimke.composeai.rcreactive.RcRow
import ee.schimke.composeai.rcreactive.creation.RcMutationRefused
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The sessions of `database/`, with the most votes first, over SpacetimeDB's JSON WebSocket: it has
 * no Kotlin client. [client] needs the `WebSockets` plugin; [database] is
 * `ws://host:port/v1/database/name`. [show] is given the whole result, whose rows are the same
 * instances while they have not changed.
 */
class SpacetimeSessions(
  private val client: HttpClient,
  private val database: String,
  private val show: (List<RcRow>) -> Unit,
) {
  private class Row(val session: Session, val row: RcRow)

  private val rows = HashMap<Int, Row>()
  /** Those to be sent over the connection there is; it ends with that. */
  @Volatile private var calls = Channel<String>(Channel.UNLIMITED)
  private val asked = ConcurrentHashMap<Int, CompletableDeferred<String?>>()
  private val requests = AtomicInteger()
  private val reached = MutableStateFlow(false)

  val live: StateFlow<Boolean>
    get() = reached

  /** Follows the table until cancelled, connecting again when it has to. */
  suspend fun follow() {
    while (true) {
      try {
        connection()
      } catch (_: IOException) {
        // Reached again below, or tried again.
      } finally {
        reached.value = false
        // What was not sent yet is not to be made by the next connection.
        calls.cancel()
        // Whether these were made is not known.
        asked.keys.toList().forEach { asked.remove(it)?.complete("The database went away") }
      }
      delay(200)
    }
  }

  private suspend fun connection() =
    client.webSocket(
      "$database/subscribe?compression=None",
      request = { header(HttpHeaders.SecWebSocketProtocol, "v1.json.spacetimedb") },
    ) {
      send(SUBSCRIBE)
      val calls = Channel<String>(Channel.UNLIMITED)
      this@SpacetimeSessions.calls = calls
      val sending = launch { for (call in calls) send(call) }
      for (frame in incoming) if (frame is Frame.Text) take(frame.readText())
      sending.cancel()
    }

  /**
   * Calls a reducer, and returns once [show] has been given what it did. Throws [RcMutationRefused]
   * with the reducer's own reason.
   */
  suspend fun call(reducer: String, vararg args: Any) {
    if (!reached.value) throw RcMutationRefused("The database is away")
    val id = requests.incrementAndGet()
    val done = CompletableDeferred<String?>()
    asked[id] = done
    val sent =
      calls.trySend(
        buildJsonObject {
          putJsonObject("CallReducer") {
            put("reducer", reducer)
            put(
              "args",
              args.joinToString(",", "[", "]") { if (it is String) quoted(it) else "$it" },
            )
            put("request_id", id)
            put("flags", 0)
          }
        }
          .toString(),
      )
    if (sent.isFailure) {
      asked.remove(id)
      throw RcMutationRefused("The database is away")
    }
    done.await()?.let { throw RcMutationRefused(it) }
  }

  private fun quoted(text: String) = JsonPrimitive(text).toString()

  private fun take(text: String) {
    val message = Json.parseToJsonElement(text).jsonObject
    message["SubscriptionError"]?.let { error("SpacetimeDB refused the subscription: $it") }
    val first = message["SubscribeMultiApplied"]?.jsonObject?.get("update")
    val made = message["TransactionUpdate"]?.jsonObject
    val status = made?.get("status")?.jsonObject
    val update =
      first
        ?: status?.get("Committed")
        ?: message["TransactionUpdateLight"]?.jsonObject?.get("update")
    if (first != null) rows.clear()
    if (update != null) change(update.jsonObject)
    if (first != null) reached.value = true
    // Every caller's numbers start at 1, but only a caller gets the whole message.
    val request = made?.get("reducer_call")?.jsonObject?.get("request_id")?.jsonPrimitive?.int
    if (request != null) {
      asked.remove(request)?.complete(status?.get("Failed")?.jsonPrimitive?.content)
    }
  }

  private fun change(update: JsonObject) {
    val inserted = HashMap<Int, Session>()
    val deleted = HashSet<Int>()
    for (table in update["tables"]?.jsonArray.orEmpty()) {
      for (change in table.jsonObject.getValue("updates").jsonArray) {
        change.jsonObject.sessions("inserts").associateByTo(inserted) { it.id }
        change.jsonObject.sessions("deletes").mapTo(deleted) { it.id }
      }
    }
    // A changed row is a delete and an insert.
    rows.keys.removeAll(deleted - inserted.keys)
    inserted.forEach { (id, session) -> rows[id] = Row(session, session.row()) }
    show(rows.values.sortedWith(MOST_VOTES).map { it.row })
  }

  private fun JsonObject.sessions(field: String): List<Session> =
    this[field]?.jsonArray.orEmpty().map {
      session(Json.parseToJsonElement(it.jsonPrimitive.content))
    }

  /** The first result's rows are objects, and a transaction's arrays, in the columns' order. */
  private fun session(row: JsonElement): Session {
    val columns = if (row is JsonArray) COLUMNS.zip(row).toMap() else row.jsonObject
    fun column(name: String) = columns.getValue(name).jsonPrimitive
    return Session(
      column("id").int,
      column("title").content,
      column("votes").int,
      column("open").boolean,
    )
  }

  private companion object {
    val COLUMNS = listOf("id", "title", "votes", "open")
    val MOST_VOTES = compareBy<Row>({ -it.session.votes }, { it.session.id })
    val SUBSCRIBE = buildJsonObject {
      putJsonObject("SubscribeMulti") {
        putJsonArray("query_strings") { add(JsonPrimitive("SELECT * FROM session")) }
        put("request_id", 0)
        putJsonObject("query_id") { put("id", 1) }
      }
    }
      .toString()
  }
}
