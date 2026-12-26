@file:OptIn(ExperimentalRcCreationApi::class)

package ee.schimke.composeai.rcplayer.reactivesample

import ee.schimke.composeai.rccreation.bridge.ExperimentalRcCreationApi
import ee.schimke.composeai.rccreation.bridge.RcDocumentHost
import ee.schimke.composeai.rccreation.bridge.rcDocumentHost
import ee.schimke.composeai.rccreation.compose.capture.RemoteCreationDisplayInfo
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive

/**
 * The server half: it follows the database, composes the screen, and streams each recomposition's
 * changes. A player holds no credentials for the database and knows nothing of its rows.
 */
class RcSessionsServer(
  private val scope: CoroutineScope,
  source: RcRowSource,
  widthPx: Int,
  heightPx: Int,
) : AutoCloseable {
  val host: RcDocumentHost =
    scope.rcDocumentHost(RemoteCreationDisplayInfo(widthPx, heightPx, 160)) {
      SessionsScreen(source.rows("session")) { id ->
        scope.launch { source.call(VOTE, mapOf("id" to JsonPrimitive(id))) }
      }
    }

  private val server =
    embeddedServer(CIO, port = 0, host = "127.0.0.1") {
        install(WebSockets)
        routing {
          webSocket("/rc/sessions") {
            val upstream = channelFlow {
              for (frame in incoming) if (frame is Frame.Binary)
                RcStreamMessage.decodeUpstream(frame.readBytes())?.let { send(it) }
            }
            host.connect(upstream).collect { outgoing.send(Frame.Binary(true, it.encode())) }
          }
        }
      }
      .start(wait = false)

  suspend fun url(): String =
    "ws://127.0.0.1:${server.engine.resolvedConnectors().first().port}/rc/sessions"

  override fun close() = server.stop(0, 0)
}

/** A player's end of the socket; [received] counts the bytes of what it is sent. */
fun followSessions(
  url: String,
  upstream: Flow<RcStreamMessage.Upstream>,
  received: AtomicLong = AtomicLong(),
): Flow<RcStreamMessage.Downstream> = channelFlow {
  HttpClient(ClientCIO) { install(ClientWebSockets) }
    .use { client ->
      client.webSocket(url) {
        launch { upstream.collect { outgoing.send(Frame.Binary(true, it.encode())) } }
        for (frame in incoming) {
          if (frame !is Frame.Binary) continue
          val bytes = frame.readBytes()
          received.addAndGet(bytes.size.toLong())
          RcStreamMessage.decodeDownstream(bytes)?.let { send(it) }
        }
      }
    }
}
