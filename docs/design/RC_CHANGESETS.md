# RC changesets: a document's next version as Compose-style edits

**Status:** the stream's one encoding (`rc-player-edit-stream`), played by the CMP player on
Android, the JVM and Wasm (`RcStreamPlayer`, `RcLiveDocument`) and by a browser page through the
Wasm receiver (`rc-player-edit-stream-js`). Derived from two documents today; captured from the
recomposition and ported to Swift next (below). The session protocol that carries changesets is
[RC_STREAM.md](RC_STREAM.md).

The `.rc` format does not change: every version a changeset makes is an ordinary document, byte for
byte the one the creator wrote.

## Why Compose's model

Compose does not diff its output. Its slot table holds a composition as nested groups in a gap
buffer, each group keyed by its composition key, and a recomposition is a change list: cursor
operations (enter a group, leave it, skip, insert, remove, move, update a node) that a `SlotWriter`
applies in place. The applier learns exactly which nodes changed.

A changeset is that change list for a document. The document is a tree of groups, as the slot
table is, and a changeset edits it in place with the same cursor operations. A player that applies
one knows which groups changed without comparing anything, and holds the version as a slot table
that the next changeset edits again.

It replaced the byte edits of rc-players 4.7.0 (`RcEdits`, `editsTo`, `RcEditEncoder`): a flat
diff of operations by shape (Myers), with copies, patches and inserts. Both were measured side by
side (below). The byte edits were smaller on unkeyed canvases and the changesets on keyed lists,
but only the changesets say what changed, and only they can be emitted by a recomposition directly,
without diffing two documents at all. Every player has to implement the encoding, so there is one.

## The model

- **Groups.** An operation in `RcOpcodes.CONTAINER_STARTS` (or a wire `MacroDefine` with an empty
  body) opens a group that runs to its matching `CONTAINER_END`. The top level of the document is
  the root's children. Everything else is a leaf. A layout document is a deep tree; a canvas
  document is one flat group of draws.
- **Keys are composition keys.** A group's children are matched by key, as Compose matches a
  group's children by composition key:
  - a layout component by its component id, which a keyed creator takes from the composition key
    (`LocalKeyedComponentIds`);
  - a declaration by the id it declares, which a keyed creator takes from the composition key of
    the component that writes it (`dataIdScope`);
  - anything else by its call site, which for an operation is what wrote it: its opcode. As in
    Compose, children with no key of their own match by position among their kind, and a changed
    one is updated in place.

  Ids are read through the remap (below), so a renumbering does not change a key.
