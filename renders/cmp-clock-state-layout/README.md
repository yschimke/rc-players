# Clock-driven StateLayout index

A `StateLayout` whose index is written by a top-level `FloatExpression` over `ANIMATION_TIME`:
refract's baked crossfade switch, `min(floor(animTime * 6), 1)`. Branch 0 is red and branch 1 is
blue; both use a 300 ms fade. The strips are taken from an `ImageComposeScene` stepped one frame at a
time at 60 fps (16.67 ms). Frames, left to right: 0, 8, 10, 12, 14, 16, 20, 119. The index becomes 1
at frame 10 (1/6 s).

- `before.png`: every frame stays red. The index holds at 0 for its first ten frames, so the State
  node is skipped on recomposition and never reads its index again. The expression's clock read
  goes unnoted, and the player stops asking for frames after `QUIET_FRAMES_BEFORE_IDLE`.
- `after.png`: the State node follows the frame time while its index is continuously driven. It
  switches at frame 10 and cross-fades to blue.

The pinning test is `RcClockDrivenStateLayoutTest`.
