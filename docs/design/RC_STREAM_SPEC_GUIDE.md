# A walk through the RC stream specification

This guide follows one clock from `10:41` to `10:42`, byte by byte, and then breaks things. By the end
you will have met every part of the [specification](RC_STREAM_SPEC.md) a player needs, in the order to
build them. Every frame here is in [rc-stream-cases.json](rc-stream-cases.json), so you can check your
code against it as you go.

## The idea

A **creator** makes a UI as a Remote Compose document. A **player** shows it. When the UI changes, the
creator could send the whole document again, but usually little has changed, so it sends a
**changeset**: how to turn the last document into the next.

That only works while both ends agree on what the last document was. So every version has a name, a
hash of its bytes, and every changeset says which version it starts from and which it makes. When they
disagree, one rule covers all of it: *the player says what it has, and the creator sends what gets it
from there to the newest.*

## Step 1: read and write frames

**Rules: M1 to M3, V1.**

The creator opens the stream:

```
01 01 0102030405060708 00
│  │  │                └ flags: 0, two way
│  │  └ stream id
│  └ protocol version 1
└ Start
```

The player has nothing yet, and says so:

```
41 01 01 0102030405060708 0000000000000000
│  │  │  │                └ held: nothing
│  │  │  └ the same stream
│  │  └ features: 1, it can move ids
│  └ protocol version 1
└ Hello
```

Next, write the hash in V1. Hash the 51 bytes of `clock-1` in the cases file: you should get
`e868923a2e889b6c`. Get this right before going on, since everything else depends on it. In a language
without unsigned 64-bit integers, this is where the bugs are.

**Done when** every document in `documents` hashes to its `version`.

## Step 2: show a whole document

**Rules: P1 to P3, P9.**

The creator answers the `Hello` with a `Document`:

```
02 01 e868923a2e889b6c 33 00000000…656e64
│  │  │                │  └ the document
│  │  │                └ its length, 51
│  │  └ to: the version this is
│  └ seq 1
└ Document
```

Check the hash, decode it, show it, and only then acknowledge:

```
43 01 e868923a2e889b6c        Ack, seq 1, this version
```

The `Ack` means "on screen", not "received". It is what stops the creator sending faster than the
player can draw.

You now have a working player. Everything after this saves bytes, or recovers from trouble. If your
platform can only do this much, start as a one-way player (P12).

## Step 3: apply a changeset

**Rules: P4, C1 to C12.**

The clock ticks. The creator sends:

```
03 02 e868923a2e889b6c 179f85696e71240e 0d 020379eea1673300080f0d0032
│  │  │                │                │  └ the changeset
│  │  │                │                └ its length, 13
│  │  │                └ to
│  │  └ from
│  └ seq 2
└ Changeset
```

`from` is what the player holds, so it applies. The changeset itself:

```
02           the format
03           the previous document has 3 operations
79eea167     32-bit hash of the next document
33           the next document is 51 bytes
00           no ids move
08           1 << 3 | 0    SKIP 1
0f 0d 00 32  1 << 3 | 7    PATCH with 1 byte, keeping 13 before it and 0 after: '2'
```

The document's three operations are its header (29 bytes), the text `10:41` (14 bytes) and a remark
(8 bytes). The cursor skips the header and lands on the text. The patch keeps the text's first 13
bytes and replaces the last, so `1` becomes `2`. Nothing says what to do with the remark, so it stays.

Then check the length and the hash. This is the rule that makes the rest safe: a changeset you apply
wrongly, or to the wrong document, is caught here and never shown.

### Groups

A list is a group with its rows inside. The case *a row is moved in a group* turns `[a, b]` into
`[b, a]`:

```
SKIP 1      past the header
DOWN        into the column
MOVE 1 x1   bring the 1 item that is 1 ahead to here
SKIP 2      past both rows
UP          out of the column
```

Two things catch people out:

- `SKIP 1` on a group passes the whole group, not its first operation.
- After `MOVE` the cursor is *before* what it moved; after `INSERT` it is *after* what it put in.

### Ids that move

A document numbers its texts in the order they are written, so a new first row renumbers every later
one. A changeset can say "every id from 42 up moves by 1" in two bytes, which happens before the
edits. To do that you need to know where the ids are in each operation. Until you do, send
`features = 0` in `Hello`, and the creator will send changesets that move none. The cases have the
same change both ways.

