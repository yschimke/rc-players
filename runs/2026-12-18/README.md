# Conformance run — 2026-12-18

Every player in this repository, scored against the AndroidX RemoteCompose conformance corpus. The corpus comes from an unmerged AOSP Gerrit change and is held on `vendor/androidx-rc-conformance`; it is deliberately not in the main line.

Measured at `f1516a827f4d3b8510fc66e232b0024172adbdc3` on `main`.

## Lanes

| lane | core golds | pass rate | extended | raster disagreements | errored |
| --- | ---: | ---: | ---: | ---: | ---: |
| `cmp` | — | — | — | — | *not measured* |
| `native-appkit` | 356 / 403 | 88.3% | 10 / 10 | 214 | 0 |
| `gpui` | 394 / 403 | 97.8% | 10 / 10 | 226 | 0 |
| `typescript` | 352 / 353 | 99.7% | 8 / 8 | 174 | 0 |

## Where the subject lane stands alone

Scored above but not compared here: `gpui`. A lane only counts as a reference if disagreeing with it is evidence; one that fails nearly every frame would mark every subject failure as shared and leave nothing to act on.

The corpus was generated *by* AndroidX, from its own player. So a gold both lanes fail is most likely the harness failing to observe something, or the reference asserting behaviour no independent player would reproduce — while a gold only the subject lane fails is a finding about the subject lane.

### Golds, against `typescript`

| outcome | golds | what it means |
| --- | ---: | --- |
| both pass | 323 | Settled. Neither lane disagrees. |
| only `typescript` passes | **37** | **The work list**, split below into the player's gaps and this runner's. |
| only `native-appkit` passes | 0 | The subject is ahead here, or the reference cannot drive the timeline. |
| both fail | 1 | An expectation that survives neither implementation, or a probe neither lane has. |

**26 the player: the reference draws or reports it and this one does not.**

- `animation_box_offset` — tree ×18, raster ×3
- `animation_measure_transition` — tree ×9, raster ×2
- `animation_state_3_states` — tree ×71, raster ×3
- `animation_state_row_to_column` — tree ×108, raster ×3
- `animation_state_transition` — tree ×38, raster ×3
- `canvas_bitmap_scaled` — raster ×1
- `canvas_draw_text_run_and_content` — ops:present ×1
- `clock_digital_calendar` — raster ×2
- `core_text_autosize_height_driven` — tree ×2, raster ×1
- `core_text_autosize_max_clamped` — tree ×3, raster ×3
- `core_text_autosize_min_clamped` — tree ×6, raster ×3
- `core_text_autosize_multiline` — tree ×3, raster ×3
- `core_text_multiline_wrap` — tree ×3, raster ×3
- `core_text_overflow_ellipsis` — raster ×3, tree ×1
- `interaction_click_button` — raster ×3, tree ×2
- `interaction_click_toggle_visibility` — tree ×4
- `interaction_touch_down_up_press` — tree ×4
- `modifier_multi_click` — raster ×7, tree ×3
- `state_layout_expandable_card` — tree ×17
- `state_layout_nested_boxes_control` — tree ×18
- `state_layout_row_to_column` — tree ×42
- `state_layout_shared_element_across_states` — tree ×16
- `state_layout_state_switch` — raster ×7, tree ×6
- `state_layout_switch_visibility` — tree ×23
- `text_on_circle_stream_alignment` — ops:total_glyphs ×1
- `text_on_path_glyph_placement` — raster ×1

**11 this runner: every disagreement is a probe it cannot observe.** Not a player finding — the lane has no seam for these channels and says so rather than scoring them as passes.

- `canvas_draw_bitmap_and_offscreen` — ops:present ×1, float ×1
- `expr_rpn_comprehensive_float_operators` — ops:present ×1, float ×1
- `interactivity_touch_down_up_cancel` — ops:present ×1, float ×1
- `interactivity_value_string_and_int_actions` — ops:present ×1, text ×1
- `loom_macro_parameter_remapping` — float ×1
- `matrix_3d_pipeline_operations` — ops:present ×1, float ×1
- `particle_attractor_radial_field` — ops:present ×1, float ×1
- `particle_compare_conditional_respawn` — ops:present ×1, float ×1
- `path_expression_polar_parametric` — ops:present ×1, float ×1
- `path_expression_wave_oscillator` — ops:present ×1, float ×1
- `wire_component_value_and_custom_layout` — ops:present ×1, float ×1

### Frames

| compared against | shared failures | unique to `native-appkit` |
| --- | ---: | ---: |
| `typescript` | 127 | 87 |

87 frames are unique to `native-appkit` — see the results JSON.

## `native-appkit` by subsystem

| subsystem |  | passed | pass rate |
| --- | --- | ---: | ---: |
| layout | `█████████████████···` | 160 / 183 | 87.4% |
| lean_oracles | `████████████████····` | 37 / 45 | 82.2% |
| canvas | `████████████········` | 8 / 13 | 61.5% |
| interactivity | `█████████████████···` | 11 / 13 | 84.6% |
| particles | `████████████████····` | 8 / 10 | 80.0% |
| pathoperations | `████████████████····` | 8 / 10 | 80.0% |
| clock | `██████████████████··` | 9 / 10 | 90.0% |
| expressions | `███████████████████·` | 15 / 16 | 93.8% |
| loom | `██████████████████··` | 9 / 10 | 90.0% |
| matrixmath | `██████████████████··` | 10 / 11 | 90.9% |
| wire | `██████████████████··` | 9 / 10 | 90.0% |
| animationspec | `████████████████████` | 11 / 11 | 100.0% |
| colortheme | `████████████████████` | 10 / 10 | 100.0% |
| conditionals | `████████████████████` | 10 / 10 | 100.0% |
| dataoperations | `████████████████████` | 10 / 10 | 100.0% |
| scheduling | `████████████████████` | 10 / 10 | 100.0% |
| semantics | `████████████████████` | 10 / 10 | 100.0% |
| shaders | `████████████████████` | 10 / 10 | 100.0% |
| textoperations | `████████████████████` | 11 / 11 | 100.0% |

## `native-appkit` by probe

Counted as **diffs**, not checks: one `particles` check compares a whole emitter and can produce dozens. The last column is the runner admitting it has no seam for that channel — reported as a failure on purpose, so a player cannot score well by declining to look.

| probe | diffs | of which the lane cannot observe |
| --- | ---: | ---: |
| `tree` | 5300 | — |
| `float` | 1321 | 10 |
| `raster` | 214 | — |
| `ops:present` | 11 | 10 |
| `ops:total_glyphs` | 1 | — |
| `text` | 1 | 1 |
