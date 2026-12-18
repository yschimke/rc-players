# Golds regenerated with AndroidX's own code

This branch (`agent/regen-androidx-golds`, based on `vendor/androidx-rc-conformance` at
`802b1b31`, Gerrit 4302372 patch set 9) replaces two sets of golds:

1. **The twenty golds `generate-expanded-corpus.mjs` wrote with the TypeScript player's
   `RemoteComposeBuffer`** that `docs/design/RC_CONFORMANCE_PUSHBACK.md` §1 (in
   `yschimke/rc-players`) disputes. Their documents are rebuilt with AndroidX's creation code and
   their expectations re-recorded by AndroidX's engine.
2. **Every `ops:*` assertion whose name is not one remote-core uses** (pushback §2), re-recorded
   with remote-core's own class names.

Nothing else in the corpus changes. `refresh.sh` re-derives this tree from Gerrit and would
overwrite these files; that is intended, since this is a proposal for upstream, not a fork.

## How the expectations were recorded

* **Documents:** `androidx.compose.remote:remote-creation-core:1.0.0-alpha26`,
  `RemoteComposeWriter` (and `RemoteComposeWriter3D`), with the exact constructor
  `ConformanceGoldGeneratorTest` uses: `DOCUMENT_API_LEVEL`,
  `PROFILE_ANDROIDX | PROFILE_EXPERIMENTAL`, its `MockPlatform`. None of the twenty tests has a
  `document` block, and the alpha26 JSON parser has no syntax for several of their operations
  (touch modifiers, slots, ripple, dimension constraints), so the documents are written with the
  writer API directly: `regen-androidx/src/RegenSection1.java`, one block per gold.
* **Expectations:** `androidx.compose.remote:remote-core:1.0.0-alpha26`'s `CoreDocument`, driven
  exactly as `ConformanceGoldGeneratorTest.generateLayoutConformanceGoldFiles` drives it: the full
  op map (`ANDROIDX | EXPERIMENTAL | DEPRECATED`), `COMPOSITIONAL_MEASURE`, the generator's own
  `HeadlessRemoteContext`, `HeadlessPaintContext` and `HarnessClock`, warm-up clock at
  `BASE_TIME_MILLIS - 1000`, window size into slots 5 and 6, `applyDataOperations`, then two
  frames (`regen-androidx/src/RegenHarness.java`). Those harness classes are compiled from the
  vendored `ConformanceGoldGeneratorTest.java` itself; the only edit is dropping `private` from its
  nested classes so a second class can call them.
* **Operation names (`ops:*`):** the concrete class simple name of every operation remote-core
  holds after `initFromBuffer`, walked recursively through `Container.getList()`, component
  modifier lists, child components and the `CanvasOperations` a `LayoutComponent` lifts out of its
  modifiers (`RegenHarness.census`). That is the vocabulary §2 asks the format to state:
  `androidJavaClass` in `operations-registry.json`.
* **Harness limits.** The generator's `HeadlessRemoteContext.addCollection` is a no-op, so
  anything remote-core resolves through `CollectionsAccess` (an `IdLookup`'s output, a
  `LayoutComputeOperation`'s bounds) reads as missing there. No check depends on such a value;
  where one would have, it is left out and the row below says so.
* **Rasters:** none of the twenty golds had a `raster` check, and none was added. The raster
  path of the generator (`AndroidGoldGeneratorTest`, Robolectric + `RemoteComposeView`) was not
  run.

## Reproduce

```
regen-androidx/regen.sh [work dir]
```

Needs a JDK 17+, `curl` and `python3`. It downloads remote-core and remote-creation-core alpha26
from maven.google.com plus the harness's test dependencies (org.json, jspecify, junit, hamcrest,
kotlin-stdlib, androidx.annotation) from Maven Central / Google Maven, compiles, then:

1. `RegenHarness` - census of every gold's document as remote-core reads it;
2. `RegenSection1` - rebuilds and plays the twenty documents, writing documents, census and
   recorded values to `section1.json`;
3. `regen_golds.py` - writes the gold files and the matching `tests/*.json` `operations` lists.

Run on the unmodified patch-set-9 tree it reproduces this branch's gold and test files byte for
byte; run again on this branch it changes nothing.

## What changed in every rebuilt document

Common to all twenty:

* **Ids.** The TypeScript documents used ids 1, 11, 12, 13 and similar. Every id below
  `RemoteComposeState.START_ID` (42) is reserved by AndroidX: 1 is `ID_CONTINUOUS_SEC`, 11
  `ID_WEEK_DAY`, 12 `ID_DAY_OF_MONTH`, 13 `ID_TOUCH_POS_X`. The writer allocates from 42, so every
  `target` changed. Each check still addresses the same logical value (listed below).
* **Header.** AndroidX's header (version, width/height 300, `PROFILES`, the document name as
  content description) replaces the fixed 33-byte header the TypeScript generator copied in.
