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
  | `MOVE n` | bring the item n ahead to the cursor |
  | `INSERT` | literal whole items |
  | `UPDATE` / `PATCH` | rewrite the operation at the cursor, whole or as a patch of its bytes |

- **Derivation** is Compose's reconciliation, run per group: in the next order, keep the item at
  the cursor if it has the key, move one found further on, insert a key the group lacks, and remove
  a previous item whose key the rest of the group lacks. An unmatched operation takes the place of
  a leaving one of the same kind, as a recomposition updates a node. A changed group is entered,
  not resent.
- **Apply** (`RcSlotTable.apply`) checks the next hash and returns the keys of the groups it changed
  (`rcComponentIdOfKey` reads a component id out of one).

## Measured

Every changeset below replays to the next document byte for byte, on one table edited in place.

**A keyed list from the creator** (`RcChangesetTrialTest`): five rows, each a box with a title and
a detail text, under `LocalKeyedComponentIds`. Bytes per step:

| step | byte edits | changeset | groups the changeset reports changed |
|---|---:|---:|---|
| edit one row's detail | 18 | 28 | that row |
| insert a row at the top | 160 | 170 | the column (and a row whose detail changed back) |
| remove a middle row | 17 | 21 | the column |
| move the last row to the top | 153 | 103 | the column, and two rows whose text ids the move shifted |
| reverse the rows | 229 | 326 | the column and four rows |

**The edit stream's canvas scenarios** (`RcChangesetScenarioTest`, 40 frames each; replay is the
median of the whole sequence on a JVM):

| scenario | byte edits B | changeset B | byte edits µs | changeset µs |
|---|---:|---:|---:|---:|
| clock | 705 | 588 | 501 | 349 |
| toggle | 1,483 | 11,780 | 352 | 1,369 |
| scroll | 7,524 | 11,248 | 391 | 1,770 |
| insert-row | 11,652 | 12,013 | 349 | 1,021 |
| typing | 2,309 | 2,273 | 203 | 401 |
| mixed | 3,929 | 7,651 | 240 | 972 |
| unrelated | 170,254 | 178,301 | 705 | 1,721 |

## What it shows

- **With keys, the two are close in size, and the changeset knows what changed.** On the keyed
  list it is within a few bytes for edits, inserts and removes. It is smaller for a move, which it
  says as one `MOVE` where the byte edits resend the moved row. It is larger for a full reverse,
  because the greedy reconciliation moves rows one at a time. Every changeset names the groups it
  touched, and they are the right ones: editing one row changes that row alone.
- **Without keys, the byte edits win.** A canvas is one group of unkeyed draws, matched by shape.
  When one draw changes and an equal shape occurs later, keyed matching moves the later one rather
  than finding the longest common run, which Myers does. Toggle is eight times larger. Compose has
  the same property: unkeyed children are positional, and a key is what makes a move cheap.
- **Replay is slower as built: two to four times.** Each apply writes the whole document out to
  check its hash, and a renumbering rescans it. Neither is inherent. A player that kept the table
  as its document would not need the bytes, and keyed ids that do not move would need no rescan.
- **Positional data ids are the cost both models pay.** Most of the move and reverse bytes are
  operations whose text ids moved. Both encodings carry a remap for a shift, but not for a
  permutation. Keying declarations by their composition key, as component ids are, would remove
  them from every list edit.

## Architecturally

| | byte edits | changesets |
|---|---|---|
| unit | operation run | keyed group tree |
| matching | longest common run of shapes | keys, then shapes, per group |
| a player learns | the next bytes | the next bytes, and which groups changed, by key |
| needs from the creator | nothing | stable keys (`LocalKeyedComponentIds`), or it degrades |
| fits | canvas documents, any producer | layout documents from a keyed creator |
| Swift / Wasm cost | done (`RcEdits` replay) | a second replay, a gap buffer |

The changeset's value is not bytes. It is that a player can rebuild only the subtrees it names and
reuse every other node as it was: the shared subtrees of `RC_STREAM.md`'s step 4, without diffing
two layout trees. The byte edits could be made to say the same thing by mapping each patched or
inserted operation to its enclosing group after replay (one pass over the structure), so the
difference is directness, not capability.

## If it is adopted

1. Choose per document, not per stream. The source derives both and sends the smaller. A
   `CHANGESET` feature bit in `Hello` lets a player opt in, as `REMAP` does.
2. Keep the player's document as an `RcSlotTable`, so a changeset applies without writing bytes,
   and decode only the groups it names.
3. Rebuild the layout tree reusing unchanged subtrees by component id (step 4), then measure
   recomposition against the value-only and stable-key paths that already exist.
4. Key declarations from composition keys in the creation fork, so list edits stop rewriting the
   texts after them, and measure both encodings again.
5. Replace the greedy reconciliation with Compose's own, which also keeps a run of moves short.
