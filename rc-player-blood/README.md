# `rc-player-blood`

An experimental [Remote Compose](https://developer.android.com/jetpack/androidx/releases/compose-remote) (`.rc`) binary document decoder, layout/expression runtime, and pure-Blood 2D software rasterizer implemented in the **Blood** programming language (`v0.0.25`).

Built as an idiomatic showcase of Blood's type system, capability boundaries, typed algebraic effects, linear resources, design-by-contract, property-based testing, and built-in formal model checking against real `.rc` fixtures in this repository.

## Workspace Architecture & Capability Boundaries

The workspace ([`workspace.blood`](workspace.blood)) splits into three packages with explicit OS capability isolation:

| Package | Path | Declared `caps` | Responsibility |
| --- | --- | --- | --- |
| `rc_core` | [`core/`](core/package.blood) | `[]` (pure) | Wire codec, NaN-boxed `FloatWord`, refinement types, `.rc` AST/IR, LOOM expansion, RPN float/int/color/text evaluators, measure/layout engine, typed effect services & composable middleware, linear guards, ASCII renderer, JSON summary, unit/property/formal tests |
| `rc_raster` | [`raster/`](raster/package.blood) | `[]` (pure) | Pure-Blood 2D CPU rasterizer (matrices, clips, Porter-Duff SrcOver, linear/radial/sweep gradients, SDF antialiased primitives, vector paths, 8x8 bitmap & Ahem fonts, `image.decode` bitmap blit, `image.png_encode`), `RasterCanvas` effect layer, raster tests |
| `rc_player_blood` | [`cli/`](cli/package.blood) | `[.Fs, .Stdio, .Env, .Clock]` | Native CLI frontend (`--dump`, `--json`, `--ascii`, `--render-png`, `--verify-all`) wiring OS I/O into the pure libraries |

Neither `rc_core` nor `rc_raster` can touch the filesystem, environment, stdout, or wall-clock; all side effects flow through typed algebraic effect services.

## Blood Features Showcased

| Blood Feature | Where Used | Concrete Symbols |
| --- | --- | --- |
| **Refinement types** | [`core/wire.blood`](core/wire.blood) | `PositiveDim`, `CanvasDim` (`1..=8192`), `UnitFloat` (`0.0..=1.0`), `ValidOpcode` |
| **Design-by-contract** | [`core/wire.blood`](core/wire.blood), [`core/expr.blood`](core/expr.blood), [`core/runtime.blood`](core/runtime.blood), [`raster/framebuffer.blood`](raster/framebuffer.blood) | `requires` / `ensures` preconditions & postconditions on `WireReader`, `JavaRandom.next_bits`, `measure_node`, and `Framebuffer` |
| **Typed algebraic effects & composable middleware** | [`core/effects.blood`](core/effects.blood), [`raster/canvas.blood`](raster/canvas.blood) | `service RcClock`, `RcHost`, `RcTextMeasurer`, `RcCanvas`; wrapping middleware `RcHost.Tracing` over `RcHost.Recording`, and `RcCanvas.Auditor` over `RcCanvas.Null` / `RcCanvas.Recorder` / `RcCanvas.Ascii` / `RasterCanvas` |
| **Linear resources + `defer`** | [`core/effects.blood`](core/effects.blood), [`core/runtime.blood`](core/runtime.blood) | `linear struct MatrixGuard` & `linear struct ClipGuard` consumed via `defer guard.release()` so canvas matrix/clip stacks cannot leak across early returns |
| **Explicit wrapping arithmetic (`@overflow(wrap)`)** | [`core/expr.blood`](core/expr.blood) | `JavaRandom.next_bits` (48-bit LCG matching `java.util.Random`) and `eval_int_expr` (32-bit wrapping RPN integer ops) |
| **Allocation budget (`@budget(max_heap_allocs: 0)`)** | [`core/core_tests.blood`](core/core_tests.blood) | Zero-heap-allocation hot-path kernel verifying `FloatWord` NaN-tagging, `half_to_float`, and `JavaRandom` stepping |
| **Structural JSON derivation (`@derive(std.Json)`)** | [`core/model.blood`](core/model.blood), [`core/effects.blood`](core/effects.blood), [`cli/main.blood`](cli/main.blood) | `DocSummaryJson`, `VerifyFileResultJson`, `CanvasAuditStats`, `VerifyBatchJson` |
| **Property-based testing (`verify.property`)** | [`core/core_tests.blood`](core/core_tests.blood) | `FloatWord` round-trip, arbitrary byte-stream decoder fuzzing (no panics), truncated valid document fuzzing |
| **Exhaustive finite-state model checking (`verify`)** | [`core/core_tests.blood`](core/core_tests.blood) | `PlayerSpecModel` (`verify.Model`, `verify.Named`), `RealPlayerSut` (`verify.Sut`), `explore` (BFS state-space invariants), `conform` (spec-to-real-`RcRuntime` conformance), and `verify.breaks` mutant detection |

## Building & Running

Requires Blood `v0.0.25` (with `clang` / `lld` on `PATH` for native builds and native tests).

```bash
cd rc-player-blood

# Typecheck all packages
blood check --all-errors

# Run the full test suite (14 tests: unit, property, @budget, formal model checking, raster/PNG round-trip)
blood test --engine native
# Default auto-routed test runner also passes all 14 tests:
blood test

# Static lint check
blood lint

# Compile the standalone native CLI binary
blood build rc_player_blood.main -o /tmp/rc-player-blood
```

### CLI Usage

```bash
# Inspect document structure and metadata
/tmp/rc-player-blood ../renders/swift-creation/card.rc --dump
/tmp/rc-player-blood ../renders/swift-creation/card.rc --json

# Render to terminal ASCII art with stack-balance audit
/tmp/rc-player-blood ../renders/swift-creation/card.rc --ascii --cols 72 --rows 24

# Render to PNG via the pure-Blood 2D rasterizer + RcCanvas.Auditor
/tmp/rc-player-blood ../renders/swift-creation/card.rc --render-png /tmp/card.png
/tmp/rc-player-blood ../renders/swift-creation/apple/widget-medium.rc --render-png /tmp/widget.png
/tmp/rc-player-blood ../rc-player/compose/src/jvmTest/resources/rc-fixtures/PressureGaugeCanvasContent-500x500.rc --render-png /tmp/gauge.png

# Verify every committed .rc fixture in the repository (decode + layout + render + matrix/clip balance)
/tmp/rc-player-blood --verify-all $(find ../renders ../rc-player -name '*.rc' | sort)
```

## Verification Summary

- **`blood check --all-errors`**: passes cleanly.
- **`blood test --engine native` & `blood test`**: **14/14 passed** (0 failed, 0 skipped, 0 refused).
- **`blood test --engine vm`**: **9/14 passed**, 5 refused with `host effects require native execution` (the 5 tests that install `std.sync.Mutex`-backed effect layers such as `RcCanvas.Auditor`, `RcHost.Recording`, and `RasterCanvas`, since `std.sync.Mutex` relies on OS threads/mutexes).
- **Real `.rc` corpus (`--verify-all`)**: **59/59 passed, 0 failed** across every committed `.rc` fixture under `renders/` and `rc-player/` (including `cadence-headphone-0.1.19.rc` with 3,015 ops, `apple/controls.rc` with 1,109 ops and 133 layout boxes, `rc3d-depth-scene.rc`, and all Swift/TypeScript/Material fixtures), all completing with balanced matrix and clip stacks (`matrix_depth == 0`, `clip_depth == 0`, zero underflows).
- **Visual raster checks**: rendered and visually inspected `card.rc`, `border.rc`, `background.rc`, `apple/widget-medium.rc`, and `PressureGaugeCanvasContent-500x500.rc`.

## Conformance (`rc-conformance`)

`rc-player-blood` is wired into `:rc-conformance` via `BloodEngine` (`rc-conformance/src/test/kotlin/ee/schimke/composeai/rcconformance/engine/BloodEngine.kt`) and the native CLI's `--conformance-daemon` / `--conformance-batch` JSON protocol (`cli/conformance.blood`).

### Running the Conformance Suite

```bash
# 1. Build the native Blood player binary
cd rc-player-blood
blood build rc_player_blood.main -o build/rc-player-blood

# 2. Run the full 413-gold conformance suite against an external rc-conformance-spec checkout
cd ..
./gradlew :rc-conformance:conformance \
  -Prc.player=blood \
  -Prc.specDir=/path/to/compose/remote/specification/conformance \
  -Prc.bloodPlayer=rc-player-blood/build/rc-player-blood
```

Gradle writes the generated report to `rc-conformance/build/conformance/scorecard.md`. If `-Prc.bloodPlayer` is omitted, `BloodEngine` looks for `rc-player-blood/build/rc-player-blood` (or `RC_BLOOD_PLAYER`).

### Before / After Scorecard Progression (413 Golds)

| Milestone | Core (403) | Extended (10) | All Scored (413) | Highlights |
| --- | ---: | ---: | ---: | --- |
| Baseline (initial harness wiring) | 238 (59.1%) | 0 (0.0%) | **238 / 413 (57.6%)** | First end-to-end daemon run across all 413 golds |
| Wave 1 (ops/probes, clock/theme, layout fixes) | 299 (74.2%) | 0 (0.0%) | **299 / 413 (72.4%)** | +61 golds: wall-clock/theme injection, `ops:*`, `draw_log`, `records:*`, `float_array`, `Ahem` metrics, layout alignment/constraints |
| Wave 2 (LOOM expansion, branches, host actions, animations, color/text ops) | 318 (78.9%) | 8 (80.0%) | **326 / 413 (78.9%)** | +27 golds: LOOM `IncludeReferencedOperations` / `MacroCall` ID remapping, `trace:branches`, `trace:host_actions`, color expressions/attributes, text/float formatting, RPN array/easing ops |
| Wave 3 (macro body folding, anchored text runs) | 323 (80.1%) | 10 (100.0%) | **333 / 413 (80.6%)** | +7 golds (+95 total): empty-body `OP_MACRO_DEFINE` folding (`loom` 10/10, Extended 100%) and `DrawTextAnchored` `records:anchor_runs` / `relation:anchor_runs` |

Final run stats: **0 errored**, **0 skipped**, **0 suspicious**; `PROBE_NOT_IMPLEMENTED` accounts for 1.4% of diffs (particles, matrix math ops, and text-on-path glyph runs).

### Per-Subsystem Results (Final)

| Subsystem | Golds | Passed | Pass Rate |
| --- | ---: | ---: | ---: |
| `animationspec` | 11 | 11 | 100.0% |
| `colortheme` | 10 | 10 | 100.0% |
| `conditionals` | 10 | 10 | 100.0% |
| `dataoperations` | 10 | 10 | 100.0% |
| `expressions` | 16 | 16 | 100.0% |
| `loom` | 10 | 10 | 100.0% |
| `pathoperations` | 10 | 10 | 100.0% |
| `scheduling` | 10 | 10 | 100.0% |
| `semantics` | 10 | 10 | 100.0% |
| `textoperations` | 11 | 11 | 100.0% |
| `wire` | 10 | 10 | 100.0% |
| `interactivity` | 13 | 12 | 92.3% |
| `clock` | 10 | 9 | 90.0% |
| `shaders` | 10 | 9 | 90.0% |
| `layout` | 183 | 153 | 83.6% |
| `matrixmath` | 11 | 8 | 72.7% |
| `canvas` | 13 | 9 | 69.2% |
| `lean_oracles` | 45 | 13 | 28.9% |
| `particles` | 10 | 2 | 20.0% |

### Known Remaining Gaps (80 Failing Golds)

- **Layout & state transition animations (`layout`, `lean_oracles`)**: animated bounds/offset/measure interpolation, `StateLayout` cross-state visibility & shared-element transitions, bounce/overshoot easing curves, and visibility animation reversal.
- **Scroll, drag & marquee physics (`layout`, `lean_oracles`)**: `ScrollModifier` drag/fling decay (`scroll_x` / `scroll_y`), `MarqueeModifier` ticker offsets, touch down/up press state, and multi-click / hit-test z-order & modifier chains.
- **`CoreText` wrapping & autosize (`layout`)**: multi-line word wrapping, ellipsis overflow height, and min/max-clamped autosize font fitting.
- **Advanced layout oracles (`lean_oracles`)**: non-1.0 display density scaling, `Flow` / `FitBox` / intrinsic query chains, and nested collapsible layout edge cases.
- **Particle systems (`particles`, 8 golds)**: particle emitter physics simulation (seeding, gravity, drag, bounce, lifetime, restart thresholds) and the `particles` observation probe.
- **Matrix math ops (`matrixmath`, 3 golds)**: `MatrixConstant` (3x3 / 4x4), `MatrixExpression` composition, and `MatrixVectorMath` affine/perspective transforms.
- **Text on path / circle (`canvas`, 2 golds)**: glyph-by-glyph placement along paths (`records:glyph_runs` and `ops:total_glyphs`).
- **Raster-only diffs (`canvas`, `clock`, `interactivity`, `shaders`)**: AGSL shader rasterization, slider touch-expression visuals, and software bitmap-font / antialiasing differences versus Skia.

## Blood `v0.0.25` Observations & Current Scope

- **Native vs. VM test execution**: Pure tests (including `verify.property` and `@budget(max_heap_allocs: 0)`) execute on both the bytecode VM and native backend. Layers backed by `std.sync.Mutex` require native execution (`blood test --engine native` or default auto-routed `blood test`).
- **Entry point return type**: `blood build` requires `main()` to return `()` or `u8` (not `i32`).
- **Refinement checks**: `Refinement.check(v)` returns `Option<T>` (`.Some` / `.None`), not `Result`.
- **Map view ownership**: Reading owned values out of `Map.get_view(...)` uses `.to_owned()` rather than `.clone()`.
- **Strings**: `str` has no `+` concatenation operator; string interpolation (`"$a$b"`) or `std.bytes.Bytes` is used instead.
- **Rasterizer scope**: Text uses an embedded 8x8 bitmap font (ASCII + common symbols `°`, `•`, `↑`, `→`, `↓`) plus an `Ahem` square-glyph mode rather than TrueType/HarfBuzz shaping; 3D scenes (`rc3d-*`) decode and pass layout/render auditing without full software 3D rasterization.
