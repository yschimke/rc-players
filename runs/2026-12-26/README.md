# Conformance run — 2026-12-26

Results for the selected players against the AndroidX RemoteCompose conformance corpus. The corpus comes from an unmerged AOSP Gerrit change and is held on `vendor/androidx-rc-conformance`; it is deliberately not in the main line.

Measured at `dcf733b67c5b5886637a593768e3256ad52c3b67` on `main`.

## Lanes

| lane | core golds | pass rate | extended | raster disagreements | errored |
| --- | ---: | ---: | ---: | ---: | ---: |
| `cmp` | 354 / 403 | 87.8% | 10 / 10 | 151 | 1 |
| `native-appkit` | 362 / 403 | 89.8% | 10 / 10 | 214 | 0 |
| `gpui` | 393 / 403 | 97.5% | 10 / 10 | 226 | 0 |
| `typescript` | 352 / 353 | 99.7% | 8 / 8 | 174 | 0 |

## Cross-lane comparison

Scored above but not compared here: `native-appkit`, `gpui`.

Golds are matched by name. A reference can cover an older corpus or use different expectations. Check the underlying observations and documented divergences before attributing a failure to a player.

### Golds, against `typescript`

| outcome | golds | what it means |
| --- | ---: | --- |
| both pass | 332 | Both lanes passed their checks. |
| only `typescript` passes | **28** | Inspect the differences below. |
| only `cmp` passes | 0 | Check the reference observations. |
| both fail | 1 | The causes may differ. |
| no scored reference | 52 | 20 failed or errored, with 257 failed binding checks. |

**Failures and errors without a scored reference**

- `state_layout_same_size_shared_element_switch` — FAIL (3 failed binding checks)
- `lean_animated_decorators` — FAIL (4 failed binding checks)
- `lean_animation_geom` — FAIL (28 failed binding checks)
- `lean_box` — FAIL (1 failed binding checks)
- `lean_collapsible_column` — FAIL (1 failed binding checks)
- `lean_density_2_0` — FAIL (1 failed binding checks)
- `lean_density_2_5` — FAIL (3 failed binding checks)
- `lean_depth3_tree_anim` — FAIL (4 failed binding checks)
- `lean_easing_bounce` — FAIL (17 failed binding checks)
- `lean_easing_overshoot` — FAIL (15 failed binding checks)
- `lean_flow_0` — FAIL (1 failed binding checks)
- `lean_flow_1` — FAIL (1 failed binding checks)
- `lean_linear_column_0` — FAIL (1 failed binding checks)
- `lean_linear_column_1` — FAIL (1 failed binding checks)
- `lean_linear_row_0` — FAIL (1 failed binding checks)
- `lean_linear_row_1` — FAIL (1 failed binding checks)
- `lean_mod_chain_0` — FAIL (2 failed binding checks)
- `lean_mod_chain_1` — FAIL (4 failed binding checks)
- `lean_state_transition_first` — FAIL (36 failed binding checks)
- `lean_state_transition_multi` — FAIL (132 failed binding checks)

**Results to investigate (27)**

- `animation_box_offset` — tree ×5, raster ×2
- `animation_state_3_states` — tree ×40, raster ×3
- `animation_state_row_to_column` — raster ×3, tree ×50
- `animation_state_transition` — raster ×3, tree ×10
- `canvas_draw_text_run_and_content` — ops:present ×1
- `expr_integer_bitwise_ops` — int ×8
- `interaction_click_button` — raster ×3, tree ×2
- `interaction_swipe_scroll_decay` — raster ×5, tree ×4
- `interactivity_touch_down_up_cancel` — ops:present ×3
- `modifier_marquee_ticker` — raster ×8, tree ×5
- `modifier_multi_click` — raster ×7, tree ×10
- `modifier_scroll` — tree ×2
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
- `state_layout_expandable_card` — tree ×2
- `state_layout_shared_element_across_states` — tree ×6
- `state_layout_state_switch` — raster ×7, tree ×6
- `text_on_circle_stream_alignment` — records:glyph_runs ×1, ops:total_glyphs ×1
- `wire_component_value_and_custom_layout` — ops:present ×3

**Missing or failed probes and steps (1)**

- `expr_rpn_comprehensive_float_operators` — ops:present ×1, float ×1

### Frames

Frames require matching reference images and tolerances at the same step.

| compared against | shared failures | unique to `cmp` | unmatched |
| --- | ---: | ---: | ---: |
| `typescript` | 116 | 35 | 0 |

35 frames are unique to `cmp` — see the results JSON.

## `cmp` by subsystem

| subsystem |  | passed | pass rate |
| --- | --- | ---: | ---: |
| lean_oracles | `████████████········` | 26 / 45 | 57.8% |
| layout | `██████████████████··` | 169 / 183 | 92.3% |
| particles | `····················` | 0 / 10 | 0.0% |
| canvas | `█████████████████···` | 11 / 13 | 84.6% |
| expressions | `██████████████████··` | 14 / 16 | 87.5% |
| interactivity | `██████████████████··` | 12 / 13 | 92.3% |
| wire | `██████████████████··` | 9 / 10 | 90.0% |
| animationspec | `████████████████████` | 11 / 11 | 100.0% |
| clock | `████████████████████` | 10 / 10 | 100.0% |
| colortheme | `████████████████████` | 10 / 10 | 100.0% |
| conditionals | `████████████████████` | 10 / 10 | 100.0% |
| dataoperations | `████████████████████` | 10 / 10 | 100.0% |
| loom | `████████████████████` | 10 / 10 | 100.0% |
| matrixmath | `████████████████████` | 11 / 11 | 100.0% |
| pathoperations | `████████████████████` | 10 / 10 | 100.0% |
| scheduling | `████████████████████` | 10 / 10 | 100.0% |
| semantics | `████████████████████` | 10 / 10 | 100.0% |
| shaders | `████████████████████` | 10 / 10 | 100.0% |
| textoperations | `████████████████████` | 11 / 11 | 100.0% |

## `cmp` by probe

Counted as **diffs**, not checks: one `particles` check compares a whole emitter and can produce dozens. The last column is the runner admitting it has no seam for that channel — reported as a failure on purpose, so a player cannot score well by declining to look.

| probe | diffs | of which the lane cannot observe |
| --- | ---: | ---: |
| `tree` | 3032 | — |
| `particles` | 780 | — |
| `float` | 203 | — |
| `raster` | 151 | — |
| `ops:present` | 10 | — |
| `int` | 8 | — |
| `ops:total_glyphs` | 1 | — |
| `records:glyph_runs` | 1 | — |

## Errors

Check the document, supported profile and runner before attributing a load or playback error.

- `expr_rpn_comprehensive_float_operators` — ee.schimke.composeai.rcplayer.protocol.RcWireException: Float expression too long at byte 42, opcode=81 (FloatExpression), field=expression.count
