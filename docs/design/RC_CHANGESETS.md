# RC changesets: a trial of Compose-style edits beside the byte edits

Status: **trial**. Nothing streams changesets yet; the session protocol (`RC_STREAM.md`) still
sends byte edits (`RC_EDIT_STREAM.md`). This records what was built, what it measured, and what it
would take to adopt.

## The question

The byte edits treat a document as a flat run of operations. They diff two versions by operation
shape (Myers over shapes with ids blanked), move ids with one remap, and copy, skip, insert or patch
operations. A player gets the next document's bytes and nothing about what they mean.

Compose does not diff its output. Its slot table holds a composition as nested groups in a gap
buffer, each group keyed by its composition key, and a recomposition is a change list: cursor
operations (move down into a group, up out of it, skip, insert, remove, move, update a node) that a
`SlotWriter` applies in place. The applier learns exactly which nodes changed.

The trial asks whether the second model suits RC documents, now that `rcDocumentStream` gives
components stable keyed ids: in bytes sent, in replay cost, and in what a player can do with the
result.

## The model

- **Groups.** An operation in `RcOpcodes.CONTAINER_STARTS` (or a wire `MacroDefine` with an empty
  body) opens a group that runs to its matching `CONTAINER_END`. The top level of the document is
  the root's children. Everything else is a leaf.
- **Keys.** A layout component is keyed by its component id, and a declaration by the id it
  declares, both read through the remap. Anything else is keyed by its shape. Siblings are matched
  by key, as Compose matches a group's children by composition key.
- **`RcSlotTable`.** The document in parallel gap buffers (byte range, item size and key per
  operation). Operation bytes live in an append-only arena, and each group's size is kept at its
  head, as Compose keeps group sizes. An edit moves the gap to the cursor, so a run of nearby edits
  costs what it changes.
- **Changeset** (`RcChangeset`, first byte `2`, beside `WHOLE` and `EDITS`). It has a header like
  the byte edits' (previous operation count, next hash and length, and the same id remap), then
  cursor operations:

  | op | meaning |
  |---|---|
  | `SKIP n` | keep the next n items (operations or whole groups) |
  | `DOWN` / `UP` | enter the group at the cursor, or leave the current one keeping the rest |
  | `REMOVE n` | drop the next n items |
  | `MOVE n count` | bring the `count` items that sit n items ahead to the cursor |
  | `INSERT` | literal whole items |
  | `UPDATE` / `PATCH` | rewrite the operation at the cursor, whole or as a patch of its bytes |

- **Derivation** is Compose's reconciliation (`Pending`), run per group: each next item takes the
  first previous item left with its key, through a key map. In the next order it keeps the item at
  the cursor if that is its pair, moves its pair to the cursor otherwise, and inserts an item with
  no pair; a previous item nothing paired with is removed. A run of next items whose pairs are
  consecutive moves as one `MOVE`, and a Fenwick tree gives each move's distance in the items still
  ahead. An unmatched operation takes the place of a leaving one of the same kind, as a
  recomposition updates a node. A changed group is entered, not resent. Unkeyed operations are
  keyed by their shape; Compose keys them by call site, which measured worse here (below).
- **Apply** (`RcSlotTable.apply`) checks the next hash and returns the keys of the groups it changed
  (`rcComponentIdOfKey` reads a component id out of one).

## Measured

Every changeset below replays to the next document byte for byte, on one table edited in place.

**A keyed list from the creator** (`RcChangesetTrialTest`): five rows, each a box with a title and
a detail text, under `LocalKeyedComponentIds`, which also keys each component's data ids (see
below). Bytes per step:

| step | byte edits | changeset | groups the changeset reports changed |
|---|---:|---:|---|
| edit one row's detail | 18 | 28 | that row |
| insert a row at the top | 158 | 168 | the column (and the row whose detail changed back) |
| remove a middle row | 15 | 19 | the column |
| move the last row to the top | 151 | 20 | the column |
| reverse the rows | 304 | 165 | the column |

Every step's remap is the identity: no id moved.

**The edit stream's canvas scenarios** (`RcChangesetScenarioTest`, 40 frames each). Operations
decoded counts the operations of each version that are not the previous version's decoded
instances, summed over the frames. Replay is the median of the whole sequence on a JVM, to an index
a player can read with its hash checked, as a stream's receiver does:

| scenario | byte edits B | changeset B | operations | byte edits decode | changeset decodes | byte edits µs | changeset µs |
|---|---:|---:|---:|---:|---:|---:|---:|
| clock | 705 | 588 | 10,023 | 39 | 39 | 556 | 828 |
| toggle | 1,483 | 6,919 | 9,977 | 126 | 106 | 459 | 1,048 |
| scroll | 7,524 | 10,746 | 10,193 | 1,344 | 1,325 | 559 | 1,719 |
| insert-row | 11,652 | 11,186 | 9,928 | 1,058 | 897 | 603 | 1,337 |
| typing | 2,309 | 2,229 | 10,061 | 140 | 140 | 307 | 508 |
| mixed | 3,929 | 6,148 | 10,278 | 423 | 398 | 337 | 790 |
| unrelated | 170,254 | 178,771 | 7,363 | 5,959 | 5,959 | 743 | 2,653 |

