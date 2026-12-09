# RC stream rooms: any peer creates and plays, peers come and go

An [RC stream](RC_STREAM.md) is one creator and one player for one document. A **room** is many
peers, each of which may create documents and play any other peer's, joined in one place, and they
join and leave while it runs. Some examples:

- two apps on one link, each showing the other a panel;
- a whiteboard where every participant draws their own layer;
- a simulator session that a second viewer, or a recorder, joins halfway through.

The room adds no new way to send a document. Each document still travels as an ordinary RC stream
(`Start`, `Document`, `Changeset`, `End` down; `Hello`, `Ack`, `Resync`, `Display`, `Event` up),
carried in a frame that says which document it belongs to. What the room adds:

- who is in it;
- which documents they offer;
- who follows which;
- relaying between links.

`RcRoomTest` runs it all over in-memory links:

- two peers on one link each create a document and play the other's, changesets after the first
  version, and a tap reaches its creator as the tapper's;
- clients of a hub follow one client's document, one joining late gets the newest version, one is
  lost when its link drops, and the creator leaves;
- a finished document ends done, with its final version, and is withdrawn;
- a peer records the room: who came and went, its documents as tracks, and who did what.

## The shape

**Peers are joined by links into a tree.** Two peers on one link is the smallest room, and a hub
with its clients is the usual one. A hub is just another peer: it can offer documents of its own,
or none.

- **Peer ids** are random `u64`s, as stream ids are, so nobody hands them out.
- **Document numbers** are each peer's own. A document in the room is `(peer, document)`.
- **Either side creates.** Any peer may offer documents and follow any other's, whichever end of a
  link it is on, so "creator" and "player" describe a document, not a peer.
- **Not a mesh.** A peer that arrives over a second path is a loop, and the second path is ignored.
  A room is a tree, so every peer is reached by exactly one link, and a frame's direction follows
  from which side its document's creator is on.

## Link messages

Each frame is a `u8` type and then its fields, encoded as the stream's
([Messages](RC_STREAM.md#messages)). The room's types are `0xC1` and up. They don't collide with
the stream's (below `0x46`) or a recording's (`0x81`–`0x86`), and an unknown type is ignored.

| Type | Message | Fields | Meaning |
|---|---|---|---|
| `0xC1` | `Join` | `version`, `u64 peer`, meta | `peer` is in the room, reached through this link. A node sends its own first on a new link, then one for each peer it reaches through its other links. |
| `0xC2` | `Leave` | `u64 peer`, `reason` | `peer` left (0) or its link dropped (1, lost). Its documents are gone. |
| `0xC3` | `Offer` | `u64 peer`, `document`, meta | `peer` offers a document. Meta is its title and the like. |
| `0xC4` | `Withdraw` | `u64 peer`, `document` | No longer offered: its stream ended, or it was asked for after it did. |
| `0xC5` | `Subscribe` | `u64 peer`, `document`, `flags` | The sender follows the document. `flags & 1`: one-way. The other end starts a stream for it. |
| `0xC6` | `Unsubscribe` | `u64 peer`, `document` | The sender stops following it. |
| `0xC7` | `Frame` | `u64 peer`, `document`, `u64 from`, `bytes message` | One RC stream message of the document. |

Meta is a count, then string key and value pairs.

A `Frame` travels **downstream** away from the document's creator and **upstream** toward it.
A receiver knows which from the link the creator is reached through, so the frame doesn't say.
`from` is the peer whose player sent an upstream `Display` or `Event`, so the creator knows who
tapped. It is 0 when that player is the node at the link's other end.

### Joining late

A new link opens with the node's `Join`, then a `Join` for every peer and an `Offer` for every
document it knows. A peer that joins late learns the whole room from its first frames, and
subscribes to what it wants. The other peers hear its `Join` relayed through the tree.

### Leaving

- **Leaving on purpose.** A peer that leaves sends `Leave`. Its documents end first, with
  `End(gone)`, and are withdrawn.
- **Dropped link.** A node whose link drops sends `Leave(lost)` for every peer it reached through
  that link.
- **Who hears it.** Either way, every other peer hears it, and each player of a gone peer's
  documents gets `End(gone)` from the node nearest it. Each player keeps the last version it had.

## Relaying: every hop is a stream

When a node reaches a document through one link and is asked for it on another, it relays:

1. It subscribes once toward the creator, however many links ask.
2. It plays the document with an `RcStreamReceiver`.
3. It serves each asking link from its own `RcStreamSource` copy of the versions.

The copy continues the creator's stream id, so a player that moves between relays resumes with a
changeset. Each hop is an ordinary RC stream session:

- **Each link is its own session.** Acks, resyncs, back-pressure and keyframes are per link. A slow
  client of a hub gets fewer, larger changesets without holding up the others, or the creator.
- **Ends cross the hop.** The creator's `End` and `Start` pass through: a finished document ends
  done everywhere with its final version, and a restarted creator restarts every player.
- **Some upstream stops at the hop.** `Hello`, `Ack` and `Resync` end at each hop. `Display` and
  `Event` travel on to the creator, with `from` set to who sent them.

The cost is a hub that re-derives changesets from whole versions rather than forwarding the
creator's bytes. The changesets are derived once per pair of versions and cached, so this is per
version, not per client.

### Displays

A document is rendered for one display, but a room may show it on several. The creator hears every
player's `Display`, tagged with who sent it, and chooses what to render for:

- one display;
- the largest;
- one document per display class, as the simulator's per-display sources do.

The room doesn't choose for it.

## Kotlin

`RcRoomNode` (in `rc-player-edit-stream`) is one peer. It is transport-free, like
`RcStreamSource`: a link takes the frames that arrived (`Link.receive`), gives the frames to send
(`Link.take`), and is closed when its connection drops (`Link.close`).

```kotlin
val node = RcRoomNode(meta = mapOf("name" to "Ana"))
val link = node.link()              // one per connection; a hub has many
val board = node.offer(mapOf("title" to "Board"))
board.publish(bytes)                // each new version
val theirs = node.subscribe(key)    // another peer's document
theirs.event(RcStreamEvent.HostAction(id))
for (event in node.takeEvents()) …  // Joined, Left, Offered, Withdrawn, Version, Ended,
                                    // PlayerEvent and PlayerDisplay (with who)
```

Use one node per peer, driven from one thread. A hub is a node with a link per client and,
usually, no documents of its own.

`RcRoomRecorder` records a room as one peer sees it, from the node's events, into a
[`.rcrec`](RC_STREAM_RECORDING.md#the-file):

- `Peer` records for who joined and left;
- a track for each document the node plays, with its creator's `peer` in the track meta;
- input attributed to the peer that did it.

## Transports

A room link needs what a stream needs: an ordered, reliable channel that keeps message boundaries,
such as a WebSocket, a gRPC stream or a binder pipe. Each frame is one binary message. A host with
its own socket carries room frames in its framing, as it does stream messages
([Multiplexed sockets](RC_STREAM.md#multiplexed-sockets)).

## Next

- **A hub server.** A Ktor route that is a room: every WebSocket that connects is a link of a hub
  node.
- **The simulator.** A session as a room:
  - each device's screen is a document the service offers;
  - each viewer is a peer, and two viewers of one session see each other's taps, with who made
    them;
  - a recorder is one more peer.
- **Forwarding without re-deriving.** A relay could forward the creator's changeset bytes to a link
  that holds the changeset's `from`, and derive only for the others.
- **Browsers.** `rc-player-edit-stream-js` exports a node, so a page joins a room as a peer.
