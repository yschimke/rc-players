# Conformance run — 2026-12-16

Every player in this repository, scored against the AndroidX RemoteCompose conformance corpus. The corpus comes from an unmerged AOSP Gerrit change and is held on `vendor/androidx-rc-conformance`; it is deliberately not in the main line.

Measured at `c18f24148c6741eb0304f012339e50ac51ffaf2b` on `main`.

## Lanes

| lane | core golds | pass rate | extended | raster disagreements | errored |
| --- | ---: | ---: | ---: | ---: | ---: |
| `cmp` | 338 / 403 | 83.9% | 10 / 10 | 148 | 2 |
| `native-appkit` | 352 / 403 | 87.3% | 10 / 10 | 214 | 0 |
| `gpui` | 395 / 403 | 98.0% | 10 / 10 | 226 | 0 |
| `typescript` | 352 / 353 | 99.7% | 8 / 8 | 174 | 0 |

## Where the subject lane stands alone

Scored above but not compared here: `native-appkit`, `gpui`. A lane only counts as a reference if disagreeing with it is evidence; one that fails nearly every frame would mark every subject failure as shared and leave nothing to act on.

The corpus was generated *by* AndroidX, from its own player. So a gold both lanes fail is most likely the harness failing to observe something, or the reference asserting behaviour no independent player would reproduce — while a gold only the subject lane fails is a finding about the subject lane.

### Golds, against `typescript`

| outcome | golds | what it means |
| --- | ---: | --- |
| both pass | 327 | Settled. Neither lane disagrees. |
| only `typescript` passes | **33** | **The work list**, split below into the player's gaps and this runner's. |
| only `cmp` passes | 0 | The subject is ahead here, or the reference cannot drive the timeline. |
| both fail | 1 | An expectation that survives neither implementation, or a probe neither lane has. |

**31 the player: the reference draws or reports it and this one does not.**

- `animation_box_offset` — tree ×5, raster ×2
- `animation_state_3_states` — tree ×64, raster ×3
- `animation_state_row_to_column` — tree ×100, raster ×3
- `animation_state_transition` — tree ×37, raster ×3
- `canvas_draw_text_run_and_content` — ops:present ×1
- `expr_integer_bitwise_ops` — int ×8
- `fitbox_child_visibility` — tree ×12
- `fitbox_fit` — tree ×8
- `interaction_click_toggle_visibility` — tree ×2
- `interaction_swipe_scroll_decay` — raster ×5, tree ×4
- `interaction_touch_down_up_press` — tree ×2
- `interactivity_touch_down_up_cancel` — ops:present ×3
- `modifier_marquee_ticker` — raster ×8, tree ×5
- `modifier_multi_click` — raster ×7, tree ×7
- `particle_attractor_radial_field` — ops:present ×1
- `particle_boundary_bounce` — particles ×108, raster ×9
- `particle_compare_conditional_respawn` — ops:present ×1
- `particle_deterministic_seeding` — particles ×48, raster ×3
- `particle_drag_damping` — particles ×160, raster ×8
- `particle_gravity_fountain` — particles ×126, raster ×9
- `particle_lifetime_decay` — particles ×126, raster ×5
- `particle_linear_drift` — particles ×72, raster ×6
- `particle_radial_burst` — particles ×84, raster ×7
- `particle_restart_threshold` — particles ×56, raster ×9
- `state_layout_expandable_card` — tree ×13
- `state_layout_nested_boxes_control` — tree ×16
- `state_layout_row_to_column` — tree ×36
- `state_layout_shared_element_across_states` — tree ×15
- `state_layout_switch_visibility` — tree ×18
- `text_on_circle_stream_alignment` — records:glyph_runs ×1, ops:total_glyphs ×1
- `wire_component_value_and_custom_layout` — ops:present ×3

**2 this runner: every disagreement is a probe it cannot observe.** Not a player finding — the lane has no seam for these channels and says so rather than scoring them as passes.

- `expr_rpn_comprehensive_float_operators` — ops:present ×1, float ×1
- `matrix_3d_pipeline_operations` — ops:present ×1, float ×1

### Frames

| compared against | shared failures | unique to `cmp` |
| --- | ---: | ---: |
| `typescript` | 116 | 32 |

32 frames are unique to `cmp` — see the results JSON.

## `cmp` by subsystem

| subsystem |  | passed | pass rate |
| --- | --- | ---: | ---: |
| lean_oracles | `███████·············` | 15 / 45 | 33.3% |
| layout | `██████████████████··` | 165 / 183 | 90.2% |
| particles | `····················` | 0 / 10 | 0.0% |
| canvas | `█████████████████···` | 11 / 13 | 84.6% |
| expressions | `██████████████████··` | 14 / 16 | 87.5% |
| interactivity | `██████████████████··` | 12 / 13 | 92.3% |
| matrixmath | `██████████████████··` | 10 / 11 | 90.9% |
| wire | `██████████████████··` | 9 / 10 | 90.0% |
| animationspec | `████████████████████` | 11 / 11 | 100.0% |
| clock | `████████████████████` | 10 / 10 | 100.0% |
| colortheme | `████████████████████` | 10 / 10 | 100.0% |
| conditionals | `████████████████████` | 10 / 10 | 100.0% |
| dataoperations | `████████████████████` | 10 / 10 | 100.0% |
| loom | `████████████████████` | 10 / 10 | 100.0% |
| pathoperations | `████████████████████` | 10 / 10 | 100.0% |
| scheduling | `████████████████████` | 10 / 10 | 100.0% |
| semantics | `████████████████████` | 10 / 10 | 100.0% |
| shaders | `████████████████████` | 10 / 10 | 100.0% |
| textoperations | `████████████████████` | 11 / 11 | 100.0% |

## `cmp` by probe

Counted as **diffs**, not checks: one `particles` check compares a whole emitter and can produce dozens. The last column is the runner admitting it has no seam for that channel — reported as a failure on purpose, so a player cannot score well by declining to look.

| probe | diffs | of which the lane cannot observe |
| --- | ---: | ---: |
| `tree` | 7518 | — |
| `float` | 1405 | — |
| `particles` | 780 | — |
| `raster` | 148 | — |
| `int` | 28 | — |
| `ops:present` | 11 | — |
| `ops:total_glyphs` | 1 | — |
| `records:glyph_runs` | 1 | — |

## Crashes

A crash is not a conformance gap. These are player bugs on their own terms.

- `expr_rpn_comprehensive_float_operators` — ee.schimke.composeai.rcplayer.protocol.RcWireException: Float expression too long at byte 42, opcode=81 (FloatExpression), field=expression.count
- `matrix_3d_pipeline_operations` — ee.schimke.composeai.rcplayer.protocol.RcWireException: Unsupported operation at byte 33, opcode=110, field=opcode
