# RC streams: live documents between a creator and its players

**Status:** design. It builds on [RC_EDIT_STREAM.md](RC_EDIT_STREAM.md): the edit list's encoding,
replay and derivation are implemented in Kotlin, and the browser has a Wasm build of the replay.
This document adds the parts that make it a supported feature:

- a **session protocol** around the edit lists, with resync and an upstream channel;
- a **creation API** that returns a stream of these messages;
- **player support** that applies an update inside a live composition, touching only what changed.

The order is the Compose Multiplatform (CMP) player and CMP creation first, then the Swift player
and Swift creation.

It replaces the Android simulator's `docs/design/SIMULATOR_RC_STREAMING.md`. That design proposed a
grouped envelope, because it judged diffing whole documents unworkable when RC renumbers ids. The
edit stream solved the renumbering, so the simulator becomes one creator among others (see
[The simulator](#the-simulator)).

## Why

A creator that redraws a UI as Remote Compose today sends a whole document per change. Two examples
are a server-driven screen and the simulator mirroring a device. The player then decodes it, throws
away everything it built for the last one, and composes again. Between two versions little usually
changes: a clock's text, a switch, a scroll step, a row.

Edit lists already make the bytes on the wire about the size of the change (18–300 bytes against
6.5 KB documents). Three things are still missing:

1. **A session.** Today a receiver that misses an edit list is simply out of step. There is no way
   to say so, and nothing names the document an edit list starts from.
2. **A creation API.** Each creator has to wire `RcEditEncoder` to its own capture loop.
3. **Players that update in place.** `RcLiveDocument` reuses decoded operations, images and fonts,
   but the CMP player still rebuilds its state and recomposes everything for each version. The
   Swift player has no replay at all.

## Goals and non-goals

Goals:

- **The document stays a document.** Every version a player holds is an ordinary `.rc` document,
  byte for byte the one the creator wrote. The format does not change.
- **Small changes cost little.** A change costs about its size on the wire and in the player. A
  player recomposes, lays out and draws only what changed, and switches atomically from one
  version to the next.
- **Recovery is always possible.** A player that loses its document, reconnects, restarts or
  receives something it cannot apply gets back in step in one exchange.
- **The transport is not ours.** The protocol works over any ordered, reliable message channel: a
  WebSocket, a gRPC stream, an in-process `Flow`. It also works, with keyframes, over one-way
  channels: server-sent events, broadcast, files.
- **The same bytes everywhere.** Kotlin, Swift and the browser share one encoding. Each port is
  held to fixtures written by the Kotlin implementation.

Non-goals:

- Changing the `.rc` format or AndroidX's writer.
- Synchronising the player's own runtime state back into the document (see
  [What a version is](#what-a-version-is)).
- Several creators feeding one player, and merging concurrent edits. A stream has one creator; a
  creator may have many players.
- Security. The transport authenticates. The protocol only bounds what it allocates, as replay
  already does (`RcWireLimits`).

## What a version is

A **version** is a document's bytes. Its identity is a 64-bit content hash of those bytes
(`RcWireIndex.contentHash64`, the FNV-1a/Murmur hash edit lists already use, without the fold to 32
bits).

- **Same bytes:** replay is byte-exact and decoding is deterministic. Two players holding the same
  hash hold the same structure and the same initial values, on any platform.
- **What a version does not cover:** the player's runtime state. That is animation clocks, scroll
  positions, text typed into a field, host-set named values, and variables changed by actions. Two
  players on the same version may show different state, which is correct.

So ownership is split:

| Owned by | What | How it changes |
|---|---|---|
| The creator | The document: structure and initial values | A new version |
| The player | Runtime state | Input, time, host writes |

When a new version arrives, the player keeps its runtime state for everything that still exists.
It applies a new initial value only where the creator changed it. A creator that needs a player's
state, for example a field's text, gets it as an upstream event and renders a version that
includes it.

**How a match is confirmed:**

1. **Before applying.** An edit message names the version it starts from (`from`). The player
   compares it with what it holds, and refuses before doing any work.
2. **After applying.** Replay checks the bytes it produced against `to`.
3. **Across implementations.** Each port replays the Kotlin implementation's fixtures and must
   produce identical bytes and the same decoded document.

No hash of runtime state is part of the protocol. A test build may send one in its acks to check
that state was carried.

## The session protocol

### Messages

Every message is one binary frame: a `u8` type, then its fields. Integers are unsigned LEB128
varints unless marked otherwise; `u64` is big-endian; `bytes` is a varint length and then that many
bytes. Unknown types are ignored, so either side can add messages; `version` changes only for a
change a peer cannot ignore.

Creator to player (**downstream**):

| Type | Message | Fields | Meaning |
|---|---|---|---|
| `0x01` | `Start` | `version`, `u64 stream`, `flags` | A new stream. `stream` is random per creator stream, so a restarted creator is a new stream. `flags & 1`: one-way (no upstream will be read). |
| `0x02` | `Document` | `seq`, `u64 to`, `bytes document` | A whole version. Always valid whatever the player holds. |
| `0x03` | `Edits` | `seq`, `u64 from`, `u64 to`, `bytes edits` | The version `to`, as an edit list (RC_EDIT_STREAM's `EDITS` form) against `from`. |
| `0x04` | `End` | `reason` | The creator stops. 0: done, 1: error, 2: replaced. |

Player to creator (**upstream**):

| Type | Message | Fields | Meaning |
|---|---|---|---|
| `0x41` | `Hello` | `version`, `features`, `u64 stream`, `u64 held` | Sent first. `held` is the version the player still has from `stream`, or 0. `features` is below. |
| `0x42` | `Display` | `width`, `height` (px), `f32 density`, `f32 fontScale`, `flags`, `locale` | What the creator should render for. Sent after `Hello` and whenever it changes. `flags & 1`: dark. |
| `0x43` | `Ack` | `seq`, `u64 version` | The player now shows `version`. |
| `0x44` | `Resync` | `u64 held`, `reason` | The player cannot continue from what it was sent. `held` is what it has now, or 0. Reasons: 1 unknown `from`, 2 replay failed, 3 gap in `seq`, 4 document rejected, 5 lost state. |
| `0x45` | `Event` | `kind`, fields | A player event for the creator: `HostAction(id)`, `HostActionMetadata(id, text)`, `HostNamedAction(name, value)` (the CMP runtime's `RcPlayerEvent`s). |

`features` is a bit set of what the player can apply:

- bit 0, `REMAP`: `COPY_REMAPPED` and remapped `PATCH`. A player without it receives renumbered
  operations as plain patches or inserts. This is how the browser and Swift players start before
  their id tables exist (see [Swift](#swift)).
- bit 1, `CHANGESET`: `Edits` whose list is a changeset ([RC_CHANGESETS.md](RC_CHANGESETS.md)), a
  cursor over the document's keyed group tree that names the groups it changed. A creator sends
  them only when its developer chose them (`RcStreamOptions.encoding = CHANGESETS`), and byte
  edits to a player without this bit.

That is all the negotiation there is. The creator never offers a choice of starting version and the player
never keeps a history: a player holds one version, so there is one candidate.

### The creator's end

The creator keeps the last few versions it sent, about 4, indexed and keyed by hash. For each player
it keeps:

- `sent`: the last version it sent;
- `acked`: the last version the player acknowledged;
- the count of messages in flight.

Its rules:

- **A new version.** Send `Edits(from = sent)`, or `Document` when the edits would be larger.
  `RcEditEncoder` already falls back that way.
- **Back-pressure.** With more than `maxInFlight` unacknowledged messages (default 2), stop sending
  and keep only the newest version. When an ack arrives, send edits from `sent` to the newest
  version. Edits can be derived between any two versions, so a slow player skips the versions in
  between at no extra cost.
- **`Hello` or `Resync`.** If `held` is in the ring, send `Edits(from = held)`; otherwise send
  `Document`. A new connection is a `Hello`, so reconnects, page reloads and evicted players all
  take this path.
- **`Display`.** The version depends on the display, so render again for the new one and send it
  like any other new version.
- **Fan-out.** Players on the same version need the same edits. Cache derived edit lists by
  `(from, to, remap)`: a player that did not advertise `FEATURE_REMAP` gets a list that moves no
  ids, never one derived for a player that did.
- **One-way.** With no upstream, send a `Document` keyframe every `keyframeEvery` versions
  (default 30). Also send one once the edit bytes since the last keyframe exceed the document's
  size. A late or broken player waits for the next keyframe.

### The player's end

The player keeps `stream`, `held` (the version it shows) and the last `seq` it applied. Its rules:

- **`Start`.** A different `stream` means the old version is from another creator: `held` becomes
  0, and the player sends `Hello(stream, held = 0)`.
- **`Document`.** Always apply it.
- **`Edits`.** Apply only if `seq` is above the last applied and `from == held`. A gap in `seq` is
  not a miss: `from` names the base, so the creator's recovery answer (`Edits(from = held)`, with
  a later `seq`) applies as any other. Otherwise drop it and send `Resync`, once per miss: the
  edits already in flight behind the miss are dropped without asking again. Replay throws on a bad
  list or a hash mismatch; then keep the version it has and send `Resync(held, 2)`.
- **A version that does not decode.** A `Document`, or the result of `Edits`, that is not a whole
  document (no header, an operation that does not decode) is refused like a bad hash: keep the
  version held and send `Resync(held, 4)` or `Resync(held, 2)`. It is decoded before it is
  accepted, and the player keeps what was decoded, so this costs nothing extra.
- **Duplicates.** Ignore anything with a `seq` at or below the last applied, so a retransmission
  after a reconnect is harmless.
- **`Ack`.** Send one after each version is on screen, not merely decoded. Acks are then the
  back-pressure the creator needs.

Every conflict has one answer: the player says what it has, and the creator sends edits from that or
a whole document.

| What happened | What the player sees | Recovery |
|---|---|---|
| The player lost its document (evicted, restarted) | — | `Hello(held = 0)` → `Document` |
| The connection dropped and came back | `Start` again, same `stream` | `Hello(held)` → `Edits` from `held` if the creator still has it, else `Document` |
| The creator restarted | `Start` with a new `stream` | `Hello(held = 0)` → `Document` |
| A message was lost or reordered | A `seq` gap, or `from ≠ held` | `Resync(held)` → `Edits` or `Document` |
| Edits failed to apply | Replay throws | `Resync(held, 2)` → `Document` (the creator sends a whole document for reason 2) |
| A slow player | — | The creator coalesces: one edit list from `acked` to the newest |
| A one-way channel with a broken player | — | The next keyframe |

### Should it be bidirectional?

**Yes, with a small upstream channel. Any transport that can carry one should.** Upstream does
three jobs, and two of them can't be done without it:

1. **Recovery.** Without `Hello` and `Resync`, recovery waits for a keyframe, and every player pays
   for keyframes it does not need.
2. **Display.** What the creator renders depends on the player's size, density, font scale and
   theme. Without `Display`, the creator has to guess.
3. **Events.** Forwarding a player's host actions lets the creator own the UI's state and render a
   new version in response. This makes a remote UI interactive, not just live.

It must also work one way, because some channels are one way. That is what `Start`'s one-way flag
and keyframes are for. Upstream stays deliberately small: it never carries document content, and
the creator never waits on it for correctness. Only back-pressure waits on acks.

## Kotlin

### Modules

| Module | Adds |
|---|---|
| `rc-player-edit-stream` | Derivation moves here from `rc-player-edit` (`editsTo`, `RcEditEncoder`). It needs only this module, and creators must not pull in `rc-player-edit`'s runtime and decompilers. `rc-player-edit` keeps type aliases so its callers still compile. New: `RcStreamMessage` and its codec, `RcStreamSender` (the creator's end, per player, plus the ring and the fan-out cache), `RcStreamReceiver` (the player's end). No coroutines: plain state machines returning the messages to send, so they port line for line. |
| `rc-player-compose` | `RcLiveDocument` takes stream messages. New: `RcStreamPlayer`, and in-place updates (below). |
| `rc-creation-bridge` | `rcDocumentStream`: the creation API. The vendored creation fork takes no additions (`third_party/remote-creation-compose/PROVENANCE.md`); the bridge is where rc-players' creation code goes. |

### Creation: a stream of messages

```kotlin
@ExperimentalRcCreationApi
public fun rcDocumentStream(
  display: RemoteCreationDisplayInfo,
  upstream: Flow<RcStreamMessage.Upstream> = emptyFlow(),
  options: RcStreamOptions = RcStreamOptions(),
  content: @Composable @RemoteComposable () -> Unit,
): Flow<RcStreamMessage.Downstream>
```

- **Cold.** Collecting it starts a `RemoteDocumentSession` on its own recomposer and
  single-threaded dispatcher, following `RcEmbeddedPlayer`'s run rules (RC_CREATION_BRIDGE.md). It
  emits `Start` and the first `Document`. After that, each applied change renders a version, and
  the sender turns it into `Edits` or `Document`.
- **Upstream is a parameter.** `Hello` and `Resync` go to the sender. A `Display` change re-renders
  for the new display. `Event`s reach the content through `LocalRcStreamEvents`, a `Flow` the
  content collects, or `onPlayerEvent` in `RcStreamOptions`. Upstream is how a click in the player
  changes state in the creator's composition.
- **Conflated.** Versions are rendered on demand. While the sender is blocked on back-pressure,
  changes only mark the session dirty, and the next render covers all of them.
- **One player per collection.** A server with many players shares one `RcStreamSource` (the
  session, the ring and the edits cache) and opens one `RcStreamSender` per player:
  `source.connect(upstream): Flow<Downstream>`. `rcDocumentStream` is that with a single player.

A creator without Compose (the simulator's transcoder, a server writing with `RemoteComposeWriter`)
uses `RcStreamSource(documents: Flow<ByteArray>)` directly.

### Keyed component ids

A producer has to structure its documents so that a change stays local. Two things matter:

- **Data ids.** The edit list's remap handles these, whatever moves.
- **Component ids.** The creation fork numbers components from a counter. So without help,
  removing a list's third item gives every later component a new id. Every one of their operations
  is then patched, and no player can tell which component is which.

`rcDocumentStream` turns on `LocalKeyedComponentIds` (a local patch in the fork, off by default).
With it, a component's id comes from its composition key (`currentCompositeKeyHashCode`), hashed
into its own range between the counter's ids and explicit ones. Siblings that share a key, such as
a loop without `key`, take the next free ids in order.

So a list keyed by item, `key(item.id)`, gives each item the same id in every version. Removing the
third of five is a `SKIP` of its operations, with every other component copied. In
`RcDocumentStreamTest` it inserts and patches nothing, against patches for positional ids. A
player can also key its own per-component state on the id.

No new document operations are needed. The ids are ordinary component ids, so every player reads
the document as before.

### Player: applying updates inside a live composition

```kotlin
@Composable
@ExperimentalRcPlayerApi
public fun RcStreamPlayer(
  downstream: Flow<RcStreamMessage.Downstream>,
  onUpstream: (RcStreamMessage.Upstream) -> Unit,
  modifier: Modifier = Modifier,
  /* the RcComposePlayer parameters */
)
```

It sends `Hello` and `Display` (from its constraints and density), replays off the main thread,
commits each version atomically, acks it once it is drawn, and forwards `onEvent`'s host actions as
`Event`s.

**What the CMP player does today.** `RcComposePlayer.kt` keys almost everything on the document:
about 30 `remember(document)` / `remember(state)` calls, and children keyed by
`child.componentId`, which is an RC id. Each version builds a new `RcPlayerState` and recomposes
the whole player. Ids move whenever something earlier in the document changes, so a renumbered
child also gets a new key, and Compose recreates it. Runtime state (scroll, animation, typed text)
is lost on every version.

**What it does instead**, in four steps, each landing with a test that counts recompositions:

1. **One state per stream, rebased per version.** `RcPlayerState` lives as long as the stream.
   `state.rebase(next, remap, changed)` does three things:
   - re-keys runtime values through the edit list's id remap;
   - writes initial values only for the operations the version changed;
   - keeps everything else.

   The other `remember(document)` holders (sound dispatcher, value versions, frame clock) move to
   the stream's lifetime. The commit is one `Snapshot.withMutableSnapshot { … }` covering the new
   prepared document, the rebase and the value writes. A frame therefore sees the old version or
   the new one, never a mix. This step alone stops runtime state being lost.

   **Landed, first half.** The state is still built per version, but it takes over what the
   previous one's actions changed: `RcPlayerState.carryFrom(previous, remap::map)`. A value an
   action set (`ValueIntegerChange`, `ValueFloatChange`, `ValueStringChange` and their expression
   forms) carries to its remapped id while its declaration is unchanged: the same constant, or
   still an expression. A version that changed the declaration means the new value. Only document
   ids carry, the range an edit list renumbers (42 up to the NaN-boxed operators at `0x300000`,
   less the system variables); a system variable or operator word is never the document's to keep.
   The receiver says how each version continues the last (`Update.remap`): the edits' remap,
   identity for a resent document, and null for a stream's first version or one after `forget()`,
   which start afresh. `RcLiveDocument.replace` starts afresh too.

   **Landed, second half, without one state.** Rather than one state that lives for the stream,
   each version's state takes over the rest of what moves at runtime:
   - the clock (load time, frame time, last animation time), so `ANIMATION_TIME` and its kin run
     on through an edit instead of restarting at 0;
   - an animated float expression's tween or spring, when the expression is the previous one with
     its id remapped: it continues from where it was, not from its initial value;
   - a touch expression's position, when the expression is unchanged.

   The Compose-side clock holders are keyed on `RcPreparedDocument.lineage`, which a version that
   continues the last inherits, so the frame loop is not restarted either. Not checked yet:
   scroll positions and typed text, which live in the Compose holders below the root; with the
   stable keys of step 2 their nodes survive, but no test covers them.
2. **Keys that survive renumbering.** Each component gets a stable key:
   - a component id copied through the remap keeps the previous version's key;
   - a new id gets a new key.

   `key(child.componentId)` becomes `key(child.stableKey)`. An inserted row then moves the rows
   below it instead of recreating them.

   **Landed.** `RcPreparedDocument.inheritKeys(previous, remap)` takes the previous version's key
   for each component the remap moved here. A new component keeps its id as its key unless a moved
   one already holds that key, and then takes a fresh one above 2³² from the stream's lineage. Rows,
   columns, boxes, flows, state layouts and fit boxes compose each child under
   `key(stableKey(componentId))` (`LocalRcStableKeys`); before, rows and columns were positional.
3. **Values apart from structure.** A version whose changes are all patches of data operations
   (a text, a float, a colour) does not rebuild the layout tree. It writes the new values into the
   per-id snapshot state (`RcValueVersions` already holds some), so only the readers are
   invalidated. A value read only in drawing redraws, with no recomposition or layout.

   **Landed.** A version qualifies when it has the same operation count, the identity remap, and
   every operation that differs is a value declaration (float, integer, colour, text, boolean,
   long) with the same id and kind, in the document range, not a system variable and not a named
   variable (a host may have set those). `RcLiveDocument` then keeps the prepared document it shows
   and adds the declarations to `values`. The player hands the changed ones to
   `RcPlayerState.redeclare` in composition, before the frame publishes its value versions, so only
   their readers are invalidated (a canvas document redraws). A value an action had overridden takes
   the new declaration. Measured: a version that changes one text of five recomposes no layout
   node, where a reload composes all eight.

   The creator has to write values as declarations for this to apply. A text is one already. A
   colour or number is written as a literal into the operation that reads it (a `background`'s
   colour, a `width`'s value), so a change of it is a change of structure. `DeclaredRemoteColor`,
   `DeclaredRemoteFloat` and `DeclaredRemoteInt` (the creation fork) declare it under an id of its
   own instead, read by reference. Measured end to end, `rcDocumentStream` into `RcStreamPlayer`
   (`RcStreamRecompositionTest`): a state change of a swatch's colour and width above five labels
   recomposes no layout node when they are declared. Written as literals, they recomposed nine
   before step 4, and recompose three with it: the swatch and what encloses it, never a label.
4. **Shared subtrees.** The tree for the next version reuses a node instance from the previous one
   when every operation under it was reused and none of its ids moved. Nodes are `@Immutable`, so
   Compose skips them. Only the path to a change recomposes, and a parent only when its own list
   of children changed.

   **Landed.** Two parts:

   - **One state across versions.** A version with the identity remap that changed only layout
     and plain value declarations (constants, colours, texts added, changed or removed) gets the
     state base of the version before it: `RcPlayerStateSeed.continuesInPlace` holds when the
     header, the system ids claimed and every operation the state indexes (expressions, touch
     expressions, component values, images, paths, lists, named variables, sound, particles,
     computed texts, themes) are unchanged, and the plain values differ only at the document's own
     ids. The player keeps its `RcPlayerState`, and what it built over it (images, offscreen
     targets, visibility functions), across a run of versions with one base, and takes each in
     place with `RcPlayerState.absorb`, which applies the value differences as `redeclare` does
     and forgets values no longer declared. What a component reads of the version through a
     composition local (its stable key, whether it is plain) goes through one `RcVersionView`, so
     a new version does not provide new values.
   - **Reused nodes.** `RcPreparedDocument` builds the next tree from the previous one
     (`rcReuseLayout`): bottom up, each node rebuilt with its reused children, then replaced by the
     previous version's node of the same component id when the two are equal. Comparing a parent
     then compares its children by identity, so the walk costs one comparison per node.

   Measured end to end (`RcStreamRecompositionTest.aStructuralChangeRecomposesOnlyWhatItChanged`,
   eight keyed rows): inserting a row recomposes 4 layout nodes and widening one recomposes 3, the
   row and what encloses it, never another row; both were 20 before. The numbers are the same
   for byte edits and changesets: reuse compares nodes, so it needs neither the changeset's list
   of changed groups nor any help from the encoding.

The tests are:

- **Recomposition:** a clock edit recomposes only its text node; an inserted row composes only that
  row, and the rows after it move without recomposing.
- **Pixels:** a live player draws the same pixels as a fresh player given the same version.
- **Runtime state:** scroll, a running animation and typed text survive an edit that does not
  touch them.

Pure canvas documents (the simulator's) are one draw lambda, so steps 1–4 mostly help layout
documents. For canvas, the later step is a `graphicsLayer` per top-level group, so unchanged groups
replay their recorded drawing. Rasterising dominates a canvas frame (about 70%, RC_EDIT_STREAM.md),
so the gain is limited.

## Swift

The Swift side has no replay or id table today.

- **What exists.** The native core finds each operation's byte span through its validating decode
  (`NativeSwiftDocumentSession.operationSpans`, `@_spi(Conformance)`).
- **What does not.** Nothing knows which fields are ids. Kotlin finds them through hand-written
  reader hooks (`RcWireScan.kt`).
- **What the schema offers.** `operations.json` marks most id fields (`idDef`/`idRef` with an
  `idKind`, `float_or_id`, `int_id`). It does not mark ids packed beside other bits, such as a
  path's winding bits or a paint word.

So Swift comes in two phases, and `features` lets each phase interoperate.

**Phase 1: replay without remapping.**

- A new `RcStream` target, pure Swift, built and tested on Linux like `RcNativePlayerCore`. It
  holds:
  - the message codec;
  - a wire index of spans, from the native core's decoder (made a supported entry point rather
    than SPI);
  - replay of `COPY`, `SKIP`, `INSERT` and unremapped `PATCH`;
  - the receiver.
- The player sends `features = 0`, so the creator never sends it remapped copies.
- **Native player.** `RemoteComposeNativePlayerView.apply(_ message:)` and a SwiftUI
  `RemoteComposeStreamPlayer`. A new version first reopens the session with the next bytes,
  carrying named values (today a new document drops them). Then it gets the CMP player's in-place
  steps: one session per stream, rebased per version.
- **Kotlin-backed player.** The XCFramework player (`RcComposePlayer` through
  `RcComposePlayerSwiftUI`) gets the Kotlin receiver and `REMAP` for free.

**Phase 2: the id table.**

- A new rc-codegen Swift output generates per-opcode id-field locations from the schema. Packed ids
  are added by hand where the schema has no annotation.
- Kotlin writes fixtures from the corpus: for each document, every operation's span and id fields,
  from `RcDocumentCodec.scan`. The Swift table must reproduce them exactly. Only then does the
  Swift player send `REMAP`.
- A table that disagrees with Kotlin would make remapped replay produce the wrong bytes. That
  fails the `to` check and costs a resync, so a wrong table is slow but never wrong on screen.

**Swift creation.**

- `RemoteDocument` encodes once, with ids allocated in order. Streaming adds
  `RemoteDocumentStream`, an `AsyncStream` of downstream messages.
- It re-evaluates its content inside `withObservationTracking`; Observation is available on Linux.
  It re-renders whenever tracked state changes or a `Display` arrives, and takes upstream messages
  through an `AsyncSequence`.
- Swift derivation is a port of the Kotlin one.
  - In phase 1, without id fields, a shape is a hash of an operation's whole bytes. A renumbering
    then costs bytes, but every result is still exact.
  - In phase 2 shapes blank ids, as in Kotlin, and the sender may remap for players that advertise
    `REMAP`.

## Conformance

`rc-player-edit:jvmTest` writes fixtures to a shared directory, the way `RcEditStreamBrowserFixturesTest`
does for the Wasm replay:

- each scenario's versions, edit lists and expected bytes, with and without remapping;
- session transcripts: downstream and upstream messages for each row of the conflict table, with
  each version the player must end up holding;
- per document of the corpus: spans and id fields (Swift phase 2).

The Kotlin, Swift and Wasm implementations each replay all of them. The committed copy lives under
`Tests/RcNativePlayerTestDocuments/stream/`, so the Linux Swift job needs no Gradle. A Kotlin test
fails when the committed copy is stale, as `:rc-codegen:checkSwiftSources` does for generated code.

## The simulator

The Android simulator was the first creator and is the first user. Its frames are canvas documents
written by `DisplayListRc` from each device frame's display list. Its plan becomes:

- **Service.** The service keeps an `RcStreamSource` per device screen and opens one
  `RcStreamSender` per viewer socket. Messages travel as the session socket's binary frames
  (`u16` meta length, JSON meta `{"type":"rc","device":…}`, then the message). The socket's
  existing `frameAck` becomes `Ack`.
- **Page.** It replays with `rc-player-edit-stream-js` and loads each version into the TypeScript
  player.
- **Fallback.** A page without the socket keeps fetching `GET …/displayList.rc`.
- **Captures.** `displayList.rc?whole=true` stays a single, self-contained document.

What the old design proposed and this one does not need:

- window and view groups (`group`/`end` ops in displaylist/1);
- per-group RC bytes in the transcoder;
- `put`/`drop`/`values` records;
- a player splice API.

The edit list finds the changed operations by itself, renumbering included.

Two observations from the old design still apply:

- **Recording.** The device still records its whole display every frame (5–36 ms). Streaming saves
  bytes, transcoding and player work, not recording.
- **Images.** These stay URLs by content hash. A changed bitmap is a new URL inside a patched
  `BitmapData` operation. The CMP player already keeps loaded URL images by URL across versions,
  and the TypeScript player still reloads them (an open item there).

## Order of work

1. This document; the simulator's copy is removed.
2. Kotlin, in `rc-player-edit-stream`:
   - derivation moved here;
   - `contentHash64`;
   - the message codec, sender, source and receiver;
   - session transcript fixtures.
3. The CMP player:
   - `RcStreamPlayer` on `RcLiveDocument`;
   - then the four in-place steps, each with its recomposition test.
4. CMP creation: `rcDocumentStream` and `RcStreamSource` in `rc-creation-bridge`.
5. Swift phase 1: the `RcStream` target, the native player's stream view, `RemoteDocumentStream`.
6. Swift phase 2: the generated id table and `REMAP`.
7. The browser: the Wasm module grows the receiver, and the simulator switches to the stream.

## Risks

- **A 64-bit hash.** An accidental collision is not a practical concern. A malicious creator can
  send any document anyway, so collisions add nothing for an attacker.
- **The creator's ring.** It costs a few documents of memory per stream, not per player. Players
  whose version fell out of the ring get a whole document.
- **Rebasing state is the hard part of the CMP work.** Every holder keyed on the document has to
  take a position: carried, re-keyed or reset. The recomposition and runtime-state tests are what
  keep that honest.
- **Swift phase 1 without remapping** sends more bytes after an insertion, about the size of the
  renumbered operations' changes. It is still far less than a whole document in the measured
  scenarios, and it is exact.
