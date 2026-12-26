@file:Suppress("DEPRECATION")
@file:OptIn(
  ExperimentalTestApi::class,
  InternalComposeTracingApi::class,
  ExperimentalRcPlayerApi::class,
  ExperimentalRcCreationApi::class,
)

package ee.schimke.composeai.rcplayer.reactivesample

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import com.sun.management.OperatingSystemMXBean
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.rccreation.bridge.ExperimentalRcCreationApi
import ee.schimke.composeai.rccreation.bridge.rcDocumentHost
import ee.schimke.composeai.rccreation.compose.capture.RemoteCreationDisplayInfo
import ee.schimke.composeai.rcplayer.compose.ExperimentalRcPlayerApi
import ee.schimke.composeai.rcplayer.compose.RcStreamPlayer
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import ee.schimke.composeai.rcplayer.editstream.RcStreamReceiver
import java.io.File
import java.lang.management.ManagementFactory
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive

private const val WIDTH = 360

private const val HEIGHT = 640

private const val ROWS = 10

private const val NODE = "ee.schimke.composeai.rcplayer.compose.RenderLayoutNode"

/** Both halves against a real database; needs one running, so an ordinary run skips it. */
val RcReactiveMeasurementTest by testSuite {
  for (name in listOf("spacetime", "convex")) {
    val url = System.getProperty("rc.reactive.$name")
    val config = if (url != null) TestConfig else TestConfig.disable()
    test("$name: rows bound in the client", testConfig = config) {
      withSource(name, url!!) { source, scope -> bound(name, source, scope) }
    }
    test("$name: composed on the server", testConfig = config) {
      withSource(name, url!!) { source, scope -> served(name, source, scope) }
    }
  }
  for (shared in listOf(true, false)) {
    val users = 200
    test("server cost of $users players, ${if (shared) "one screen" else "a screen each"}") {
      fanOut(users, shared)
    }
  }
}

private fun withSource(name: String, url: String, block: (RcRowSource, CoroutineScope) -> Unit) {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  try {
    val source = runBlocking {
      if (name == "convex") ConvexRowSource.connect(scope, url)
      else
        SpacetimeRowSource.connect(
          scope,
          url,
          "live-sessions",
          mapOf(
            "session" to listOf("id", "title", "room", "votes", "live"),
            "design" to listOf("name", "document"),
          ),
        )
    }
    source.send("reset", "count" to JsonPrimitive(ROWS))
    await("the reset") {
      val rows = source.rows("session").toMap()
      rows.size == ROWS && rows.values.all { it.int("votes") == 0 }
    }
    block(source, scope)
  } finally {
    scope.cancel()
  }
}

private fun RcRowSource.send(name: String, vararg args: Pair<String, JsonPrimitive>) = runBlocking {
  call(name, args.toMap())
}

private fun RcRowSource.publish(design: ByteArray) =
  send(
    "publishDesign",
    "name" to JsonPrimitive("session-card"),
    "document" to JsonPrimitive(Base64.getEncoder().encodeToString(design)),
  )

private val LIVE_BLUE = Color(0xFF4FC3F7)

private fun RcRowSource.votes(id: Int) = rows("session")["$id"]?.int("votes") ?: -1

private fun await(what: String, condition: () -> Boolean) {
  val end = System.nanoTime() + 10_000_000_000
  while (!condition()) {
    check(System.nanoTime() < end) { "timed out waiting for $what" }
    Thread.sleep(0, 200_000)
  }
}

private fun bound(name: String, source: RcRowSource, scope: CoroutineScope) {
  val design = runBlocking { sessionCardDocument(WIDTH) }
  runSkikoComposeUiTest(Size(WIDTH.toFloat(), HEIGHT.toFloat()), Density(1f)) {
    show {
      BoundSessions(source, design, vote = { source.send(VOTE, "id" to JsonPrimitive(it)) })
    }
    settle()
    measure("$name bound", source, { source.bytesReceived }, arrived = { source.votes(3) })
    println("$name bound: template ${design.size} bytes")
    save("$name-bound")
    if (name == "spacetime") {
      // The bundled design first, since an earlier run left its own.
      source.publish(design)
      waitUntil(timeoutMillis = 10_000) { pixel(12, 64 + BAR) == LIVE_BLUE }
      source.publish(runBlocking { sessionCardDocument(WIDTH, Color.Green) })
      waitUntil(timeoutMillis = 10_000) { pixel(12, 64 + BAR) == Color.Green }
      println("$name bound: a published design restyled the open screen")
      save("$name-bound-restyled")
    }
  }
}

private fun served(name: String, source: RcRowSource, scope: CoroutineScope) {
  RcSessionsServer(scope, source, WIDTH, HEIGHT).use { server ->
    val url = runBlocking { server.url() }
    val received = AtomicLong()
    val upstream = Channel<RcStreamMessage.Upstream>(Channel.UNLIMITED)
    val stream = followSessions(url, upstream.receiveAsFlow(), received)
    val acked = AtomicLong()
    runSkikoComposeUiTest(Size(WIDTH.toFloat(), HEIGHT.toFloat()), Density(1f)) {
      show {
        RcStreamPlayer(
          stream,
          onUpstream = {
            if (it is RcStreamMessage.Ack) acked.incrementAndGet()
            upstream.trySend(it)
          },
          Modifier.fillMaxSize(),
        )
      }
      waitUntil(timeoutMillis = 10_000) { acked.get() > 0 }
      settle()
      println("$name served: first document ${received.get()} bytes")
      measure("$name served", source, { received.get() }, arrived = { received.get().toInt() })
      println("$name served: whole document ${runBlocking { server.host.latest() }?.size} bytes")
      save("$name-served")
    }
  }
}

