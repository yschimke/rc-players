package ee.schimke.composeai.rcreactive.sample

import androidx.compose.ui.test.ExperimentalTestApi
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.rcreactive.creation.RcReactiveFeeds
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** `ws://127.0.0.1:3111`, with `database/` published there as `live-votes`; null in other runs. */
internal val SPACETIME: String? by lazy { System.getProperty("rc.reactive.spacetime") }

/** The whole path over a real database. See README.md. */
@OptIn(ExperimentalTestApi::class)
val SpacetimeTest by
  testSuite(testConfig = if (SPACETIME != null) TestConfig else TestConfig.disable()) {
    for (reads in listOf(true, false)) {
      test("votes go to the database and come from it, extensions: $reads") {
        spacetime(rows = 2) { db ->
          val player = Player(db.host, reads)
          play(player) {
            shows("Session 0", "0", "0", "Session 1", "0", "0")
            vote(row = 1)
            shows("Session 1", "1", "0", "Session 0", "0", "0")
            select(row = 0)
            shows("Session 1", "1", "1", "Session 0", "0", "0")
            db.call("vote", 0)
            db.call("vote", 0)
            shows("Session 0", "2", "0", "Session 1", "1", "1")
            db.call("add", 7, "New")
            shows("Session 0", "2", "0", "Session 1", "1", "1", "New", "0", "0")
            db.call("remove", 0)
            shows("Session 1", "1", "1", "New", "0", "0")
          }
        }
      }
    }

    test("the reducer's own reason is what a refused player is told") {
      spacetime(rows = 1) { db ->
        val player = Player(db.host)
        db.call("set_open", 0, false)
        play(player) {
          shows("Session 0", "0", "0")
          vote(row = 0)
          waitUntil(timeoutMillis = 10_000) { player.live.status.refused == "Voting is closed" }
          shows("Session 0", "0", "0")
        }
      }
    }

    test("players hear that the database is gone, and follow it again when it is back") {
      spacetime(rows = 1) { db ->
        val player = Player(db.host)
        play(player) {
          shows("Session 0", "0", "0")
          waitUntil(timeoutMillis = 10_000) { player.live.status.connected }
          db.cable.cut()
          waitUntil(timeoutMillis = 10_000) { !player.live.status.connected }
          vote(row = 0)
          waitUntil(timeoutMillis = 10_000) {
            player.live.status.refused == "The database is away"
          }
          db.call("vote", 0)
          shows("Session 0", "0", "0")
          db.cable.mend()
          waitUntil(timeoutMillis = 10_000) { player.live.status.connected }
          shows("Session 0", "1", "0")
        }
      }
    }

    for (seed in 0 until 3) {
      test("with everybody voting at once all end with the database's rows: $seed") {
        val random = Random(seed)
        spacetime(rows = 6) { db ->
          val players = List(3) { Player(db.host, reads = it < 2) }
          var tapped = 0
          together(players) { index, scene ->
            repeat(20) {
              when (random.nextInt(6)) {
                0 -> db.call("vote", random.nextInt(6))
                1 -> db.call("add", 100 + it + index * 100, "New ${random.nextInt(99)}")
                2 -> scene.runOnIdle { players[index].connect() }
                else ->
                  if (scene.texts().size >= 9) {
                    scene.vote(row = random.nextInt(3))
                    tapped++
                  }
              }
              scene.waitForIdle()
            }
          }
          assertTrue(tapped > 5)
          val rows = db.query()
          for (player in players.take(2)) {
            val held = player.live.sources.data(SESSIONS)?.encode()?.decodeToString()
            assertEquals(rows, sessions(held))
          }
        }
      }
    }
  }

private fun sessions(json: String?): List<Session> =
  Json.parseToJsonElement(checkNotNull(json)).jsonObject.getValue("rows").jsonArray.map {
    val row = it.jsonObject
    fun column(name: String) = row.getValue(name).jsonPrimitive
    Session(
      column("id").int,
      column("title").content,
      column("votes").int,
      column("open").boolean,
    )
  }

