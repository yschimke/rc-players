# `rc-player-rattle`

A prototype [Remote Compose](https://developer.android.com/jetpack/androidx/releases/compose-remote) (`.rc`) wire decoder, expression evaluator, layout engine, and SIMD software rasterizer written in **[Rattle](https://github.com/anthropics/rattle)** — Anthropic's formally verified, memory-safe, linear-typed systems language.

## Architecture

The workspace is structured as four Rattle crates (`zero unsafe`, `zero axioms` across all crates):

```
rc-player-rattle/
├── crates/
│   ├── rc_wire/     # #![total], formally verified (contracts + theorem + typing)
│   │                # WireCursor, FloatWord NaN-boxing, linear ContainerGuard,
│   │                # BoundsRect, ArgbColor, full opcode & wire constant tables.
│   ├── rc_eval/     # #![total], formally verified (contracts + theorem + typing)
│   │                # Int & Float RPN evaluators (MaybeNan<f32>), JavaRandom,
│   │                # ARGB/HSV color expressions, AxisConstraints, named trait impls
│   │                # (ByZIndex, ByCollapsiblePriority, Reversed<I>, #[keyed_by(RcRank)]).
│   ├── rc_raster/   # #![total], formally verified (contracts + theorem + typing)
│   │                # Bounded Framebuffer, portable Simd<u32, 8> Porter-Duff alpha
│   │                # blending & fill spans, linear CanvasSaveToken, AA SDF shapes,
│   │                # 5x7 bitmap font, linear typestate PNG encoder.
│   └── rc_player/   # Native x86-64 Linux CLI binary (compiled via `rattle build --unproved`)
│                    # Full .rc document decoder, multi-pass runtime evaluator,
│                    # Column/Row/Box/Collapsible/State layout engine, canvas renderer,
│                    # --self-test, --dump, --render, --batch-verify.
├── scripts/
│   ├── build.sh        # Builds native binary /tmp/rattle-build/rc-player-rattle
│   ├── prove-crate.sh  # Runs rattle interface -> contracts -> theorem -> typing
│   └── prove-all.sh    # Proves rc_wire, rc_eval, rc_raster + negative proof test
├── MODULE.bazel
├── BUILD.bazel
└── .bazelversion
```

## Rattle Language Features Showcased

| Rattle Feature | Where Used | What It Guarantees |
|---|---|---|
| **`#![total]` + AnTT `requires`/`ensures` proofs** | `rc_wire`, `rc_eval`, `rc_raster` (`specs/*.antt`, `proofs/*.antt`) | Machine-checked termination, panic-freedom, bounds safety, and functional postconditions checked by `rattle contracts`, `rattle theorem`, and `rattle typing`. |
| **Ghost `invariant` blocks & `Model`** | `WireCursor` (`offset ≤ len`), `ContainerStack` (`depth ≤ 64`), `BoundsRect` (`left ≤ right × top ≤ bottom`), `RpnStack` (`len ≤ 64`), `AxisConstraints` (`min ≤ max`), `Framebuffer` (`1 ≤ w,h ≤ 4096 × pixels.len ≡ w*h`), `Canvas` (`depth ≤ 64`) | Structural invariants are enforced statically on every mutation and exposed to callers without runtime checks. |
| **Linear types by default (no `Drop`)** | `ContainerGuard` (`rc_wire/src/lib.rt`), `CanvasSaveToken` (`rc_raster/src/lib.rt`), `PngStarted -> PngHeaderWritten -> PngDataWritten` (`rc_raster/src/png.rt`), `Vec<CanvasSaveToken>::destroy_empty()` (`rc_player/src/render.rt`) | Unclosed wire containers, mismatched canvas `save`/`restore` pairs, out-of-order PNG chunk emission, and leaked `Vec<CanvasSaveToken>` handles fail at compile time. |
| **Explicit `MaybeNan<f32>` vs non-NaN `f32`** | `eval_float_rpn` & `sanitize_maybe_nan` (`rc_eval/src/lib.rt`), `Canvas` SDF geometry (`rc_raster/src/lib.rt`), `measure_text_px` (`rc_raster/src/font.rt`) | IEEE-754 floating-point operations that may produce `NaN` are isolated in `MaybeNan<f32>`; NaN cannot silently leak into layout coordinates or pixel indices. |
| **Named trait impls + `#[keyed_by(...)]`** | `RcRank`, `named impl ByZIndex`, `named impl ByCollapsiblePriority`, `named impl Reversed<I>`, `#[keyed_by(RcRank)] struct RankedPair<T, impl I: RcRank<T>>` (`rc_eval/src/lib.rt`), used in `layout.rt` | The same `ChildLayoutMeta` type is sorted by ascending z-index for paint order (`ByZIndex`) and descending priority for collapsible rows/columns (`Reversed<ByCollapsiblePriority>`), while `RankedPair` carries the ordering impl in its type. |
| **First-class portable `Simd<T, N>`** | `u32x8 = Simd<u32, 8>` in `rc_raster/src/simd_ops.rt` (`blend_argb_over_x8`, `fill_span_simd`, `blend_span_over_simd`, `scale_alpha_x8`) | Portable 8-lane SIMD Porter-Duff `SrcOver` compositing inside a `#![total]`, zero-`unsafe` proved crate, verified bit-exact against scalar blending across all 256 alpha values × 8 lanes. |
| **Checked & explicit arithmetic** | `WireCursor`, `FloatWord`, `eval_int_rpn`, `adler32_update`, `crc32_update` | Zero integer overflow panics or out-of-bounds slice accesses across verified decoders, evaluators, and rasterizers. |

## Verification Scope (Honest Summary)

- **Formally verified (`interface` + `contracts` + `theorem` + `typing`)**:
  - `rc_wire` (`#![total]`, 0 `unsafe`, 0 axioms)
  - `rc_eval` (`#![total]`, 0 `unsafe`, 0 axioms)
  - `rc_raster` (`#![total]`, 0 `unsafe`, 0 axioms)
  - Plus a **negative proof test** in `scripts/prove-all.sh` that injects an off-by-one mutation into a copy of `WireCursor::read_u32_be` (`+4` -> `+3`) and asserts `rattle theorem` rejects it with a non-zero exit code.
- **Compiled natively without proofs (`rattle build --unproved`)**:
  - `rc_player` (CLI, full 100+ opcode stream dispatcher, layout tree, and CLI file I/O) compiles and links against `rc_wire`, `rc_eval`, `rc_raster`, and the prebuilt Rattle standard library into a standalone x86-64 Linux ELF binary. Because `rattle build --unproved` is used for linking the binary, the binary itself is not covered by a whole-program linked proof theorem (Rattle prints `note: this build checks no proof, so no theorem covers it`). Its core invariants and algorithms live in the three formally proved crates above and are exercised end-to-end by `--self-test` and real `.rc` corpus runs.

## Verified Corpus Results

Tested against real `.rc` documents committed in this repository:

- **`--self-test`**: `25 passed, 0 failed` (covers `WireCursor`, `FloatWord` NaN-boxing, linear `ContainerGuard`, `BoundsRect`, `eval_int_rpn`, `eval_float_rpn`, `MaybeNan<f32>`, `interpolate_argb`, `hsv_to_argb`, `AxisConstraints`, named impls `ByZIndex` + `Reversed<ByCollapsiblePriority>` + `#[keyed_by(RcRank)]` `RankedPair`, exhaustive 256×8 SIMD vs scalar `blend_argb_over` bit-exact equivalence, linear `CanvasSaveToken`, and linear typestate PNG encoding).
- **`--batch-verify renders/swift-creation`**: **22/22 passed (0 failed)**, 49 distinct opcodes exercised (including `card.rc`, `border.rc`, `background.rc`, `hierarchical.rc`, `int-text.rc`, `state.rc`, `spacer-row.rc`, `floats-18.rc`, `floats-27.rc`, `scroll-*.rc`, `carousel*.rc`, and all 5 `apple/*.rc` widgets/controls).
- **`--batch-verify scripts/rc-catalog-corpus/corpus`**: **701/701 passed (0 failed)**, 58 distinct opcodes exercised across the full Material 3 / Wear OS Remote Compose catalog corpus.

## Conformance Suite (`:rc-conformance`)

`rc-player-rattle` is wired into the repository's `:rc-conformance` harness via [`RattleEngine`](../rc-conformance/src/test/kotlin/ee/schimke/composeai/rcconformance/engine/RattleEngine.kt), which launches the native binary in `--conformance-daemon` mode and exchanges newline-delimited protocol commands over stdin/stdout (supports multi-frame timelines, theme/viewport resets, touch/click/long-press/double-click dispatch, Ahem text metrics mode, variable/color/text/tree/branch/host-action probes, and optional PNG raster output).

### Running Conformance

```bash
# Build the native binary first
rc-player-rattle/scripts/build.sh /tmp/rattle-build/rc-player-rattle

# Run the external AndroidX conformance corpus against rattle
./gradlew :rc-conformance:conformance --max-workers=4 --console=plain \
  -Prc.player=rattle \
  -Prc.specDir=/path/to/compose/remote/specification/conformance \
  -Prc.rattlePlayer=/tmp/rattle-build/rc-player-rattle
```

`rc.rattlePlayer` defaults to `/tmp/rattle-build/rc-player-rattle` if omitted (or `RC_RATTLE_PLAYER` in the environment). Reports are written to `rc-conformance/build/conformance/scorecard.md` and `conformance-results.json`.

### Scorecard (413-Gold External AndroidX Corpus)

| Profile | Golds | Passed | Pass Rate |
| --- | ---: | ---: | ---: |
| Core profile | 403 | 304 | 75.4% |
| Extended profile | 10 | 8 | 80.0% |
| **All scored** | **413** | **312** | **75.5%** |

`0` skipped, `0` errored during loading or playback. Progression across integration & fix passes: `237/413` (57.4% initial wire-up) → `264/413` (63.9%, layout & decoder) → `295/413` (71.4%, clock/text/data/color/probes) → `306/413` (74.1%, hit-testing & conditional branches) → **`312/413` (75.5%)**.

| Subsystem | Golds | Passed | Pass Rate |
| --- | ---: | ---: | ---: |
| `animationspec` | 11 | 11 | 100.0% |
| `colortheme` | 10 | 10 | 100.0% |
| `conditionals` | 10 | 10 | 100.0% |
| `dataoperations` | 10 | 10 | 100.0% |
| `expressions` | 16 | 16 | 100.0% |
| `interactivity` | 13 | 13 | 100.0% |
| `pathoperations` | 10 | 10 | 100.0% |
| `scheduling` | 10 | 10 | 100.0% |
| `semantics` | 10 | 10 | 100.0% |
| `textoperations` | 11 | 11 | 100.0% |
| `shaders` | 10 | 9 | 90.0% |
| `wire` | 10 | 9 | 90.0% |
| `layout` | 183 | 147 | 80.3% |
| `clock` | 10 | 8 | 80.0% |
| `matrixmath` | 11 | 7 | 63.6% |
| `loom` | 10 | 4 | 40.0% |
| `canvas` | 13 | 4 | 30.8% |
| `lean_oracles` | 45 | 13 | 28.9% |
| `particles` | 10 | 0 | 0.0% |

## Building, Proving, and Running

Requires a Linux x86-64 Rattle toolchain (pinned commit `3237c14` of `anthropics/rattle` or compatible prebuilt bundle) and, for formal verification, the checked AnTT logic + stdlib `.contracts` cache.

```bash
# 1. Formally verify rc_wire, rc_eval, rc_raster + negative proof test
rc-player-rattle/scripts/prove-all.sh

# 2. Build the standalone native CLI binary
rc-player-rattle/scripts/build.sh /tmp/rattle-build/rc-player-rattle

# 3. Run built-in unit & SIMD equivalence self-tests
/tmp/rattle-build/rc-player-rattle --self-test

# 4. Inspect a document tree
/tmp/rattle-build/rc-player-rattle --dump renders/swift-creation/card.rc

# 5. Render a .rc document to PNG
/tmp/rattle-build/rc-player-rattle --render renders/swift-creation/card.rc /tmp/card.png
/tmp/rattle-build/rc-player-rattle --render renders/swift-creation/apple/widget-medium.rc /tmp/widget.png --time 31980

# 6. Batch-verify every .rc file in a directory (decode + eval + layout + raster + PNG)
/tmp/rattle-build/rc-player-rattle --batch-verify renders/swift-creation
/tmp/rattle-build/rc-player-rattle --batch-verify scripts/rc-catalog-corpus/corpus
```

## Known Limitations & Caveats

- **Typography**: Uses an embedded, formally verified 5×7 ASCII bitmap font (`rc_raster/src/font.rt`, plus Ahem square-block metrics when requested by conformance) rather than system TrueType/OpenType shaping. Non-ASCII glyphs (such as `°` U+00B0) fall back to `?`, and pixel metrics differ from Compose JVM's HarfBuzz/Skia typography.
- **Unimplemented subsystems**: Particle simulation (`particles`), 3D mesh/camera pipeline ops, Loom macro/loop expansion and referenced-operation replay, matrix/vector expression ops, scroll physics and scrollable-container sizing, animated layout-bound interpolation across frames, `CoreText` autosizing, and canvas text-on-path/anchored-pan trace records are not yet implemented.
- **Rasterizer scope**: Software CPU rasterizer supporting AA rectangles, rounded rectangles, circles, ovals, arcs, lines, polyline/quadratic/cubic path approximation, clip rects/round-rects, affine transforms, and raw ARGB/RGBA bitmaps. Compressed PNG/JPEG embedded `BITMAP_DATA` decoding and AGSL runtime shaders remain simplified.
- **PNG compression**: Emits valid, uncompressed (stored-block) RFC 1950 zlib + RFC 2083 PNG files with formally proved CRC32 and Adler-32 checksums (deterministic and fast, larger on disk than DEFLATE-compressed PNGs).
- **Toolchain maturity**: Rattle is an experimental language whose compiler and Bazel rules are evolving rapidly; `scripts/prove-crate.sh` and `scripts/build.sh` invoke the `rattle` CLI directly so verification works without requiring a full upstream Bazel build of `anthropics/rattle`.

