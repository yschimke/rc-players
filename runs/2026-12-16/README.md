# Conformance run — 2026-12-16

Every player in this repository, scored against the AndroidX RemoteCompose conformance corpus. The corpus comes from an unmerged AOSP Gerrit change and is held on `vendor/androidx-rc-conformance`; it is deliberately not in the main line.

Measured at `0762297a79e4dc4535ca339c9a9b4cc3d669547c` on `main`.

## Lanes

| lane | core golds | pass rate | extended | raster disagreements | errored |
| --- | ---: | ---: | ---: | ---: | ---: |
| `cmp` | 323 / 403 | 80.1% | 10 / 10 | 145 | 2 |
| `native-appkit` | 310 / 403 | 76.9% | 9 / 10 | 202 | 0 |
| `gpui` | 331 / 403 | 82.1% | 8 / 10 | 255 | 0 |
| `typescript` | 352 / 353 | 99.7% | 8 / 8 | 174 | 0 |

## Where the subject lane stands alone

Scored above but not compared here: `native-appkit`, `gpui`. A lane only counts as a reference if disagreeing with it is evidence; one that fails nearly every frame would mark every subject failure as shared and leave nothing to act on.

The corpus was generated *by* AndroidX, from its own player. So a gold both lanes fail is most likely the harness failing to observe something, or the reference asserting behaviour no independent player would reproduce — while a gold only the subject lane fails is a finding about the subject lane.

### Golds, against `typescript`

| outcome | golds | what it means |
| --- | ---: | --- |
| both pass | 325 | Settled. Neither lane disagrees. |
| only `typescript` passes | **35** | **The work list**, split below into the player's gaps and this runner's. |
| only `cmp` passes | 0 | The subject is ahead here, or the reference cannot drive the timeline. |
| both fail | 1 | An expectation that survives neither implementation, or a probe neither lane has. |

**33 the player: the reference draws or reports it and this one does not.**

- `animation_box_offset` — tree ×5, raster ×2
- `animation_state_3_states` — tree ×29, raster ×3
- `animation_state_row_to_column` — tree ×50, raster ×3
- `animation_state_transition` — tree ×18, raster ×3
- `canvas_draw_text_run_and_content` — ops:present ×1
- `expr_integer_bitwise_ops` — int ×8
- `fitbox_child_visibility` — tree ×12
- `fitbox_fit` — tree ×8
- `image_layout_sizing_options` — tree ×9, raster ×3
- `interaction_click_toggle_visibility` — tree ×2
- `interaction_swipe_scroll_decay` — raster ×5, tree ×4
- `interaction_touch_down_up_press` — tree ×2
- `interactivity_touch_down_up_cancel` — ops:present ×3
- `modifier_constraints_in` — tree ×9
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
- `state_layout_expandable_card` — tree ×8
- `state_layout_nested_boxes_control` — tree ×6
- `state_layout_row_to_column` — tree ×17
- `state_layout_shared_element_across_states` — tree ×6
- `state_layout_switch_visibility` — tree ×13
- `text_on_circle_stream_alignment` — records:glyph_runs ×1, ops:total_glyphs ×1
- `wire_component_value_and_custom_layout` — ops:present ×3

**2 this runner: every disagreement is a probe it cannot observe.** Not a player finding — the lane has no seam for these channels and says so rather than scoring them as passes.

- `expr_rpn_comprehensive_float_operators` — ops:present ×1, float ×1
- `matrix_3d_pipeline_operations` — ops:present ×1, float ×1

### Frames

| compared against | shared failures | unique to `cmp` |
| --- | ---: | ---: |
| `typescript` | 116 | 29 |

29 frames are unique to `cmp` — see the results JSON.

## `cmp` by subsystem

| subsystem |  | passed | pass rate |
| --- | --- | ---: | ---: |
| lean_oracles | `█···················` | 2 / 45 | 4.4% |
| layout | `██████████████████··` | 163 / 183 | 89.1% |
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
| `tree` | 17320 | — |
| `float` | 1984 | — |
| `particles` | 780 | — |
| `raster` | 145 | — |
| `int` | 93 | — |
| `ops:present` | 11 | — |
| `ops:total_glyphs` | 1 | — |
| `records:glyph_runs` | 1 | — |

## Crashes

A crash is not a conformance gap. These are player bugs on their own terms.

- `expr_rpn_comprehensive_float_operators` — ee.schimke.composeai.rcplayer.protocol.RcWireException: Float expression too long at byte 42, opcode=81 (FloatExpression), field=expression.count
- `matrix_3d_pipeline_operations` — ee.schimke.composeai.rcplayer.protocol.RcWireException: Unsupported operation at byte 33, opcode=110, field=opcode