* **Timeline.** Unchanged (one `paint` step of two frames), except that `measure` is `true`
  where the rebuilt document is a layout document, which is how the generator plays layout
  documents.

| gold | AndroidX alpha26 on the original document | what the rebuilt document does differently, and why | checks now |
| --- | --- | --- | --- |
| `canvas_clip_path_and_skew` | plays | Path in AndroidX `PathData` encoding (NaN-tagged `MOVE`/`LINE`/`CLOSE`, `LINE` carries its start point) instead of int-tagged commands. `addClipPath` writes the path id alone; TS packed `regionOp << 24` into it. | ops `ClipPath`, `MatrixSkew`, `DrawRect`; float 43 = 128 (was 11) |
| `canvas_draw_bitmap_and_offscreen` | plays | Bitmap 1 never existed. Now `createBitmap(64, 64)`, drawn into with `DrawToBitmap`, then drawn with `DrawBitmap` and `DrawBitmapInt`. | ops `DrawToBitmap`, `DrawBitmap`, `DrawBitmapInt`; float 43 = 64 (was 12) |
| `canvas_draw_text_run_and_content` | plays, but no op is named `CanvasOperationsOp` | `DrawContent` and `CanvasOperations` only mean something in a component's modifier list. Now a Box with a `drawWithContent` modifier (`CanvasOperations`: rect, then `DrawContent`) around a Canvas drawing the text run. `measure: true`. | ops `DrawText`, `DrawContent`, `CanvasOperations` (was `CanvasOperationsOp`); float 43 = 43 (was 13) |
| `data_id_lookup_indirection` | plays; the lookup indexes a `TextData` | `IdLookup` now indexes a list of ids (`addStringList`) holding the text. The lookup's output is not asserted: the generator's `HeadlessRemoteContext.addCollection` is a no-op, so remote-core reads -1 there, a harness artefact. | ops `IdLookup`; text 42 = `TargetString` (was 54) |
| `wire_id_lookup_table` | plays; same defect as above (lookup into text 10) | Same fix. | ops `IdLookup`; text 42 = `TableEntryZero` (new), float 44 = 192 (was 156) |
| `expr_rpn_comprehensive_float_operators` | **refused**: `Float expression too long` | The 43-word expression exceeds `Limits.MAX_EXPRESSION_SIZE` (32). Split where the stack holds one value into two chained expressions of 30 and 14 words, the second reading the first by id. Same operators in the same order. | ops `FloatExpression`; float 42 = 33 (partial, new), float 43 = 33 (was 210) |
| `interactivity_touch_down_up_cancel` | plays, under AndroidX names | Touch modifiers are component modifiers: a 200x200 Box with `onTouchDown`/`onTouchUp`/`onTouchCancel`, each holding a `ValueFloatChange` (25/50/75) on a named float initialised to 10. TS wrote them at top level, up/cancel empty. `measure: true`. | ops `TouchDownModifierOperation`, `TouchUpModifierOperation`, `TouchCancelModifierOperation`, `ValueFloatChangeActionOperation`; float 42 = 10 (was 61) |
| `interactivity_value_string_and_int_actions` | plays; source text 63 and ids 64/65 undefined | Source text `UpdatedText` defined; the integer action names a real named int (1) and `IntegerExpression` (`int_dest + 41`). The same actions also sit on a Box's `onClick`. `RunActionOperation` is a *paint* operation in AndroidX and runs its actions on every paint, so after two frames the text is `UpdatedText` and the int is 1 + 41 + 41. `measure: true`. | ops `RunActionOperation`, `ValueStringChangeActionOperation`, `ValueIntegerExpressionChangeActionOperation`; text 42 = `UpdatedText` (was 62 = `InitialText`); int 44 = 83 (new) |
| `loom_macro_parameter_remapping` | plays | The pattern body now reads its parameter (`DrawRect 0,0,size,size`) and is inflated with the float constant, closed with `endPatternInflation`. | float 42 = 88 (was 71) |
| `loom_macro_block_slot_injection` | plays; the `PatternBlock` is outside any pattern | A `PatternDefine` whose body holds a `PatternArgument(0)` slot, inflated with a `PatternBlock(0)` carrying the DrawRect: the order AndroidX's JSON parser writes them. | float 42 = 144 (was 73) |
| `matrix_3d_pipeline_operations` | plays (alpha26 has the 3D operations under `PROFILE_EXPERIMENTAL`) | Written with `RemoteComposeWriter3D`, which validates arguments: perspective camera with AndroidX's parameter layout, `Matrix3DOp` `IDENTITY`, one ambient light (4 params), `Paint3DState` via `setMaterial3D(0.5, 32)` rather than TS's sub-op 0 with eight 1.0s. | ops unchanged; float 46 = 113 (was 88) |
| `matrix_from_path_tangent_frame` | plays | Path in `PathData` encoding. `MatrixFromPath` is `(pathId, fraction, vOffset, flags)` and applies to the canvas matrix, so it is wrapped in save/restore around a small rect; TS wrote an output-matrix id (80) the operation does not have. | ops `MatrixFromPath`; float 43 = 0.5 (was 81) |
| `particle_compare_conditional_respawn` | **fails on paint**: NPE, no particle system | Added `ParticlesCreate` (1 variable, 100 particles, so the TS index range 0..100 is in bounds) and pointed the comparison at it. Condition and both branches as TS wrote them. | ops `ParticlesCreate`, `ParticlesCompare` (was `ParticlesCompareOp`); float 44 = 194 (was 90) |
| `particle_attractor_radial_field` | **fails on paint**: NPE, no particle system | Added `ParticlesCreate` (1 variable, 50 particles, for the range -50..50). TS wrote two empty result lists; AndroidX's single-branch form is used, its one equation reading the 9.81 constant. | ops `ParticlesCreate`, `ParticlesCompare`; float 42 = 9.81 (was 91) |
| `path_tween_morph_interpolation` | plays; each path is one int-tagged `MOVE_TO` | Two `PathData` paths with the same commands, so there is something to interpolate; the tween is drawn. | ops `PathTween`; float 45 = 0.5 (was 103) |
| `path_draw_tween_path_render` | plays; same path defect | Same, drawn with `DrawTweenPath`. | ops `DrawTweenPath`; float 44 = 125 (was 104) |
| `path_expression_polar_parametric` | **fails on init**: `path length must be > 1` | `count` written as AndroidX writes it, a float word (8.0). TS wrote the int 8, which decodes as 1.1e-44, i.e. zero points. Expressions, range and flags unchanged; the path is drawn. | ops `PathExpression`; float 43 = 193 (was 105) |
| `path_expression_wave_oscillator` | **fails on init**: same | Same (16.0). | ops `PathExpression`; float 43 = 16 (was 106) |
| `text_style_and_layout_text` | plays | `addTextStyle` with TS's property values (the writer sets the id, animation id, colour id and font-family tags itself); `TextLayout` via `startTextComponent` inside a root, since it needs a layout parent. `measure: true`. | ops `TextStyle`, `TextLayout`; float 44 = 18 (was 143) |
| `wire_component_value_and_custom_layout` | **fails on paint**: `PaintContext must implement CustomContext to support native Custom components!` | **`LAYOUT_CUSTOM` (`Custom`) dropped**: remote-core plays it only through a host `CustomContext`, which the generator's headless harness does not provide, so no reference can be recorded. The other modifiers hang off a Box (ripple, dimension constraints, drawContent, a layout-compute block setting width 150) and `ComponentValue` reads that Box's width; TS read component 1, which never existed. The width is not asserted: `LayoutComputeOperation` reads its bounds list through `CollectionsAccess`, which the generator's harness never fills, so remote-core skips the block there (it reports 200). `measure: true`. | ops `ComponentValue`, `LayoutComputeOperation`, `DrawContentOperation`, `RippleModifierOperation`, `DimensionConstraintsModifierOperation`; float 43 = 150 (was 160) |

