# `.rcrec` tools

The Linux viewer's `--rcrec` commands on the demo recording they ship with
(`remote-compose-player --rcrec demo`): nine seconds of a shop screen in which someone taps **Add**,
drags the list, adds a second coffee, taps **Checkout** on a dialog that opens over the screen (a
track of its own, with bounds and `z`), waits three seconds, searches for "decaf" (typed text,
withheld) and presses Back. A dot runs along the foot of the shop's bar, a roast in progress: an
expression of the document's own animation clock, two seconds a lap.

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
- `demo-slowmo.gif`: `--rcrec slowmo demo.rcrec … 0.5 1 4` (the first tap, half a second, four
  times slower: the recording 1.5 s longer), a `label` saying so, then `trim … 0.3 3`. The roast
  dot slows with it: the edit writes the recording's `speed` meta, and the player runs the shop's
  animation clock at a quarter speed there.
- `demo-slowmo-animation.png`: the slowed recording's bar at 0.5 s to 2.5 s, the slowed window,
  drawn as before (its `speed` meta renamed, so a player does not see it: the dot keeps its 160
  px/s and laps) and as now (40 px/s, a quarter of a lap in the window, as in the source's 0.5 s).
- `demo-split-dialog.png`: `--rcrec split demo.rcrec parts`, the dialog's recording on its own: its
  1.5 s on screen at its own 300×220, with the `Event` its Checkout sent.
- `demo-concat-sheet.png`: `--rcrec concat joined.rcrec parts/track-2-added-to-cart.rcrec demo.rcrec
  --gap 0.3`: the dialog alone, a 0.3 s gap, then the whole demo, 11.4 s in all.

The commands and the annotations are in
[`docs/design/RC_STREAM_RECORDING.md`](../../docs/design/RC_STREAM_RECORDING.md#tools); the pinning
tests are `RcStreamRecordingEditsTest` and `RcRecordingCommandsTest`.

![sheet](demo-sheet.png)
![overlays](demo-overlays.png)
![video](demo-annotated.gif)
![slow motion](demo-slowmo.gif)
![slow motion's animation, before and after](demo-slowmo-animation.png)
![split](demo-split-dialog.png)
![concat](demo-concat-sheet.png)
