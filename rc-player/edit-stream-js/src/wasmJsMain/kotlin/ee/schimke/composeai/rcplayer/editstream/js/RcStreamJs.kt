@file:OptIn(ExperimentalJsExport::class)

package ee.schimke.composeai.rcplayer.editstream.js

import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import ee.schimke.composeai.rcplayer.editstream.RcStreamReceiver

/**
 * A stream's player end, for a page that plays documents with the TypeScript player
 * (docs/design/RC_STREAM.md).
 *
 * A page holds one stream per document it shows, by a name it picks. [rcStreamReceive] takes each
 * downstream frame the creator sent (a whole document, or a changeset against the version held) and
 * returns the next document's bytes for the player to load, or null when the frame made no version.
 * The stream keeps that version as a slot table, so the next changeset is applied in place and
 * decodes only what it wrote.
 *
 * What the page sends back (its `Hello`, a `Resync` when a changeset does not fit, the `Ack` once a
 * version is on screen) comes from [rcStreamUpstream], one frame a call, until it returns null.
 */
private class Stream {
  val receiver = RcStreamReceiver(decode = false)
  val upstream = ArrayDeque<ByteArray>()
  var last: RcStreamReceiver.Update? = null
}

private val streams = HashMap<String, Stream>()

private var lastError: String? = null

/**
 * Applies the downstream [frame] to [stream] and returns the version it made, or null (with
 * [rcStreamLastError] set when the frame could not be read).
 */
@JsExport
public fun rcStreamReceive(stream: String, frame: Uint8Array): Uint8Array? {
  lastError = null
  val state = streams.getOrPut(stream) { Stream() }
  val message =
    try {
      RcStreamMessage.decodeDownstream(frame.toByteArray())
    } catch (e: IllegalArgumentException) {
      lastError = e.message ?: e.toString()
      return null
    } ?: return null
  val update = state.receiver.receive(message)
  for (up in update.upstream) state.upstream.addLast(up.encode())
  if (update.version == null) {
    if (update.upstream.any { it is RcStreamMessage.Resync }) {
      lastError = "Stream '$stream' cannot apply message ${update.seq}: asked for a resync"
    }
    return null
  }
  state.last = update
  return update.version!!.bytes.toUint8Array()
}

/** Queues the `Ack` for the last version [rcStreamReceive] returned, once it is on screen. */
@JsExport
public fun rcStreamShown(stream: String) {
  val state = streams[stream] ?: return
  val update = state.last ?: return
  state.receiver.ack(update)?.let { state.upstream.addLast(it.encode()) }
  state.last = null
}

/** The next frame [stream] has for the creator, or null when there is none. */
@JsExport
public fun rcStreamUpstream(stream: String): Uint8Array? =
  streams[stream]?.upstream?.removeFirstOrNull()?.toUint8Array()

/** Forgets [stream] and what it held. */
@JsExport
public fun rcStreamClose(stream: String) {
  streams.remove(stream)
}

/**
 * The reason [stream] was ended with (`End`: 0 done, 1 error, 2 replaced, 3 gone), or -1 while it
 * may continue. An ended stream cannot be resumed: the page need not reconnect.
 */
@JsExport public fun rcStreamEnded(stream: String): Int = streams[stream]?.receiver?.endReason ?: -1

/** Why the last [rcStreamReceive] made no version, when it could not; null otherwise. */
@JsExport public fun rcStreamLastError(): String? = lastError
