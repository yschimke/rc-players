package ee.schimke.composeai.rcplayer.reactivesample

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.Snapshot
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Convex over its sync WebSocket, as its own clients speak it. Every change to a query's result
 * arrives as the whole result, so only the rows that differ are written.
 */
class ConvexRowSource private constructor(private val session: DefaultClientWebSocketSession) :
  RcRowSource {
  private val sessions = mutableStateMapOf<String, Row>()
  private val none = mutableStateMapOf<String, Row>()
  private val received = AtomicLong()
  private val requests = AtomicInteger()

  override val bytesReceived: Long
    get() = received.get()

  override fun rows(table: String) = if (table == "session") sessions else none

  override suspend fun call(name: String, args: Map<String, JsonElement>) {
    session.send(
      buildJsonObject {
        put("type", "Mutation")
        put("requestId", requests.getAndIncrement())
        put("udfPath", "sessions:$name")
        putJsonArray("args") { add(JsonObject(args)) }
      }
        .toString(),
    )
  }

  private suspend fun subscribe() {
    session.send(
      buildJsonObject {
        put("type", "Connect")
        put("connectionCount", 0)
        put("lastCloseReason", JsonNull)
        put("sessionId", UUID.randomUUID().toString())
      }
        .toString(),
    )
    session.send(
      buildJsonObject {
        put("type", "ModifyQuerySet")
        put("baseVersion", 0)
        put("newVersion", 1)
        putJsonArray("modifications") {
          addJsonObject {
            put("type", "Add")
            put("queryId", 0)
            put("udfPath", "sessions:list")
            putJsonArray("args") { addJsonObject {} }
          }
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
      if (message["type"]?.jsonPrimitive?.content != "Transition") continue
      for (change in message.getValue("modifications").jsonArray) {
        val value = change.jsonObject["value"]?.jsonArray ?: continue
        val next = value.associate { it.jsonObject.int("id").toString() to it.jsonObject }
        Snapshot.withMutableSnapshot {
          sessions.keys.retainAll(next.keys)
          for ((key, row) in next) if (sessions[key] != row) sessions[key] = row
        }
      }
    }
  }

  companion object {
    suspend fun connect(scope: CoroutineScope, server: String): ConvexRowSource {
      val client = HttpClient(CIO) { install(WebSockets) }
      val source = ConvexRowSource(client.webSocketSession("$server/api/1.31.0/sync"))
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