/** The server that follows the database, and a way to the database beside it. */
internal class SpacetimeServer(private val scope: CoroutineScope, private val client: HttpClient) {
  private val address = URI(checkNotNull(SPACETIME))
  private val http = java.net.http.HttpClient.newHttpClient()
  val cable = Cable(address.host, address.port)

  private val feeds: RcReactiveFeeds by lazy {
    RcReactiveFeeds(listOf(sessionFeed()), scope, database.live) { mutation ->
      database.call("vote", mutation.event.sessionId() ?: -1)
    }
  }
  private val list by lazy { feeds.list(SESSIONS, ROWS, ID) }
  val database =
    SpacetimeSessions(client, "ws://127.0.0.1:${cable.port}/v1/database/live-votes") {
      showing = System.nanoTime()
      list.show(it)
      shown++
    }
  val host by lazy { scope.sessionHost(feeds) }

  /** When the last of the database's news came, and how many there were. */
  @Volatile var showing = 0L
  @Volatile var shown = 0

  fun start() {
    scope.launch { database.follow() }
  }

  private fun post(path: String, body: String): String {
    val uri = URI("http://${address.host}:${address.port}/v1/database/live-votes/$path")
    val request =
      HttpRequest.newBuilder(uri)
        .header("content-type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build()
    val answer = http.send(request, HttpResponse.BodyHandlers.ofString())
    check(answer.statusCode() == 200) { "$path: ${answer.statusCode()} ${answer.body()}" }
    return answer.body()
  }

  /** Calls a reducer as somebody else does. */
  fun call(reducer: String, vararg args: Any) {
    post(
      "call/$reducer",
      args.joinToString(",", "[", "]") { if (it is String) "\"$it\"" else "$it" },
    )
  }

  /** What the database has, most votes first. */
  fun query(): List<Session> =
    Json.parseToJsonElement(post("sql", "SELECT * FROM session"))
      .jsonArray[0]
      .jsonObject
      .getValue("rows")
      .jsonArray
      .map {
        val row = it.jsonArray
        Session(
          row[0].jsonPrimitive.int,
          row[1].jsonPrimitive.content,
          row[2].jsonPrimitive.int,
          row[3].jsonPrimitive.boolean,
        )
      }
      .sortedWith(compareBy({ -it.votes }, { it.id }))
}

internal fun spacetime(rows: Int, block: (SpacetimeServer) -> Unit) {
  val scope = CoroutineScope(Dispatchers.Default)
  val client = HttpClient(CIO) { install(WebSockets) }
  val server = SpacetimeServer(scope, client)
  try {
    server.call("reset", rows)
    server.start()
    block(server)
  } finally {
    scope.cancel()
    client.close()
    server.cable.close()
  }
}

/** The connection to the database, which can be cut. */
internal class Cable(private val host: String, private val to: Int) {
  private val door = ServerSocket(0)
  private val open = CopyOnWriteArrayList<Socket>()
  @Volatile private var whole = true
  val port: Int
    get() = door.localPort

  init {
    thread(isDaemon = true) {
      while (!door.isClosed) {
        val here = runCatching { door.accept() }.getOrNull() ?: break
        if (!whole) {
          here.close()
          continue
        }
        val there = Socket(host, to)
        for (socket in listOf(here, there)) {
          socket.tcpNoDelay = true
          open += socket
        }
        carry(here, there)
        carry(there, here)
      }
    }
  }

  private fun carry(from: Socket, to: Socket) =
    thread(isDaemon = true) {
      runCatching { from.getInputStream().transferTo(to.getOutputStream()) }
      runCatching { from.close() }
      runCatching { to.close() }
    }

  fun cut() {
    whole = false
    open.forEach { it.close() }
    open.clear()
  }

  fun mend() {
    whole = true
  }

  fun close() {
    door.close()
    cut()
  }
}
