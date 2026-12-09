package ee.schimke.composeai.rcplayer.editstream

import ee.schimke.composeai.rcplayer.editstream.RcRoomNode.Key
import ee.schimke.composeai.rcplayer.editstream.RcRoomNode.RoomEvent

/**
 * Records a room as one of its peers sees it (docs/design/RC_STREAM_ROOMS.md): who joined and left,
 * and each document the [RcRoomNode] plays as a track, its creator in the track's
 * [peer][RcStreamRecordingFormat.META_PEER]. Feed it the node's events ([RcRoomNode.takeEvents])
 * with the time they happened; a node that records everything subscribes to every document it is
 * offered.
 *
 * Not thread-safe: call it where the node is driven.
 */
public class RcRoomRecorder(private val recorder: RcStreamRecorder) {
  private val offered = HashMap<Key, Map<String, String>>()
  private val tracks = HashMap<Key, RcStreamRecorder.Track>()

  /** Records [events], which happened at [micros]. */
  public fun record(micros: Long, events: List<RoomEvent>) {
    for (event in events) record(micros, event)
  }

  /** Records [event], which happened at [micros]. */
  public fun record(micros: Long, event: RoomEvent) {
    when (event) {
      is RoomEvent.Joined -> recorder.peer(micros, event.peer, present = true, event.meta)
      is RoomEvent.Left -> recorder.peer(micros, event.peer, present = false)
      is RoomEvent.Offered -> offered[event.key] = event.meta
      is RoomEvent.Withdrawn -> {
        offered.remove(event.key)
        tracks.remove(event.key)?.let { if (!it.ended) it.end(micros) }
      }
      is RoomEvent.Version -> {
        val key = event.subscription.key
        val version = event.update.version ?: return
        tracks
          .getOrPut(key) { open(micros, key) }
          .takeIf { !it.ended }
          ?.version(micros, version.bytes)
      }
      is RoomEvent.Ended -> tracks[event.subscription.key]?.let { if (!it.ended) it.end(micros) }
      // What players did to this peer's own documents, which it does not play.
      is RoomEvent.PlayerEvent,
      is RoomEvent.PlayerDisplay -> Unit
    }
  }

  /**
   * What [peer] did to [key]'s document ([RcRecordedInput]) at [micros]: a peer that shares its
   * input in the room, or this peer's own (0).
   */
  public fun input(micros: Long, key: Key, input: RcRecordedInput, peer: Long = 0L): Boolean =
    tracks[key]?.takeIf { !it.ended }?.input(micros, input, peer) ?: false

  private fun open(micros: Long, key: Key): RcStreamRecorder.Track =
    recorder.track(
      micros,
      offered[key].orEmpty() +
        (RcStreamRecordingFormat.META_PEER to RcStreamRecordingFormat.peerId(key.peer)),
    )
}
