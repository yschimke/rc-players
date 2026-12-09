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
         | 0x85 Input    u8 kind, its fields (below)
         | 0x86 Annotation u8 kind, varint duration, f32 x, y, width, height, u32 color, string text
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
  own without one; and `z`, larger on top where they overlap. The recording's `viewport`, also
  `left,top,width,height` in its pixels, is the part a player shows: a crop that leaves every
  document whole. Its `speed`, as `from,to,rate;…` in its times, lists the stretches whose
  documents' animations run at `rate` times their own speed (an edit that slowed or sped up part
  of the recording writes it): a player gives each document, as its animation time, the time since
  its track's first version with each such stretch counted at its rate. Without it every animation
  runs at its own speed. Anything else as strings.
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
- **Annotations** are notes drawn over the recording for a while: from their record's time for
  `duration` microseconds, a box (1), a spotlight that dims everything else (2, `highlight`), an
  arrow from (`x`, `y`) by (`width`, `height`) (3), a caption at (`x`, `y`) (4, `label`), or the area
  pixelated (5, `blur`), with an optional caption `text` and an ARGB `color`. On a document's track
  they are in its coordinates and move with it, and go when it ends; on track 0, in the
  recording's pixels. Like input, they change nothing a player shows of the documents: a player
  draws them over the documents or skips them, and a reader skips a kind it does not know. A
  `blur` hides what is under it in what a player draws; the document's own bytes still hold it.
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

`RcStreamRecording.edit { … }` writes a new recording from one: `trim(from, to)` keeps a window,
each document shown at its start opening there with the version it showed (a keyframe);
`speed(from, to, rate)` plays a window at `rate` times its speed (0.25 a four-times-slower
replay, 3 a fast-forward), everything after it moved on, the documents' versions, input and notes
spread with it, and the new recording's `speed` meta says so, so their own animations slow
with it (a slowed stretch of a recording that was slowed already is slower still);
`onlyTrack(id)` keeps one document as a recording of its own, without its `bounds` and `z` and
without what is in the recording's pixels (input to no document, the recording's notes and
viewport); `squeezeIdle(maxGap)` cuts every stretch longer than `maxGap` in which nothing is recorded (no
version, input, marker or note) down to it, which also shortens a long pause in which the person
was reading; `withholdText()` and `dropInput()` redact what the person did; `crop(…)` sets the
viewport; and `marker` and `annotate` add to it. A document that ends where the window does is
left shown to the end rather than ended, so the last frame is not empty.
`RcStreamRecording.concat(recordings, gap) { … }` joins recordings one after another, each starting
`gap` after the one before ends; a document still shown at the end of its recording is ended there,
so it does not stay over the next; the tracks are numbered on, the assets are all of theirs (two
that hold different bytes under one URL are refused), and the meta is the first's. Every time given is the source's, so a time read
off a player's timeline is the one to give whatever else the edit does. The documents' versions are
recorded again, so the new file's keyframes, changesets and index are a recorder's own and every
version still checks against its hash. `Track.versions()` is every version of a track in one pass.
`RcStreamRecordingEditsTest` trims, squeezes, redacts, crops and annotates a recording of a screen
and a dialog and reads each back.

`RcStreamRecordingTest` records 70 versions with an image, a rotation, a tap and a marker, and
reads every version back at its time, checks that the index names each keyframe's record, plays a
file cut short to its last whole record, and refuses a file that is not a recording. It also
records a screen with a dialog that opens late and ends early and a toast that opens after it and
is never ended, and reads each document's versions back, and who is shown, at each time. And it
records a drag, a scroll, keys and text beside a document's versions, checks that the drag's moves
are thinned with its ends kept, that typed text is withheld unless kept, and that none of it
changes what is shown.

## Tools

The Linux viewer (`rc-player/desktop`) edits and draws recordings from the command line, its
`--rcrec` commands ([`renders/rcrec-tools/`](../../renders/rcrec-tools/) shows them on the demo):

| Command | What it does |
|---|---|
| `info <in>` | Its meta, each track's time on screen, versions (keyframes and changesets), input, events and notes, and its markers. |
| `demo <out>` | Writes a nine-second recording of a shop screen, a dialog over it, taps, a drag, typed text and a wait, to try the rest on. |
| `trim <in> <out> <from> [to]` | `trim`. |
| `squeeze <in> <out> <max-gap>` | `squeezeIdle`: a capture's waits cut out. |
| `slowmo <in> <out> <from> <to> [times-slower]` | `speed(from, to, 1 / times-slower)`, four times slower by default: a moment replayed. |
| `split <in> <dir> [track]` | Each document (or one) as a recording of its own, `onlyTrack` trimmed to its time on screen. |
| `concat <out> <in>… [--gap t]` | `concat`. |
| `redact <in> <out> [--drop-input]` | `withholdText`, or `dropInput`. |
| `crop <in> <out> <l,t,w,h>` | `crop`: the viewport. |
| `annotate <in> <out> --add kind=… at=… for=… rect=x,y,w,h [track=n] [color=#rrggbb] [text=…] --marker at=… text=…` | Notes and markers, any number. |
| `frame <in> <time> <out.png>` | One frame. |
| `sheet <in> <out.png> [--frames n] [--width px]` | Frames spread over it, each captioned with its time. |
| `video <in> <out.mp4\|.webm\|.gif\|dir/> [--fps n] [--scale f] [--speed f]` | A video through `ffmpeg` on the `PATH`, or PNG frames to a directory. |
| `extract <in> <time> <dir>` | Each document shown then, as a `.rc` for the viewer, `--dump` or the inspector. |

Times are `1.5`, `1.5s`, `1500ms` or `00:01.5`. `frame`, `sheet` and `video` play each document in
a headless CMP scene of its own at its bounds, its clock following the recording's (so a
document's own animations play), stack them by `z` over a dark backdrop, draw the overlays and
crop to the viewport (or `--crop`). The overlays, each turned off by its flag: input
(`--no-input`: a ring where a pointer went down or up, a dot and a trail while it is held, an arrow
for a scroll, a toast for a key or typed text, saying when it was withheld), annotations
(`--no-annotations`), the documents' `Event`s and `Display` changes as toasts (`--no-events`), the
latest marker as a chapter title (`--no-markers`), and the time (`--timecode`, off by default).
Images come from the recording's assets.

## Next

- **The simulator** records a screen: a one-way sender of the display's stream source writes to a
  file for the session, with the frames' images as assets and the viewer's taps as events, and the
  capture menu offers it beside **Save as Remote Compose**. Its windows and displays (a dialog, a
  watch beside its phone) are tracks of the one recording. The viewer's input (its control channel's taps, keys
  and rotary) goes to each track's `input`, and a replay command drives a session with it.
- **Players**: a scrubber in the web viewer and the CMP player (`RcStreamPlayer` fed from a
  recording), and Swift once its stream replay lands; each draws the input and annotations the
  way `--rcrec video` does, with markers on its timeline, and runs each document's animation clock
  at the recording's `speed`.
- **More edits**: a picture-in-picture `concat` (recordings side by side rather than one after
  another, a phone beside its watch), a transition between joined recordings, and the
  version-to-version `--diff` of a track as a log beside the video.
