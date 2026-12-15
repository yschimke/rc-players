# Conformance run — 2026-12-15

Every player in this repository, scored against the AndroidX RemoteCompose conformance corpus. The corpus comes from an unmerged AOSP Gerrit change and is held on `vendor/androidx-rc-conformance`; it is deliberately not in the main line.

Measured at `65c8459cfd40b9bf9716b06e019e2251638a0f1a` on `main`.

## Lanes

| lane | core golds | pass rate | extended | raster disagreements | errored |
| --- | ---: | ---: | ---: | ---: | ---: |
| `cmp` | 297 / 403 | 73.7% | 9 / 10 | 145 | 18 |
| `native-appkit` | 310 / 403 | 76.9% | 9 / 10 | 202 | 0 |
| `typescript` | 352 / 353 | 99.7% | 8 / 8 | 174 | 0 |

## Where the subject lane stands alone

Scored above but not compared here: `native-appkit`. A lane only counts as a reference if disagreeing with it is evidence; one that fails nearly every frame would mark every subject failure as shared and leave nothing to act on.

The corpus was generated *by* AndroidX, from its own player. So a gold both lanes fail is most likely the harness failing to observe something, or the reference asserting behaviour no independent player would reproduce — while a gold only the subject lane fails is a finding about the subject lane.

### Golds, against `typescript`

| outcome | golds | what it means |
| --- | ---: | --- |
| both pass | 299 | Settled. Neither lane disagrees. |
| only `typescript` passes | **61** | **The work list**, split below into the player's gaps and this runner's. |
| only `cmp` passes | 0 | The subject is ahead here, or the reference cannot drive the timeline. |
| both fail | 1 | An expectation that survives neither implementation, or a probe neither lane has. |

**17 this runner: every disagreement is a probe it cannot observe.** Not a player finding — the lane has no seam for these channels and says so rather than scoring them as passes.

- `canvas_clip_path_and_skew` — ops:present ×1, float ×1
- `canvas_draw_bitmap_and_offscreen` — ops:present ×1, float ×1
- `data_id_lookup_indirection` — ops:present ×1, text ×1
- `expr_rpn_comprehensive_float_operators` — ops:present ×1, float ×1
- `interactivity_touch_down_up_cancel` — ops:present ×1, float ×1
- `interactivity_value_string_and_int_actions` — ops:present ×1, text ×1
- `loom_macro_block_slot_injection` — float ×1
- `loom_macro_parameter_remapping` — float ×1
- `matrix_3d_pipeline_operations` — ops:present ×1, float ×1
- `matrix_from_path_tangent_frame` — ops:present ×1, float ×1
- `particle_attractor_radial_field` — ops:present ×1, float ×1
- `particle_compare_conditional_respawn` — ops:present ×1, float ×1
- `path_draw_tween_path_render` — ops:present ×1, float ×1
- `path_tween_morph_interpolation` — ops:present ×1, float ×1
- `text_style_and_layout_text` — ops:present ×1, float ×1
- `wire_component_value_and_custom_layout` — ops:present ×1, float ×1
- `wire_id_lookup_table` — ops:present ×1, float ×1

### Frames

| compared against | shared failures | unique to `cmp` |
| --- | ---: | ---: |
| `typescript` | 116 | 29 |

29 frames are unique to `cmp` — see the results JSON.

## `cmp` by subsystem

