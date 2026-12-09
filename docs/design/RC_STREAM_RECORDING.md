# RC stream recordings (`.rcrec`)

A recording is an [RC stream](RC_STREAM.md) as one player received it, each message stamped with
its time, so a capture of a live UI (the android-simulator's screen, a widget, an AI chat reply)
plays back like a video, seeks, and travels as one file. It reuses the stream's messages byte for
byte, so whatever plays a stream plays a recording, and a recording replays through the same
receiver that checks every version's hash.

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
record  := varint micros-since-previous, bytes payload
payload := a stream message (Start, Document, Changeset, End, Display, Event), byte for byte
         | 0x81 Meta     count, (string key, string value)*
         | 0x82 Asset    string url, string contentType, bytes content
         | 0x83 Marker   string label
         | 0x84 Index    count, (varint micros, varint offset, u64 version)*
trailer := u64 offset-of-the-index-record, 'R' 'C' 'R' 'I' 'D' 'X' 00 01
```

Encodings are the stream protocol's ([Messages](RC_STREAM.md#messages)): varints are unsigned
LEB128, `u64` is big-endian, `bytes` and `string` are a varint length and then the bytes (UTF-8).
The magic follows PNG's, so a transfer that rewrites line ends or drops the high bit shows at once.
The recording types are from 0x80 up, apart from the stream's own (downstream below 0x40, upstream
from 0x41): a reader skips a type it does not know.

- **Times** are microseconds since the recording began, each record's a delta from the one before,
  so they never go back.
- **The stream is one-way.** The recorder is the stream's one-way player: its `Start` says so, a
  `Document` comes at least every `keyframeEvery` versions (30) and once the changesets since the
  last outweigh a document, and every `Changeset` follows on from the version before it. A
  `Document` is a keyframe.
- **The viewer.** `Display` (a rotation or resize) and `Event` (a tap on one of the document's
  actions) are the upstream messages that say what the person did; `Hello`, `Ack` and `Resync` say
  nothing about the content and are not recorded.
- **Meta** comes first: `title`, `source` (what made it), `device`, `startedAt` (ISO 8601), and
  anything else as strings.
- **Assets.** A document may name an image by URL (the simulator's are addressed by their SHA-256,
  and expire with the session). The recorder keeps each URL's bytes once, before the first version
  that names it, and a player takes a URL from the recording's assets before the network.
- **The index** lists each keyframe's time, its record's offset and its version's hash, and the
  trailer points at it from the file's end, so a player seeks without reading every record.

## Writing and reading it

Records are appended as they are made, so a recorder that stops without finishing (a crash, a
session that ended) leaves a file that plays to its last whole record; only the index is missing,
and a reader then finds the keyframes by reading through.

- `RcStreamRecorder(sink, meta, options)` (`rc-player-edit-stream`) writes one, handing `sink` each
  record's bytes as it is made: `version(micros, document)`, `asset`, `display`, `event`,
  `marker`, and `finish(micros)`, which ends the stream (`End`, done) and writes the index.
- `RcStreamRecording.read(bytes)` reads one back: its `meta`, `assets`, `markers`, `keyframes`,
  every stream message with its time (`messages`, and the downstream ones a player is fed,
  `downstream`), `durationMicros`, whether it was `complete`, and `versionAt(micros)`, the document
  shown then: the keyframe at or before it and the changesets after, each checked against its hash.

A player plays one by feeding `downstream` to its stream receiver at each message's time, as
`RcStreamPlayer` (CMP) takes a live stream; seeking starts a new receiver at a keyframe.

`RcStreamRecordingTest` records 70 versions with an image, a rotation, a tap and a marker, and
reads every version back at its time, checks that the index names each keyframe's record, plays a
file cut short to its last whole record, and refuses a file that is not a recording.

## Next

- **The simulator** records a screen: a one-way sender of the display's stream source writes to a
  file for the session, with the frames' images as assets and the viewer's taps as events, and the
  capture menu offers it beside **Save as Remote Compose**.
- **Players**: a scrubber in the web viewer and the CMP player (`RcStreamPlayer` fed from a
  recording), and Swift once its stream replay lands.
