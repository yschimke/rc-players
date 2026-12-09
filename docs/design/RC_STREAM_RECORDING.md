# RC stream recordings (`.rcrec`)

A recording is one or more [RC streams](RC_STREAM.md) as a player received them, each message
stamped with its time, so a capture of a live UI (the android-simulator's screen, a widget, an AI
chat reply) plays back like a video, seeks, and travels as one file. Each document is a track: a
capture of a screen with a dialog that opens and closes over it, a phone and its watch, or a chat
whose replies each come and go is one file, the documents opening late and ending early on one
timeline. It reuses the stream's messages byte for byte, so whatever plays a stream plays each
track, and a recording replays through the same receiver that checks every version's hash.

## Why not a document, or the saved stream

- **A document** (`.rc`) is one version. A capture of something that changes would be a document
  per version, each whole, about 40 times the bytes for a screen whose text changes.
- **`RcStreamSource.save()`** is what a restarted creator needs to continue a stream: the versions
  kept and its id, with no times, no viewer, and no way to seek. It is internal state, not a file to
  exchange.

## The file

```
file    := magic version record* [index trailer]
magic   := 89 'R' 'C' 'R' 0D 0A 1A 0A
record  := varint micros-since-previous, varint track, bytes payload
payload := a stream message (Start, Document, Changeset, End, Display, Event), byte for byte
         | 0x81 Meta     count, (string key, string value)*
         | 0x82 Asset    string url, string contentType, bytes content
         | 0x83 Marker   string label
         | 0x84 Index    count, (varint track, varint micros, varint offset, u64 version)*
         | 0x85 Input    u8 kind, its fields (below), [u64 peer]
         | 0x86 Peer     u64 peer, u8 present, count, (string key, string value)*
trailer := u64 offset-of-the-index-record, 'R' 'C' 'R' 'I' 'D' 'X' 00 01
```

Encodings are the stream protocol's ([Messages](RC_STREAM.md#messages)): varints are unsigned
LEB128, `u64` is big-endian, `bytes` and `string` are a varint length and then the bytes (UTF-8).
The magic follows PNG's, so a transfer that rewrites line ends or drops the high bit shows at once.
The recording types are from 0x80 up, apart from the stream's own (downstream below 0x40, upstream
from 0x41): a reader skips a type it does not know.

- **Times** are microseconds since the recording began, each record's a delta from the one before,
  across every track, so they never go back.
- **Tracks.** Track 0 is the recording's own: its Meta, and the Assets, Markers and Index the
  documents share. Each other track is one document, numbered from 1 in the order they open and
  never reused, its records interleaved with the others' by time:
  - it opens with its Meta (its `title`, and where it is shown: `bounds`, `z`), then `Start`;
  - it is **shown from its first version** until its `End`, when the document goes away (a dialog
    closed, a reply dismissed); a track with no `End` is shown until the recording's end, so a
    recording that stops leaves its last frame showing;
  - nothing follows its `End`: a document that comes back is a new track.
- **Each track is one-way.** The recorder is each track's one-way player: its `Start` says so, a
  `Document` comes at least every `keyframeEvery` versions (30) and once the changesets since the
  last outweigh a document, and every `Changeset` follows on from the version before it. A
  `Document` is a keyframe; each track has its own, so seeking one document reads none of the
  others' versions.
- **The viewer.** `Display` (a rotation or resize) and `Event` (a tap on one of the document's
  actions), on the document's track, are the upstream messages that say what the person did;
  `Hello`, `Ack` and `Resync` say nothing about the content and are not recorded.
- **Meta** comes first on each track. The recording's: `title`, `source` (what made it), `device`,
  `startedAt` (ISO 8601). A track's: `title`; `bounds`, as `left,top,width,height` in the
  recording's pixels, for documents laid out together (a dialog over its screen), each shown on its
  own without one; and `z`, larger on top where they overlap. Anything else as strings.
- **Assets.** A document may name an image by URL (the simulator's are addressed by their SHA-256,
  and expire with the session). The recorder keeps each URL's bytes once, for every track, before
  the first version that names it, and a player takes a URL from the recording's assets before
  the network.