- **`RcSlotTable`.** The document in parallel gap buffers: each operation's byte range, its item
  size (a group's head counts its children and its `CONTAINER_END`), its key, and where it sat in
  the last index the table made. Operation bytes live in an append-only arena. An edit moves the
  gap to the cursor, so a run of nearby edits costs what it changes.
- **Ids move by a remap.** Remote Compose allocates ids in the order a writer declares things, so
  one declaration early in a document renumbers every id after it. A changeset carries an
  `RcIdRemap`, a step function (`≥ 61: +5`) applied to the whole previous document first: an
  inserted row is one step, not a change to every operation naming a later id. A player that
  cannot rewrite id fields says so (`Hello.features` without `REMAP`) and gets changesets that move
  no ids: a renumbered operation is rewritten instead.

### The encoding

```
changeset := 2 varint(previous operation count) u32(next contentHash) varint(next length)
             varint(steps) { varint(start - previous start) zigzag(delta) }
             { varint(n << 3 | op) operands }
  SKIP n       leave the next n items (an operation, or a whole group) as they are
  DOWN         enter the group at the cursor: the cursor moves to its first child
  UP           leave the current group: the rest of its children are kept
  REMOVE n     drop the next n items
  MOVE n       varint(count): bring the count items n items ahead to the cursor
  INSERT n     n literal bytes, whole items, before the cursor
  UPDATE n     n literal bytes, one operation, in place of the operation at the cursor (a group's
               head keeps its children); the cursor does not move
  PATCH n      UPDATE with the operation at the cursor's own bytes: varint(prefix) varint(suffix)
               of them kept around n literal bytes
```

The first byte, 2, is the format's tag. A changeset names the document it makes by its length and
32-bit content hash, so one applied to any other previous document fails rather than making a
different one. Every count read off the packet is bounded before it sizes anything
(`RcWireLimits`).

### Finding ids without decoding twice

The protocol's reader routes every id it reads through `readId`, `readDeclaredId`, `readFloatWord`
(NaN-boxed), `readRemappedLong` and `resolveId` (ids packed beside other bits: a path's winding, a
paint word, a colour expression's alpha), because macro expansion has to move them.
`RcDocumentCodec.scan` asks the same calls where the word is and how the id sits in it (`FULL`,
`LOW22`, `LOW24`, `HIGH16`, `LOW31`, `LOW16`). One decode then yields, per operation, its span and
its id fields: an `RcWireIndex`. Moving ids is a byte patch at those offsets, with no decode or
encode, and an operation's shape (its bytes with ids zeroed) survives a renumbering.

## Two ways to make one

Either way, what a player receives is the same: one whole document to start, then usually a
changeset per version. The creator sends a whole document instead when the changeset would be larger
than it (a screen change), and after a resync or a one-way keyframe, so a player accepts either at
any point. Applying the changesets in order reproduces every version byte for byte: each
names the version it makes by hash, and the player checks it (`replay.test.mjs` and the session
tests replay every scenario that way). The two ways differ in how the creator makes the changeset.

### Captured from the recomposition (next)

The surgical path, and the one a Compose creator should take. A recomposition already knows what
changed: the applier is told every node inserted, removed and moved, and every node updated. When
each layout node writes one group, keyed by its composition key, those calls are the changeset:
skip the groups the recomposition did not touch, enter the ones it did, update, insert, remove and
move children as the applier was told. Only the changed nodes are written again, nothing is
diffed, and the changeset is exactly the recomposition.

What it needs from the creation fork:

- a writer that can write one node's subtree on its own, with the ids it had. Keyed component ids
  and keyed data ids already make those ids depend only on the composition key;
- the session to keep, per node, where its operations sit, and to turn the applier's calls into
  cursor operations in document order;
- declarations a node writes outside its own group (a text, a declared colour, hoisted to the top
  level) updated by id, as keyed declarations already are.

It falls back to deriving (below) whenever it cannot capture: the first version, a new display, a
node that writes outside what it can address.

How far it has come, a step at a time (each a PR on #1088):

1. **Which components changed** (#1109). The session marks a node when it is new, its call site
   recomposes, the applier changes its children, or a state its own render read changes, and
   reports them after each render.
2. **A clean component writes what it wrote** (#1110). Under keyed ids a constant is declared within
   its component, so a component that did not change renders the same bytes wherever it is.
3. **The changeset from what changed** (#1111). The source skips the components the session says
   did not change without comparing them, and derives no remap. The creator still renders every
   version whole to find the bytes of what did change; a changeset is checked against it before it
   is sent.
4. **A clean component copies its bytes** (#1114). A session with `reuseUnchangedComponents`
   records what each keyed node wrote, its bytes and the shared state it read and wrote (id
   counters, dedup caches, named variables, component tokens, the paint last sent). A node whose
   subtree did not change copies its bytes when what it read still holds, so a version costs the
   changed nodes' renders. It still writes a whole document, which the stream then derives against.
   `RemoteDocumentSessionReuseTest` checks the copied document is byte for byte the one rendering
   everything writes.
5. **Next: no whole document.** The session writes the changeset straight from the parts, as
   above: the first version is the only whole document the creator ever writes.

### Derived from two documents (today)

`RcChangeset.derive(previous, next)`, which `RcStreamSource` runs for any creator that hands it
whole documents: `rcDocumentStream` today, the simulator's transcoder, a server writing with
`RemoteComposeWriter`.

1. **The remap.** Operations are aligned by shape (Myers over the shapes, given up past 2,000
   edits), and each document id an aligned operation names maps to the id its partner names in the
   same field (`rcIdRemap`).
2. **Compose's reconciliation**, per group, in the next order (Compose's `Pending`): each next child
   takes the first previous child left with its key, through a key map. The cursor keeps a child
   that is already in place, moves its pair to the cursor otherwise (a run of consecutive pairs as
   one `MOVE n count`, with distances from a Fenwick tree), and inserts a child with no pair. A
   previous child nothing paired with is removed, or rewritten in place into an unpaired next
   child of the same kind, as a recomposition updates a node. A changed group is entered, not
   resent.
3. If the changeset is larger than the next document, the document is sent whole instead.

Every decision compares bytes, so a poor match costs bytes, never correctness: the player checks
the result against the next document's hash.

The keys are what make it good. A document written by a keyed creator carries its composition
keys as ids: component ids and data ids. Derived from such documents, a changeset is what the
recomposition would have emitted. A document with no keys (a canvas of draws) matches by position,
as unkeyed Compose children do: correct, larger, and slower to apply when things move. The answer
there is keys, not a cleverer diff (see the simulator, below).

## Measured

Every changeset below replays to the next document byte for byte, on one table edited in place.

**A keyed list from the creator** (`RcChangesetTrialTest`): five rows, each a box with a title and a
detail text, under `LocalKeyedComponentIds`, with keyed data ids. Bytes per step, beside the byte
edits they replaced:

| step | changeset | byte edits (4.7.0) | groups the changeset reports changed |
|---|---:|---:|---|
| edit one row's detail | 28 | 18 | that row |
| insert a row at the top | 168 | 158 | the column (and the row whose detail changed back) |
| remove a middle row | 19 | 15 | the column |
| move the last row to the top | 20 | 151 | the column |
| reverse the rows | 165 | 304 | the column |

Every step's remap is the identity: no id moved.

**Unkeyed canvases** (`RcChangesetScenarioTest`): 40-frame sequences of a 1080×2400 settings screen
written by `RemoteComposeWriter` the way the simulator's transcoder writes frames
(`RcEditStreamScreens`): a flat canvas of draws, with no keys. "Decoded" counts the operations of
each version that are not the previous version's decoded instances. Replay is the median of the
whole sequence on a JVM, to an index a player can read with its hash checked:

| scenario | documents B | changesets B | byte edits B (4.7.0) | operations | decoded | replay µs |
|---|---:|---:|---:|---:|---:|---:|
| clock | 253,227 | 588 | 705 | 10,023 | 39 | 718 |
| toggle | 252,629 | 12,904 | 1,483 | 9,977 | 949 | 1,740 |
| scroll | 257,431 | 14,608 | 7,524 | 10,193 | 1,851 | 1,556 |
| insert-row | 251,000 | 13,239 | 11,652 | 9,928 | 1,100 | 1,087 |
| typing | 254,013 | 2,213 | 2,309 | 10,061 | 140 | 461 |
| mixed | 259,508 | 8,858 | 3,929 | 10,278 | 788 | 776 |
| unrelated | 171,821 | 179,461 | 170,254 | 7,363 | 5,959 | 4,613 |

What they show:

- **With keys, a changeset is about the size of the change, and says what changed.** Within a few
  bytes of the byte edits for an edit, an insert or a removal; far smaller for a move, which is one
  `MOVE` where a diff resends the row. Each changeset names exactly the groups it touched: editing
  one row changes that row alone.
- **Without keys, matching is positional, as Compose's is.** A canvas is one group of unkeyed draws.
  A switch that changes one paint shifts which paint pairs with which, and every later draw of that
  kind is rewritten in place: toggle is 13 KB over 39 frames, 5% of the documents. Keying unkeyed
  draws by their shape instead (a diff's idea of identity, not Compose's) roughly halved toggle,
  and was dropped: identity is the creator's to give.
- **Decoding costs what changed.** The table's index copies every operation a changeset left alone
  from the last index, decoded instance and all, and decodes only what it inserted or rewrote.
- **Positional data ids were the cost both encodings paid, and keys removed it.** Before data ids
  were keyed, most of a move's bytes were operations whose text ids moved, and every moved row was
  reported changed. A keyed component's data ids now come from its composition key (`dataIdScope`,
  in 0x8000 up to 0x10000).

### Architecturally

| | changesets |
|---|---|
| unit | the document's group tree, as a slot table |
| matching | composition keys (component and data ids), else call site |
| a player learns | the next bytes, and which groups changed, by key |
| needs from the creator | keys, or matching is positional |
| fits | layout documents from a keyed creator; canvases with keyed groups |
| port cost | the slot table and its cursor operations, a few hundred lines |

The list of changed groups turned out to be a fast path rather than the player's main tool. The CMP
player reuses every layout node a version did not change by comparing the next tree with the last,
bottom up, one comparison per node (RC_STREAM.md, step 4): a structural change recomposes the row
and what encloses it, never another row. What held the player back was its state, rebuilt every
version, and keeping one state across versions does not depend on the encoding either.

## Players

| Player | Applies changesets with | Status |
|---|---|---|
| CMP: Android, JVM (desktop), Wasm (browser) | `rc-player-edit-stream` (common Kotlin): `RcStreamPlayer`, `RcLiveDocument.applyChangeset` | done |
| TypeScript player (browser) | `rc-player-edit-stream-js`: the same Kotlin as a Wasm module (`rcStreamReceive`); the page loads each version into the TypeScript player | receiver done; a stream player beside the TypeScript player next |
| Swift: native player, SwiftUI | a Swift port of the receiver and slot table (`RcStream`), held to Kotlin's fixtures | next (RC_STREAM.md, Swift) |
| Swift: XCFramework player | the Kotlin receiver, through `RcComposePlayerSwiftUI` | with the CMP player |

Every port replays the fixtures Kotlin writes (`RcEditStreamBrowserFixturesTest`: each scenario's
stream frames and the document each must make), byte for byte.

## The simulator's display lists

The Android simulator records each frame of a device's screen as a display list (displaylist/1:
save, restore, matrix, clip, paint and draw ops), and `DisplayListRc` transcodes it into a canvas
document (android-simulator's `SIMULATOR_DISPLAY_LISTS.md`). Streamed as they are, these are the
unkeyed canvases above: exact, and far smaller than whole documents, but positional, so a scroll or
an inserted row rewrites every later draw of each kind.

The simulator knows the identity the documents lack. Each draw comes from one view's `draw`, and a
view is the simulator's composable: an object that lives across frames, in a tree. So the plan is
to give the documents that tree, keyed by view, and then to capture the changes rather than diff:

1. **Record the view tree.** The recorder brackets each view's draws: a `view` op with the view's
   key when its `draw` starts, and an `end` op when it returns (frontends skip ops they do not
   know). The key is the view's identity in the simulator: assigned the first time the view draws,
   kept while it lives. A recycled list item keeps its view's key and changes its content, as a
   reused Compose node does; an adapter with stable ids can key by item instead.
2. **Write it as keyed groups.** `DisplayListRc` writes each view as a group keyed by the view's
   key. Remote Compose's canvas has no keyed group operation, so there are two ways, to be
   measured against each other:
   - each view a layout component (a `Box` with the view's key as its component id) holding a
     canvas of its own draws, placed where the view's matrix put it. The diff then matches views by
     key and draws within a view by position, as Compose does. It costs the player a layout pass
     over the view tree;
   - each view a `CanvasOperations` group inside one canvas, with the view's data ids (its texts,
     paths and bitmaps) keyed from the view's key. That keeps one canvas, but matches views by
     position, so it suits screens whose views do not move.
3. **Capture instead of diffing.** The simulator also knows what changed: Android redraws only the
   views it invalidated. Comparing each view's recorded ops with its last frame's (by key, a hash
   per view) gives the changeset directly: `SKIP` an unchanged view, enter or rewrite a changed one,
   and `INSERT`, `REMOVE` and `MOVE` views as the tree changed. This is the recomposition capture
   above, with the view system as the composer.

What stays as it is:

- **Recording** still records the whole display every frame (5–36 ms). Streaming saves bytes,
  transcoding and player work, not recording.
- **Images** stay URLs by content hash. A changed bitmap is a new URL in a rewritten `BitmapData`.
- **The service** keeps one `RcStreamSource` per device screen and one `RcStreamSender` per viewer
  socket, carrying messages as the session socket's binary frames. The page receives them with the
  Wasm receiver and loads each version into the TypeScript player. `displayList.rc?whole=true`
  stays a single, self-contained document.

Until steps 1 and 2 land, the simulator can stream its flat documents as they are: every version is
exact, and the cost is the canvas rows above.
