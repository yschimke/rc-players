package ee.schimke.composeai.rccreation.bridge

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.ImageBitmap
import ee.schimke.composeai.rccreation.common.Profile
import ee.schimke.composeai.rccreation.common.RcPlatformProfiles
import ee.schimke.composeai.rccreation.compose.capture.RemoteCreationDisplayInfo
import ee.schimke.composeai.rccreation.compose.layout.RemoteComposable
import ee.schimke.composeai.rccreation.compose.modifier.LocalKeyedComponentIds
import ee.schimke.composeai.rcplayer.editstream.RcCapturedChanges
import ee.schimke.composeai.rcplayer.editstream.RcStreamEvent
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import ee.schimke.composeai.rcplayer.editstream.RcStreamOptions
import ee.schimke.composeai.rcplayer.editstream.RcStreamSender
import ee.schimke.composeai.rcplayer.editstream.RcStreamSource
import ee.schimke.composeai.rcplayer.editstream.RcWireIndex
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One live document that players come and go from (docs/design/RC_STREAM.md, "Gaps and closing"):
 * [content] stays composed in the scope [rcDocumentHost] was called on whether or not a player is
 * connected, and each version it renders is kept, as a small changeset from the one before, while
 * [RcStreamOptions.ringSize] and [RcStreamOptions.historyBytes] allow.
 *
 * Each [connect] is one player's stream of messages. A player that comes back after a gap with the
 * version it held gets one changeset from it to the newest, however many versions were made while
 * it was away; one whose version is no longer kept gets a whole document. A player that reads
 * slowly skips versions rather than queueing them.
 *
 * [close] ends the document for good: every connected player gets `End` and its flow completes, and
 * a player connecting later gets `Start` and `End` at once. When the scope is cancelled instead
 * (the server going away), each flow completes without `End`: a player may reconnect, and finds a
 * new stream or none.
 *
 * Every player sees the same document, rendered for the host's display: a player's `Display` is not
 * applied. Each player's `Event`s go to `onPlayerEvent`.
 */
@ExperimentalRcCreationApi
public class RcDocumentHost
internal constructor(
  private val source: RcStreamSource,
  private val thread: CoroutineDispatcher,
  private val onPlayerEvent: (RcStreamEvent) -> Unit,
) {
  /** Per connected player, the signal that it may have something to send; used on [thread]. */
  private val wakes = HashMap<RcStreamSender, Channel<Unit>>()

  internal lateinit var job: Job

  /** The stream every player of this document follows. */
  public val stream: Long
    get() = source.stream

  /**
   * One player's messages, starting with `Start`. [upstream] is what that player says back; a
   * [oneWay] player says nothing, and gets keyframes instead.
   */
  public fun connect(
    upstream: Flow<RcStreamMessage.Upstream> = emptyFlow(),
    oneWay: Boolean = false,
  ): Flow<RcStreamMessage.Downstream> = channelFlow {
    val wake = Channel<Unit>(Channel.CONFLATED)
    val outbound = Mutex()
    // Made and sent under one lock, so messages leave in the order the sender numbered them.
    // False once the batch ended the stream.
    suspend fun deliver(messages: () -> List<RcStreamMessage.Downstream>): Boolean =
      outbound.withLock {
        val batch = withContext(thread) { messages() }
        batch.forEach { send(it) }
        batch.none { it is RcStreamMessage.End }
      }
    val sender = withContext(thread) { source.connect(oneWay).also { wakes[it] = wake } }
    try {
      coroutineScope {
        // The document gone without an end (its scope cancelled): this player's stream stops too.
        val gone = launch {
          job.join()
          wake.close()
        }
        val reader =
          if (oneWay) null
          else
            launch {
              upstream.collect { message ->
                when (message) {
                  is RcStreamMessage.Event -> withContext(thread) { onPlayerEvent(message.event) }
                  is RcStreamMessage.Display -> Unit
                  else -> deliver { sender.onUpstream(message) }
                }
              }
            }
        if (deliver { sender.start() }) {
          for (signal in wake) if (!deliver { sender.pending() }) break
        }
        reader?.cancel()
        gone.cancel()
      }
    } finally {
      withContext(NonCancellable + thread) {
        wakes.remove(sender)
        sender.close()
      }
    }
  }

  /** How many versions are kept for players that come back, the newest included. */
  public suspend fun keptVersions(): Int = withContext(thread) { source.keptVersions }

  /**
   * Keeps the newest version only: a player that comes back with any other gets a whole document.
   * For a document nobody has followed for a long time.
   */
  public suspend fun forgetHistory() {
    withContext(thread) { source.forgetHistory() }
  }

  /**
   * Ends the document for good with [reason] (`RcStreamMessage.END_DONE` …): it stops composing,
   * every connected player gets `End`, and a player that connects later is told at once. Call it
   * from outside the content.
   */
  public suspend fun close(reason: Int = RcStreamMessage.END_DONE) {
    withContext(thread) { end(reason) }
    job.cancel()
  }

  internal fun end(reason: Int) {
    if (source.closed != null) return
    source.end(reason)
    wakes.values.forEach { it.trySend(Unit) }
  }

  internal fun publish(document: ByteArray, captured: RcCapturedChanges?) {
    if (source.closed != null) return
    if (source.update(RcWireIndex.of(document), captured)) wakes.values.forEach { it.trySend(Unit) }
  }
}

/**
 * Starts [content] as a live document in this scope, for players to [RcDocumentHost.connect] to and
 * leave as they like; see [RcDocumentHost]. The parameters are [rcDocumentStream]'s, but [display]
 * is fixed: one document serves every player.
 */
@ExperimentalRcCreationApi
public fun CoroutineScope.rcDocumentHost(
  display: RemoteCreationDisplayInfo,
  options: RcStreamOptions = RcStreamOptions(),
  profile: Profile = RcPlatformProfiles.ANDROIDX,
  encodePng: ((ImageBitmap) -> ByteArray?)? = null,
  onPlayerEvent: (RcStreamEvent) -> Unit = {},
  keyedComponentIds: Boolean = true,
  content: @Composable @RemoteComposable () -> Unit,
): RcDocumentHost {
  val keyedContent: @Composable @RemoteComposable () -> Unit = {
    CompositionLocalProvider(LocalKeyedComponentIds provides keyedComponentIds, content = content)
  }
  val thread = Dispatchers.Default.limitedParallelism(1)
  val host = RcDocumentHost(RcStreamSource(options), thread, onPlayerEvent)
  host.job =
    launch(thread) {
      // As in rcDocumentStream: writes from outside the composition reach it once applied.
      val applies = Channel<Unit>(Channel.CONFLATED)
      val writes = Snapshot.registerGlobalWriteObserver { applies.trySend(Unit) }
      launch { for (apply in applies) Snapshot.sendApplyNotifications() }
      try {
        compose(display, profile, encodePng, keyedContent, keyedComponentIds) { bytes, captured ->
          host.publish(bytes, captured)
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (error: Throwable) {
        host.end(RcStreamMessage.END_ERROR)
      } finally {
        writes.dispose()
        applies.close()
      }
    }
  return host
}