- **Input** is what the person did: pointers, scrolls, keys and typed text, on the track of the
  document they went to (in its coordinates), or on track 0 when they went to none (a hardware
  back button). It says what went on and changes nothing a player shows: a player may draw it (a
  dot where a tap landed) or skip it, and the simulator may replay it against the app to reproduce
  what was recorded. `Event` is different: an action the document itself declared and was sent.

  | Kind | Fields |
  |---|---|
  | 1 down, 2 move, 3 up, 4 cancel | varint pointer, f32 x, f32 y |
  | 5 scroll | f32 x, f32 y, f32 dx, f32 dy |
  | 6 key down, 7 key up | varint keyCode, varint modifiers, u8 typed |
  | 8 text | varint length, u8 kept, string text if kept |

  `f32` is a big-endian IEEE float. Key codes are the source's (Android's `KeyEvent` codes from the
  simulator). A reader skips a kind it does not know.

  - **Typed text is withheld** unless the recorder is asked to keep it (`keepText`), since it can be
    a password: a key that typed a character is kept with code 0, and text with its length only.
    That it happened, and when, is kept either way.
  - **Moves are thinned**: one pointer's moves less than `moveIntervalMicros` (8 ms) after its last
    kept one (or its down) are dropped. Its down and up are always kept, so a drag starts and ends
    where it did.
- **Rooms.** A recording of an RC stream room ([RC_STREAM_ROOMS.md](RC_STREAM_ROOMS.md)), as one
  of its peers saw it, says who was there and who did what:
  - a **Peer** record on track 0 for each peer that joined (`present` 1) or left (0), with the meta
    it joined with (its name);
  - each track's meta has `peer`, its document's creator, as 16 hex digits;
  - an **Input** may end with the `u64` peer that did it. Without one it is the recording's own
    person's. A reader that predates rooms reads the input and ignores the peer.

  `RcRoomRecorder` writes them from a room node's events, and `RcStreamRecording.read` gives
  `peers`, and each input's `peer`.
- **The index** lists each keyframe's track, time, record offset and version hash, and the trailer
  points at it from the file's end, so a player seeks without reading every record.

## Writing and reading it

Records are appended as they are made, so a recorder that stops without finishing (a crash, a
session that ended) leaves a file that plays to its last whole record; only the index is missing,
and a reader then finds the keyframes by reading through.

- `RcStreamRecorder(sink, meta, options)` (`rc-player-edit-stream`) writes one, handing `sink` each
  record's bytes as it is made. `track(micros, meta)` opens a document's track, which takes
  `version(micros, document)`, `display`, `event`, `input` and `end(micros)`; the recorder takes
  `asset`, `marker`, `input` (for input that went to no document), and `finish(micros)`, which
  writes the index (tracks not ended stay shown). `keepText` and `moveIntervalMicros` say how much
  input is kept.
- `RcStreamRecording.read(bytes)` reads one back: its `meta`, `assets`, `markers`, `keyframes`,
  `durationMicros`, whether it was `complete`, the `inputs` that went to no document, and its
  `tracks`. Each track has its `meta`, its `inputs`,
  `startMicros` and `endMicros`, every stream message with its time (`messages`, and the downstream
  ones a player is fed, `downstream`), and `versionAt(micros)`, the document it shows then: the
  keyframe at or before it and the changesets after, each checked against its hash, or null
  outside its time on screen. `versionsAt(micros)` is every document shown then.

A player plays one by feeding each track's `downstream` to a stream receiver of its own at each
message's time, as `RcStreamPlayer` (CMP) takes a live stream, adding it at its first version and
removing it at its `End`; seeking starts a new receiver per shown track at its keyframe.

`RcStreamRecordingTest` records 70 versions with an image, a rotation, a tap and a marker, and
reads every version back at its time, checks that the index names each keyframe's record, plays a
file cut short to its last whole record, and refuses a file that is not a recording. It also
records a screen with a dialog that opens late and ends early and a toast that opens after it and
is never ended, and reads each document's versions back, and who is shown, at each time. And it
records a drag, a scroll, keys and text beside a document's versions, checks that the drag's moves
are thinned with its ends kept, that typed text is withheld unless kept, and that none of it
changes what is shown.

## Next

- **The simulator** records a screen: a one-way sender of the display's stream source writes to a
  file for the session, with the frames' images as assets and the viewer's taps as events, and the
  capture menu offers it beside **Save as Remote Compose**. Its windows and displays (a dialog, a
  watch beside its phone) are tracks of the one recording. The viewer's input (its control channel's taps, keys
  and rotary) goes to each track's `input`, and a replay command drives a session with it.
- **Players**: a scrubber in the web viewer and the CMP player (`RcStreamPlayer` fed from a
  recording), and Swift once its stream replay lands.