## What it shows

- **With keys, the two are close in size, and the changeset knows what changed.** On the keyed
  list it is within a few bytes for edits, inserts and removes. It is smaller for a move, which it
  says as one `MOVE` where the byte edits resend the moved row. A full reverse is still one
  `MOVE` per row, as in Compose, at about half the bytes of the byte edits. Every changeset names
  the groups it touched, and they are the right ones: editing one row changes that row alone.
- **Without keys, the byte edits win.** A canvas is one group of unkeyed draws, matched by shape.
  When one draw changes and an equal shape occurs later, keyed matching moves the later one rather
  than finding the longest common run, which Myers does. Compose has the same property: unkeyed
  children are positional, and a key is what makes a move cheap. Compose's pairing (the first
  previous item with the key) cut toggle's changeset by two fifths against the greedy one (11,780
  to 6,919 bytes) and mixed from 7,651 to 6,148, but toggle is still nearly five times the byte
  edits. Keying unkeyed draws by opcode alone, as Compose keys by call site, made every scenario but
  typing larger (toggle 12,904, scroll 14,608) and decoded nine times more for toggle, so shapes
  stay the key.
- **Decoding is no longer what costs.** A changeset decodes only the operations it inserts or
  rewrites (the table's index copies every other one from the last index, decoded instance and
  all), which is the same as the byte edits or fewer. Replay is still one to four times slower. What
  is left is applying the changeset: each `MOVE` shifts the gap buffer across the distance moved,
  and unkeyed canvases still make many. That is the cost of matching without keys, not the
  table's.
- **Positional data ids were the cost both models paid, and keys removed it.** Before data ids
  were keyed, most of the move and reverse bytes were operations whose text ids moved, and every
  moved row was reported changed. Both encodings carry a remap for a shift, but not for a
  permutation. The creation fork now takes a keyed component's data ids from its composition key
  (`dataIdScope`, in 0x8000 up to 0x10000), so a move is one `MOVE` of 19 bytes, against 151 of
  byte edits that resend the row, and only the column is reported changed.

## Architecturally

| | byte edits | changesets |
|---|---|---|
| unit | operation run | keyed group tree |
| matching | longest common run of shapes | keys, then shapes, per group |
| a player learns | the next bytes | the next bytes, and which groups changed, by key |
| needs from the creator | nothing | stable keys (`LocalKeyedComponentIds`), or it degrades |
| fits | canvas documents, any producer | layout documents from a keyed creator |
| Swift / Wasm cost | done (`RcEdits` replay) | a second replay, a gap buffer |

The changeset was expected to be worth more than its bytes: a player could rebuild only the
subtrees it names and reuse every other node, the shared subtrees of `RC_STREAM.md`'s step 4,
without diffing two layout trees. Step 4 landed, and measured otherwise. Comparing the next layout
tree with the last one, bottom up, costs one comparison per node, because each parent's children
are already the reused instances. That reuse is exact and needs no list of changed groups: a
structural change recomposes the same 4 layout nodes of 20 (the changed row and what encloses it)
whether the version came as byte edits or as a changeset. What held the player back was its state,
built afresh for every version, and keeping one state across versions is independent of the
encoding too.

So the changeset's list of changed groups is now a fast path at most: it could let the player
skip comparing the subtrees it does not name. Decoding only what changed is done (step 2), and it
needed the slots' origins, not the list.

## If it is adopted

1. **Done: the encoding is the creator's choice.** `RcStreamOptions.encoding` is
   `RcStreamEncoding.EDITS` (the default) or `CHANGESETS`; a source never picks one by size. A
   player that applies changesets says so with `FEATURE_CHANGESET` in `Hello` (`RcStreamReceiver`
   and `RcStreamPlayer` advertise it by default), and a creator that chose changesets sends byte
   edits to a player without it. A changeset larger than the whole document is sent as a whole
   document, as byte edits are.
2. **Done: the player keeps an `RcSlotTable`, and decodes only what a changeset wrote.**
   `RcStreamReceiver` applies each changeset to the table it kept from the last one (built from the
   held index when it has none), checks the result against the version's hash and length, and
   reports the groups it changed in `Update.changes`. A changeset that does not apply drops the
   table and asks for a resync. Each slot remembers where it sat in the last index the table made;
   `RcSlotTable.index` copies those operations from it, decoded forms included, and scans only the
   slots a changeset inserted or rewrote. A renumbering copies every operation whose ids did not
   move, as the byte edits' `COPY_REMAPPED` does. The document's hash is worked out once per
   version and handed to the index.
3. **Done, without the changeset: the player reuses unchanged nodes.** See `RC_STREAM.md` step 4
   and "Architecturally" above. Byte edits and changesets recompose the same nodes.
4. **Done: declarations are keyed from composition keys** in the creation fork (above).
5. **Done: derivation pairs as Compose does** (above): the first previous item with the key, runs
   of consecutive pairs moved as one `MOVE n count`, distances from a Fenwick tree. Keying unkeyed
   operations by call site, as Compose does, measured worse than by shape, so shapes stay.