| subsystem |  | passed | pass rate |
| --- | --- | ---: | ---: |
| lean_oracles | `█···················` | 2 / 45 | 4.4% |
| layout | `████████████████····` | 149 / 183 | 81.4% |
| particles | `····················` | 0 / 10 | 0.0% |
| canvas | `██████████████······` | 9 / 13 | 69.2% |
| interactivity | `███████████████·····` | 10 / 13 | 76.9% |
| expressions | `██████████████████··` | 14 / 16 | 87.5% |
| loom | `████████████████····` | 8 / 10 | 80.0% |
| matrixmath | `████████████████····` | 9 / 11 | 81.8% |
| pathoperations | `████████████████····` | 8 / 10 | 80.0% |
| wire | `████████████████····` | 8 / 10 | 80.0% |
| conditionals | `██████████████████··` | 9 / 10 | 90.0% |
| dataoperations | `██████████████████··` | 9 / 10 | 90.0% |
| textoperations | `██████████████████··` | 10 / 11 | 90.9% |
| animationspec | `████████████████████` | 11 / 11 | 100.0% |
| clock | `████████████████████` | 10 / 10 | 100.0% |
| colortheme | `████████████████████` | 10 / 10 | 100.0% |
| scheduling | `████████████████████` | 10 / 10 | 100.0% |
| semantics | `████████████████████` | 10 / 10 | 100.0% |
| shaders | `████████████████████` | 10 / 10 | 100.0% |

## `cmp` by probe

Counted as **diffs**, not checks: one `particles` check compares a whole emitter and can produce dozens. The last column is the runner admitting it has no seam for that channel — reported as a failure on purpose, so a player cannot score well by declining to look.

| probe | diffs | of which the lane cannot observe |
| --- | ---: | ---: |
| `tree` | 17399 | — |
| `float` | 1999 | — |
| `particles` | 780 | — |
| `raster` | 145 | — |
| `int` | 92 | — |
| `ops:present` | 16 | — |
| `trace:handled` | 4 | — |
| `ops:counts` | 3 | — |
| `text` | 2 | — |
| `ops:total_glyphs` | 1 | — |
| `records:glyph_runs` | 1 | — |

## Crashes

A crash is not a conformance gap. These are player bugs on their own terms.

- `canvas_clip_path_and_skew` — java.lang.IllegalStateException: PathData 1 command at word 0 is not NaN-encoded
- `canvas_draw_bitmap_and_offscreen` — java.lang.IllegalArgumentException: DrawToBitmap references missing bitmap 1
- `data_id_lookup_indirection` — java.lang.IllegalArgumentException: Required value was null.
- `expr_rpn_comprehensive_float_operators` — ee.schimke.composeai.rcplayer.protocol.RcWireException: Float expression too long at byte 42, opcode=81 (FloatExpression), field=expression.count
- `interactivity_click_before_and_after_offset` — ee.schimke.composeai.rcplayer.runtime.RcLayoutException: Duplicate layout component id -1
- `interactivity_touch_down_up_cancel` — java.lang.IllegalStateException: Container opcode 219 is not renderable
- `interactivity_value_string_and_int_actions` — java.lang.IllegalArgumentException: Missing action text 63
- `loom_macro_block_slot_injection` — ee.schimke.composeai.rcplayer.runtime.RcLinkException: MacroBlock outside MacroCall
- `loom_macro_parameter_remapping` — ee.schimke.composeai.rcplayer.runtime.RcLinkException: Unclosed RcMacroCall container at end of document
- `matrix_3d_pipeline_operations` — ee.schimke.composeai.rcplayer.protocol.RcWireException: Unsupported operation at byte 33, opcode=110, field=opcode
- `matrix_from_path_tangent_frame` — java.lang.IllegalStateException: Missing path 80
- `particle_attractor_radial_field` — java.lang.IllegalArgumentException: Missing particle system 2
- `particle_compare_conditional_respawn` — java.lang.IllegalArgumentException: Missing particle system 1
- `path_draw_tween_path_render` — java.lang.IllegalStateException: Path command at word 0 is invalid
- `path_tween_morph_interpolation` — java.lang.IllegalStateException: Path command at word 0 is invalid
- `text_style_and_layout_text` — ee.schimke.composeai.rcplayer.runtime.RcLayoutException: Layout component appears outside a RootLayoutComponent
- `wire_component_value_and_custom_layout` — ee.schimke.composeai.rcplayer.runtime.RcLayoutException: Layout component appears outside a RootLayoutComponent
- `wire_id_lookup_table` — java.lang.IllegalArgumentException: Required value was null.
