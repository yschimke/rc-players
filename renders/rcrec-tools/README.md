# `.rcrec` tools

The Linux viewer's `--rcrec` commands on the demo recording they ship with
(`remote-compose-player --rcrec demo`): nine seconds of a shop screen in which someone taps **Add**,
drags the list, adds a second coffee, taps **Checkout** on a dialog that opens over the screen (a
track of its own, with bounds and `z`), waits three seconds, searches for "decaf" (typed text,
withheld) and presses Back.

- `demo.rcrec`: the recording as `--rcrec demo` writes it.
- `demo-sheet.png`: `--rcrec sheet demo.rcrec demo-sheet.png --frames 12 --width 180`, twelve frames
  spread over it with the default overlays: a ring where a pointer went down or up, a dot and trail
  while it is held, key and typed-text toasts (the typed keys show as withheld), marker chapters.
- `demo-overlays.png`: four `--rcrec frame`s of the annotated recording: the drag at 1.75 s with
  its trail; a `highlight` spotlight on the first **Add** at 0.8 s; an `arrow` at the dialog's
  **Checkout** at 3.3 s; and the tap on it at 4.15 s, with the `Event` it sent (`⚡ Action 7`) as a
  toast and `--timecode`. A `blur` hides the cart badge throughout.
- `demo-annotated.rcrec`, `demo-annotated.gif`: that recording after `--rcrec annotate` (four
  notes and a marker) and `--rcrec squeeze … 0.6`, which cuts every wait longer than 0.6 s down to
  0.6 s (9.6 s to 7.06 s), then `--rcrec video … demo-annotated.gif --scale 0.5 --fps 12`.
  `demo-annotated.txt` is its `--rcrec info`.

The commands and the annotations are in
[`docs/design/RC_STREAM_RECORDING.md`](../../docs/design/RC_STREAM_RECORDING.md#tools); the pinning
tests are `RcStreamRecordingEditsTest` and `RcRecordingCommandsTest`.

![sheet](demo-sheet.png)
![overlays](demo-overlays.png)
![video](demo-annotated.gif)
