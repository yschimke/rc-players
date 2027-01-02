# RC stream specification

The rules a creator and a player of an RC stream follow, for writing one on any platform. The
[guide](RC_STREAM_SPEC_GUIDE.md) walks through them with one example; read it first if streams are
new to you. Why the protocol is this way is in [RC_STREAM.md](RC_STREAM.md),
[RC_CHANGESETS.md](RC_CHANGESETS.md) and [RC_STREAM_RECORDING.md](RC_STREAM_RECORDING.md).

**How to read it.** Every rule has a name, such as **P5**. *Must* is required for the two ends to
work together. *May* is left to the implementation. [rc-stream-cases.json](rc-stream-cases.json)
has cases that name the rules they try; [Cases](#cases) says how to replay them. A rule marked
*(no case)* has none, because no single case can show it.

**How far to trust it.** The Kotlin implementation is checked against the
[promises](#promises) by trying every short order of steps, and against the cases by replaying them.
Both are bounded checks, not proofs. Where this text and the cases disagree, the cases are what the
Kotlin implementation does, and the text has a bug.

Not covered: `Display`, `Event`, the extension messages, the transport, and how a player draws a
document. Those are in [RC_STREAM.md](RC_STREAM.md).

## Promises

What the rules are for. An implementation that follows the rules should keep these, and a test of
one should check them.

- **G1** A player only ever shows a version the creator made, byte for byte. *(no case)*
- **G2** A player never shows an older version after a newer one. *(no case)*
- **G3** Once messages get through again, the player ends on the newest version, whatever was
  damaged, repeated or lost before: at once, or after the next version the creator makes. On a one-way stream, by
  the next whole document. *(no case)*
- **G4** The two ends always fall silent: no exchange of messages goes on for ever. *(no case)*
- **G5** Nothing an end receives makes it fail. Bad input is refused. *(no case)*

They hold on a channel that keeps messages in order and does not lose several in a row. One lost
message is recovered from, when the next version arrives.

## Encoding

- **M1** Each message must be one frame: a type byte, then its fields in this order.

  | Type | Message | Fields |
  |---|---|---|
  | `01` | `Start` | varint version (1), u64 stream, varint flags (1: one way) |
  | `02` | `Document` | varint seq, u64 to, bytes document |
  | `03` | `Changeset` | varint seq, u64 from, u64 to, bytes changeset |
  | `04` | `End` | varint reason: 0 done, 1 error, 2 replaced, 3 gone |
  | `41` | `Hello` | varint version (1), varint features (1: `REMAP`), u64 stream, u64 held |
  | `43` | `Ack` | varint seq, u64 version |
  | `44` | `Resync` | u64 held, varint reason |

  - `varint` is unsigned LEB128: seven bits a byte, lowest first, the top bit set on all but the last.
  - `u32` and `u64` are big-endian. `bytes` is a varint length, then that many bytes.
  - `zigzag` is a varint holding `(n << 1) ^ (n >> 31)`, for a number that may be negative.
- **M2** An end must ignore a frame whose type it does not know. *(no case)*
- **M3** An end must check every length and count against the bytes left before it allocates.
  *(no case)*

### Naming a version

- **V1** A version is a document's bytes, and its name is this 64-bit hash of them. All arithmetic is
  modulo 2^64 and every shift is unsigned. `0` names no version.

  ```
  h = 0xcbf29ce484222325 xor length
  for each whole 4 bytes, as a big-endian u32 w:   h = (h xor w) * 0x100000001b3
  for each of the 0 to 3 bytes left, b:            h = (h xor b) * 0x100000001b3
  h = (h xor (h >> 33)) * 0xff51afd7ed558ccd
  h = (h xor (h >> 33)) * 0xc4ceb9fe1a85ec53
  h = h xor (h >> 33)
  ```

  A changeset uses a 32-bit form of it: the top half xor the bottom half.

## The player

A player keeps:

| State | Starts as | What it is |
|---|---|---|
| `shown` | none | the document on screen |
| `stream` | 0 | the stream it was last told of |
| `held` | 0 | the name of `shown`, if it is a version of `stream`; otherwise 0 |
| `last` | 0 | the `seq` of the last message it dealt with |
| `asked` | none | the `held` in the last `Resync`, until something lands |
| `askedWhole` | false | whether that `Resync` was for reason 2 |
| `refused` | 0 | the version it refused while it had already asked |
| `ended` | false | whether `stream` is over |
| `oneWay` | false | from `Start` |

To **land** a version is to show it, set `held` and `last`, and clear `asked`.

- **P1** On `Start`, a player must set `last` to 0 and clear `asked`, take `oneWay`, and answer
  `Hello(stream, held)`. If the stream is another one, or `ended` was set, it first sets `held` to 0
  and clears `ended`. It keeps showing what it showed.
- **P2** A player must ignore a `Document` or `Changeset` whose `seq` is at or below `last`.
- **P3** A `Document` lands if it decodes and its hash is `to`, whatever is held.
- **P4** A `Changeset` applies only if `held` is not 0 and `from` is `held`. It lands if the
  [changeset](#changesets) applies and the result decodes and its hash is `to`. A gap in `seq` is not
  an error.
- **P5** A `Changeset` from any other version must be dropped: set `last` to its `seq` and ask with
  reason 1.
- **P6** A version that does not land must leave the player on the version it held. A failed
  `Changeset` sets `last` to its `seq` and asks with reason 2. A failed `Document` leaves `last` and
  asks with reason 4.
- **P7** To ask is to send `Resync(held, reason)`, set `asked` to `held`, set `askedWhole` to whether
  the reason is 2, and set `refused` to 0. A player must not ask while `asked` is already `held`,
  with two exceptions: reason 5, and reason 2 when `askedWhole` is false.
- **P8** When a failed `Document` is not asked about, because of P7, the player must set `refused` to
  its `to`. A later `Changeset` from `refused` clears `asked` before P5 asks, so the player asks once
  more when there is something newer to get.
- **P9** A player must send `Ack(seq, version)` for each version that lands, once it is on screen.
- **P10** A player that loses its document must show none, set `held` to 0 and ask with reason 5.
- **P11** On `End`, a player must keep showing what it shows, set `held` to 0 and `ended` to true, and
  apply nothing more of the stream.
- **P12** When `oneWay` is set a player must send nothing at all. It waits for the next `Document`.

| `Resync` reason | Means |
|---|---|
| 1 | a changeset from a version the player does not hold |
| 2 | a changeset that did not apply, or made another version |
| 3 | a gap in `seq` (reserved: P4 makes it unnecessary) |
| 4 | a document that could not be read, or is not `to` |
| 5 | the player lost what it held |

## The creator

For all its players, a creator keeps the newest version and as many before it as it likes. For each
player it keeps `seq` and `acked` (both start at 0), `sent` (the version it believes the player
holds, or none), `confirmed` (whether the player said so) and the player's `features`.

To **catch up** a player is to do nothing if the newest version is `sent`, or if `seq - acked` is at
least `maxInFlight` on a two-way stream; and otherwise to add one to `seq`, send the newest version, set `sent` to it
and clear `confirmed`. What it sends is a `Changeset` from `sent`, or a `Document` when `sent` is none
or the changeset would be larger than the document.

- **S1** A creator must send `Start` first, with a random stream id that is not 0. On a two-way
  stream it must send no version before `Hello`.
- **S2** On `Hello`, take `features`, set `sent` to the version named by `held` if the stream is this
  one and that version is still kept, and otherwise to none. Set `confirmed` if it found one, set
  `acked` to `seq`, and catch up.
- **S3** When there is a new version, catch up each player.
- **S4** An `Ack` for a `seq` the creator has sent raises `acked` to it, and then the creator catches
  up. So a slow player skips the versions between. `maxInFlight` may be any number from 1 (Kotlin: 2).
- **S5** A creator may drop any version but the newest. A player that names a dropped one gets a
  `Document`.
- **S6** On `Resync`, set `sent` to the version named by `held` if it is kept, and otherwise to none.
  For reason 2 it must always be none, so the answer is a whole document. Set `confirmed` if it found
  one, set `acked` to `seq`, and catch up.
- **S7** A `Document` that answers a `Resync` must not count as in flight: set `acked` to `seq` again
  after sending it. A player that refuses it too says nothing (P7), and the creator would otherwise
  wait for ever.
- **S8** An `Ack` of the last message sent is the last word on what the player holds: set `sent` to
  the version it names, if kept, and set `confirmed`. A `Resync` or `Hello` that crossed that message
  on the way says something older.
- **S9** To end a stream, a creator must send `End` once and nothing after it. For reason 0 it must
  first send the final version, unless `sent` is the final version and `confirmed`. If `confirmed` is
  not set, it must be a `Document`, since nothing can be asked for after `End`.
- **S10** On a one-way stream a creator sends the newest version right after `Start`, treats every
  version as received, and must send a `Document` at least every `keyframeEvery` versions. It should
  also send one once the changesets since the last outweigh the document.
- **S11** A creator must not send a changeset that moves ids (C2) to a player without `REMAP`.
  *(no case)*
- **S12** A creator that restarts must use a new stream id, unless it kept the old one's versions.
  *(no case)*

## Changesets

A changeset turns one document into the next. To apply one, a document is read as a tree:

- Its **operations** are its byte spans in order, the header first. The spans cover every byte.
- An operation that opens a container starts a **group**, which runs to its matching
  `CONTAINER_END` (214). The container opcodes are `RcOpcodes.CONTAINER_STARTS`, and a `MACRO_DEFINE`
  (246) with an empty body is one too.
- An **item** is one operation that is not in a group of its own, or one whole group.

```
changeset := u8 2
             varint operations in the previous document
             u32    32-bit hash of the next document
             varint length of the next document
             varint steps, then for each: varint start - previous start, zigzag delta
             edits to the end
edit      := varint (n << 3 | code), operands
```

A cursor starts before the document's first item, at the top level. Each edit acts there:

| Code | Edit | Operands | Effect |
|---|---|---|---|
| 0 | `SKIP n` | | move past n items |
| 1 | `DOWN` | | enter the group at the cursor, before its first child |
| 2 | `UP` | | leave the group, to just after it; what is left of it stays |
| 3 | `REMOVE n` | | drop the next n items |
| 4 | `MOVE n` | varint count | take the `count` items that start n items ahead, and put them at the cursor |
| 5 | `INSERT n` | n bytes | put these whole items before the cursor |
| 6 | `UPDATE n` | n bytes | put this one operation in place of the one at the cursor |
| 7 | `PATCH n` | varint prefix, varint suffix, n bytes | as `UPDATE`, with the operation's own first `prefix` bytes, the n bytes, then its own last `suffix` bytes |

- **C1** A player must refuse a changeset whose first byte is not 2, or whose operation count is not
  the held document's.
- **C2** Ids move first, before any edit. An id from 42 up to but not including 0x300000 moves by the
  delta of the last step whose start is at or below it; any other id, and one below every start,
  stays. Every id field of every operation moves, in place, and no operation changes length. Which
  words are id fields is part of reading `.rc` (`RcDocumentCodec.scan`, `RcWireIdField`).
- **C3** `SKIP`, `REMOVE` and `MOVE` count items of the current group only. Going past its end must be
  refused, and `SKIP 1` past a group passes all of it.
- **C4** `DOWN` must be on a group. `UP` must be inside one. A changeset that ends inside a group must
  be refused.
- **C5** After `REMOVE` the cursor is before what followed.
- **C6** After `MOVE` the cursor is before the items it moved, so they can be edited or skipped.
- **C7** After `INSERT` the cursor is after the items put in. They may be whole groups.
- **C8** `UPDATE` and `PATCH` must make exactly one operation. They do not move the cursor. On a group
  they replace its opening operation, and its children stay.
- **C9** In `PATCH`, `prefix + suffix` must not be more than the operation's length.
- **C10** A player may report what changed: the group each edit was made in, and for `UPDATE` or
  `PATCH` of a group's opening operation, that group. `SKIP`, `DOWN`, `UP` and moved ids change no
  group.
- **C11** The result must have the length and the 32-bit hash the changeset names. Otherwise it must
  be refused.
- **C12** A refused changeset must leave the held document as it was.

**Making one.** A creator may make a changeset any way it likes, as long as applying it makes the next
document byte for byte. Two creators may send different changesets for the same change, so never
compare their bytes. A creator should check its own by applying it before sending. What makes a
small one is in [RC_CHANGESETS.md](RC_CHANGESETS.md#derived-from-two-documents-today).

## Recordings

A `.rcrec` file is one or more one-way streams on one timeline. The bytes are in
[RC_STREAM_RECORDING.md](RC_STREAM_RECORDING.md#the-file). These are the rules of what it shows, and of
editing one. Times are in microseconds.

- **R1** A track shows from its first version until its `End`. At the instant of a version it shows
  that version, and at the instant of its `End` it shows nothing. Without an `End` it shows to the
  end of the recording, that instant included.
- **R2** What a recording shows at a time must not depend on how the player got there: seeking and
  playing agree.
- **R3** Trimming to `from..to` must show at `t` what the source showed at `from + t`, for every `t`
  from 0 to `to - from`. A document already showing at `from` opens there with the version it had.
- **R4** One exception to R3: a document that ends exactly at `to` is left showing in the last
  instant, so the last frame is not empty.
- **R5** Changing the speed of a window must keep what is shown and its order. The window takes its
  length divided by the rate, and everything after it moves.
- **R6** Cutting waits must keep what is shown and its order. Each stretch longer than the limit in
  which nothing is recorded becomes as long as the limit.
- **R7** Joining must show each recording in turn, each starting `gap` after the one before ended.
  Nothing shows in the gap: a document still showing when its recording ends is ended there.
- **R8** An edit's own file may differ byte for byte between implementations. What it shows may not.
  *(no case)*

## Cases

[rc-stream-cases.json](rc-stream-cases.json) is plain JSON with every frame and document in hex, so a
test on any platform can read it. `documents` gives each document's bytes, its version, and the
length of each of its operations. The rest name documents by their key.

| Section | To replay a case | Compare |
|---|---|---|
| `changesets` | apply `changeset` to `from` | the bytes of `to`, or a refusal when it is null; `changed`, if you report it. `says` is for reading. |
| `player` | a new player; for each step, `take` the frame, or lose its document for `forget`. Acknowledge at once. | the frames in `sends`, byte for byte, and the document in `shows` |
| `creator` | a new creator with `options` and one player; do each step | `sent`: each message's type, `seq` and versions. Not the changeset's bytes. |
| `recordings` | read the first case's `bytes`, then apply `edit` | the `duration`, and at each time in `shows`, the documents shown, in track order |

Write your own explorer as well if you can. It is what found the bugs the cases are named after:
build one creator and one player joined by two queues, try every order of up to eight steps
(publish, deliver, lose, damage, repeat, forget, reconnect, restart) with at most two faults, and
check the [promises](#promises) after each. `RcStreamExplorer.kt` is one in 300 lines.

`RcStreamSpecCasesTest` keeps this file honest: it fails when the Kotlin implementation does something
else, when a case names a rule that is not here, and when a rule has neither a case nor *(no case)*.
