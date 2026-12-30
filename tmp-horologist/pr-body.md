<!-- claude-projects-attribution: {"github_login":"yschimke"} -->
_Requested by **Yuri** · [project thread](https://claude.ai/code/project/chan_01NcusynJcNPJq6tdCFnJSXf?thread=cmsg_01NcusynJcNPJq6tdCFnJSXfPzbHoPgmmxggAZ8uk7NzXU)_

#### WHAT

In `remotecompose/lottie`, a track matte that is one opaque, unrotated rectangle is now recorded as a clip instead of two offscreen bitmaps.

#### WHY

Every matte allocates two bitmaps the size of the animation. Exported icons often use a plain rectangle as the matte, only to cut a shape at an edge. All the mattes in the module's own `volume_up`, `volume_down`, `mute_to_unmute`, `unmute_to_mute` and `next` samples are like that. The first four record six 240x240 bitmaps each.

Before and after, for those five:

| Sample | Offscreen bitmaps | Document size, bytes |
| --- | --- | --- |
| `mute_to_unmute` | 6 → 0 | 11,861 → 10,068 |
| `unmute_to_mute` | 6 → 0 | 12,972 → 11,214 |
| `volume_up` | 6 → 0 | 10,756 → 8,963 |
| `volume_down` | 6 → 0 | 11,792 → 10,034 |
| `next` | 2 → 0 | 16,324 → 15,854 |

This matters most on small devices. In an ESP32-S3 simulator with a Rust player, a typical frame of `volume_up` went from about 150 ms to 34 ms, and it no longer needed 1 MB of bitmap memory.

The other samples in `res/raw` record exactly the same bytes as before. Drawn on the desktop with another Compose player, frames of the five sampled before and after differ in at most 1.5% of pixels.

#### HOW

- `MatteContext.asRectClip` recognises the matte: alpha mode, one static `rc` without rounding or one rectangular `sh`, a fully opaque fill, no rotation or skew, a constant scale that isn't zero, and visible for at least as long as its target. The matte's position can be animated, as in `next`.
- Anything else keeps the bitmaps: inverted, see-through, rounded or rotated mattes, mattes with masks, targets with masks or a blend mode, and targets inside another effect, which draw into that effect's bitmap.
- The clip is the one that precomps already used, moved into `RemoteModifier.clipToRect`.

`MatteRectClipTest` covers what is and isn't clipped, and that no bitmap is recorded. The existing pixel tests in `RemainingCompositingRegressionTest` cover how it looks, and pass.

`OffsetTopologyTest.polygonPointCount` and `TwistRegressionTest.animatedGeometryUpdatesDistancesAtPlayback` fail on my Linux machine, with and without this change. The other tests in the module pass.

I haven't updated any screenshots, or tried this on a watch.

#### Checklist :clipboard:
- [x] Add explicit visibility modifier and explicit return types for public declarations (nothing public changes)
- [x] Run spotless check (`ktfmtCheck` for the module)
- [x] Run tests
- [x] Update metalava's signature text files (no API change)

🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_017xSuvoL8TooKe8VeBY6qU3