**Done when** every case in `changesets` passes. For the ones where `to` is null, your player must
refuse *and* still hold the document it started with.

## Step 4: when it goes wrong

**Rules: P5 to P8, P10, P11.**

The player holds `clock-1`. A message was lost, and this arrives:

```
Changeset 3: clock-2 to clock-3
```

The player does not hold `clock-2`, so it says what it does hold, and stays as it is:

```
44 e868923a2e889b6c 01        Resync, holding clock-1, reason 1
```

Two more changesets may already be on their way, and each is a miss too. Asking for each would bring
three answers, so a player asks **once**, until something lands. That is `asked` in P7.

There are two traps here. Both were real bugs, found by trying every order of steps:

1. **Asking once can mean never asking again.** The player asks, and the answer is a whole document it
   can't read, perhaps because it is too large. Asking again would bring the same one, so it stays
   silent. But when the creator moves on to a newer version that it *could* read, it has to ask.
   P8 remembers what it refused, and asks again at the first changeset that starts from it.
2. **A changeset sent to fix a miss can fail too.** The player has asked already, so P7 would keep it
   quiet. Reason 2 is allowed once more, because it asks for something different: a whole document.

**Done when** every case in `player` passes, byte for byte.

## Step 5: the creator

**Rules: S1 to S12.** Skip this if you are only writing a player.

For each player, keep what it has (`sent`) and how many messages it has not acknowledged. When there
is a new version, send the change from `sent` to the newest. When two messages are unacknowledged,
stop, and let versions go by. When the next `Ack` comes, send *one* changeset to the newest. The
versions between are never sent.

You need a way to make changesets. Start with the simplest thing that is correct: compare the two
documents item by item, `SKIP` the ones that match at the start and the end, and `REMOVE` and
`INSERT` what is between. It sends more bytes than it has to, and it can't be wrong.

Two rules here come from real bugs as well:

- **S7.** A whole document that answers a `Resync` is not waited for. If the player refuses it, it
  says nothing, and a creator that waited would wait for ever.
- **S8.** A player says "I have nothing", and a moment later acknowledges the message that was already
  on its way. The `Ack` is newer, and wins. Otherwise the creator sends changesets from the wrong
  version.

**Done when** every case in `creator` passes. Compare the kinds of message, their `seq` and their
versions, not the bytes of the changesets.

## Step 6: recordings

**Rules: R1 to R8.** Only if you play or edit `.rcrec` files.

A recording is the same messages with times, so the player you have already plays it. What needs care
is the edges: a document shows *at* the instant of its first version, and no longer *at* the instant
it ends. If you trim a recording, a document that was already showing needs its current version
written at the start, since the changesets that made it are gone.

**Done when** the `shows` of every case in `recordings` match.

## Step 7: look for what the cases missed

Cases check the situations someone thought of. The bugs above came from situations nobody did. The end
of [the specification](RC_STREAM_SPEC.md#cases) describes an explorer: join your creator and player
with two queues, try every short order of steps, and check the promises G1 to G5 after each. It is a
day's work at most, and it needs nothing your platform does not have.

## Where things are

| | |
|---|---|
| The rules | [RC_STREAM_SPEC.md](RC_STREAM_SPEC.md) |
| The cases | [rc-stream-cases.json](rc-stream-cases.json) |
| Why it is designed this way | [RC_STREAM.md](RC_STREAM.md), [RC_CHANGESETS.md](RC_CHANGESETS.md) |
| The Kotlin player, 280 lines | [`RcStreamReceiver.kt`](../../rc-player/edit-stream/src/commonMain/kotlin/ee/schimke/composeai/rcplayer/editstream/RcStreamReceiver.kt) |
| The Kotlin creator | [`RcStreamSource.kt`](../../rc-player/edit-stream/src/commonMain/kotlin/ee/schimke/composeai/rcplayer/editstream/RcStreamSource.kt) |
| The Kotlin explorer | [`RcStreamExplorer.kt`](../../rc-player/edit-stream/src/jvmTest/kotlin/ee/schimke/composeai/rcplayer/editstream/RcStreamExplorer.kt) |

To change the rules, change the Kotlin and this text together, then run `RcStreamSpecCasesTest` with
`RC_STREAM_CASES=write` to write the cases again, and review what moved.