## `ops:*` names outside the twenty (pushback §2)

Every `ops:present`, `ops:absent` and `ops:counts` name in the corpus was checked against
remote-core's census of the same gold's document. Outside the twenty above, one name is not a
remote-core class:

| gold | was | now |
| --- | --- | --- |
| `semantics_clear_and_set_override`, `semantics_invisible_to_user_pruning`, `semantics_merge_descendants`, `semantics_role_button_and_click_label`, `semantics_role_checkbox_checked_state`, `semantics_role_header_heading_level`, `semantics_role_slider_range_value`, `semantics_root_content_description` | `AccessibilitySemantics` (an interface; opcode 250's constant name) | `CoreSemantics` (the class opcode 250 is read into) |

Their `tests/*.json` `operations` lists change the same way; descriptions are untouched.
Every other asserted name is already the remote-core class, and each of the 13 `ops:count`
values matches `CoreDocument.getOperations().size()` on alpha26. `records:components` (six loom and
wire golds) names drawing operations by class and needed no change.

One gold asserts AndroidX names but cannot be read by alpha26 at all, and is left alone:
`text_on_circle_stream_alignment`: alpha26 stops at `Unknown operation encountered 57`
(`DRAW_TEXT_ON_CIRCLE`) on its document, with the same op map the generator uses. Not a naming
question, so not touched here.

## Not changed, but worth knowing

`generate-expanded-corpus.mjs` wrote 104 of this corpus's documents, not twenty: every test
whose JSON has no `document` block. The other 84 play through remote-core alpha26 without an
error and their names match, so they are not rebuilt here, but their expectations are the TypeScript player's, and
their ids sit in AndroidX's reserved range in the same way.