/** Bytes, layout nodes recomposed and time for votes and an insert, then a real tap. */
private fun SkikoComposeUiTest.measure(
  what: String,
  source: RcRowSource,
  bytes: () -> Long,
  arrived: () -> Int,
) {
  val millis = ArrayList<Double>()
  val sizes = ArrayList<Long>()
  val nodes = ArrayList<Int>()
  repeat(20) {
    val before = bytes()
    val state = arrived()
    nodes += countingNodes {
      val start = System.nanoTime()
      source.send(VOTE, "id" to JsonPrimitive(3))
      await("a vote") { arrived() != state }
      millis += (System.nanoTime() - start) / 1e6
      settle()
    }
    sizes += bytes() - before
  }
  println(
    "$what: vote ${sizes.sorted()[10]} bytes, ${nodes.sorted()[10]} nodes, " +
      "median ${"%.1f".format(millis.sorted()[10])} ms, worst ${"%.1f".format(millis.max())} ms",
  )
  val before = bytes()
  val inserted = countingNodes {
    source.send("addSession", "id" to JsonPrimitive(ROWS), "title" to JsonPrimitive("Added live"))
    await("the insert") { source.rows("session").size == ROWS + 1 }
    settle()
  }
  println("$what: insert ${bytes() - before} bytes, $inserted nodes")
  // A tap goes to the database, by the client or the server, and comes back as a changed row.
  val votes = source.votes(5)
  onRoot().performTouchInput { click(Offset(100f, 5 * 64f + 20f)) }
  await("the tap") { source.votes(5) != votes }
  assertEquals(votes + 1, source.votes(5))
  settle()
  println("$what: a tap on card 5 came back as a vote")
}

/**
 * What one changed row costs a server: [users] players on one composition, or a composition each,
 * as a screen that differs by user needs. No database and no sockets: only the server's work.
 */
private fun fanOut(users: Int, shared: Boolean) {
  val rows = mutableStateMapOf<String, Row>()
  fun set(id: Int, votes: Int) {
    rows["$id"] =
      mapOf(
        "id" to JsonPrimitive(id),
        "title" to JsonPrimitive("Session $id"),
        "room" to JsonPrimitive("Room 1"),
        "votes" to JsonPrimitive(votes),
        "live" to JsonPrimitive(false),
      )
  }
  repeat(ROWS) { set(it, 0) }
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  val delivered = AtomicLong()
  val os = ManagementFactory.getOperatingSystemMXBean() as OperatingSystemMXBean
  fun heap(): Long {
    repeat(3) { System.gc() }
    return Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
  }
  try {
    val heapBefore = heap()
    val display = RemoteCreationDisplayInfo(WIDTH, HEIGHT, 160)
    val hosts =
      List(if (shared) 1 else users) { host ->
        scope.rcDocumentHost(display, applyNotifications = host == 0) {
          SessionsScreen(rows) {}
        }
      }
    repeat(users) { user ->
      val receiver = RcStreamReceiver()
      val upstream = Channel<RcStreamMessage.Upstream>(Channel.UNLIMITED)
      scope.launch {
        hosts[user % hosts.size].connect(upstream.receiveAsFlow()).collect { message ->
          val update = receiver.receive(message)
          update.upstream.forEach { upstream.send(it) }
          receiver.ack(update)?.let {
            upstream.send(it)
            delivered.incrementAndGet()
          }
        }
      }
    }
    await("the first versions") { delivered.get() >= users }
    fun change(votes: Int): Double {
      Thread.sleep(20)
      delivered.set(0)
      val start = System.nanoTime()
      set(3, votes)
      await("change $votes") { delivered.get() >= users }
      return (System.nanoTime() - start) / 1e6
    }
    repeat(60) { change(it + 1) } // Warm the JIT.
    val kept = (heap() - heapBefore) / users / 1024
    val cpu = os.processCpuTime
    val millis = List(40) { change(100 + it) }.sorted()
    val cpuEach = (os.processCpuTime - cpu) / 1e6 / millis.size
    println(
      "$users players, ${hosts.size} composition(s): a change reached all in median " +
        "${"%.1f".format(millis[20])} ms, ${"%.1f".format(cpuEach)} ms of CPU, " +
        "$kept KB held per player (both ends)",
    )
  } finally {
    scope.cancel()
  }
}

/** Where the bar is, down a card. */
private const val BAR = 45

private fun SkikoComposeUiTest.show(content: @Composable () -> Unit) = setContent { content() }

private fun SkikoComposeUiTest.pixel(x: Int, y: Int) = onRoot().captureToImage().toPixelMap()[x, y]

private fun SkikoComposeUiTest.settle() =
  repeat(3) {
    Thread.sleep(25)
    waitForIdle()
  }

private fun SkikoComposeUiTest.save(name: String) {
  val out = System.getProperty("rc.reactive.out") ?: return
  val file = File(out, "$name.png").apply { parentFile.mkdirs() }
  ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", file)
}

private fun countingNodes(block: () -> Unit): Int {
  var count = 0
  fun trace(on: Boolean) =
    Composer.setTracer(
      object : CompositionTracer {
        override fun isTraceInProgress() = on

        override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {
          if (info.substringBefore(" (") == NODE) count++
        }

        override fun traceEventEnd() {}
      },
    )
  trace(true)
  try {
    block()
  } finally {
    trace(false)
  }
  return count
}
