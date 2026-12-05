//! Rune-native Remote Compose document state (`RcPlayerState`), live runtime store,
//! expression evaluator, bitmap cache, and host action log.

use std::collections::{HashMap, HashSet};
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

use rc_player_core::expr::{
    JavaRandom, apply_text_subtext, apply_text_transform, eval_color_attr, eval_color_expr,
    eval_float_expr_with_resolver, eval_int_expr, format_text_from_float, resolve_float,
};
use rc_player_core::model::*;
use rc_player_core::runtime::{
    CalendarSnapshot, FloatAnimEngine, ImpulsePhase, ImpulseTimeline, Mesh2DGeometry,
    ParticleRuntime, TouchExprState, bitmap_text_measure_value, combine_paths,
    eval_matrix_vector_math, eval_text_attribute, eval_text_measure, eval_time_attribute,
    evaluate_matrix_expr, expand_mesh2d, generate_path_expr, identity_4x4, matrix_constant_to_4x4,
    measure_bitmap_text, tween_paths,
};
use rc_player_core::three_d::{Rc3DOrbit, Rc3DTexture};
use rc_player_core::wire::{
    FloatWord, WireError, conditional, density_behavior, id_map_type, path_cmd, system_var,
};
use rune::{Color, Pixels};

/// Light / Dark theme selection for `ColorTheme` and `Theme` sections.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum RcThemeMode {
    #[default]
    Light,
    Dark,
}

impl RcThemeMode {
    pub fn toggle(self) -> Self {
        match self {
            Self::Light => Self::Dark,
            Self::Dark => Self::Light,
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            Self::Light => "Light",
            Self::Dark => "Dark",
        }
    }

    pub fn matches_filter(self, filter: i32) -> bool {
        match filter {
            -1 => true,
            -2 => self == Self::Dark,
            -3 => self == Self::Light,
            _ => true,
        }
    }
}

/// Typed value carried by a host action.
#[derive(Debug, Clone)]
pub enum RcHostActionValue {
    None,
    Float(f32),
    Int(i32),
    Text(String),
    FloatList(Vec<f32>),
}

/// Structured host action record captured in invocation order.
#[derive(Debug, Clone)]
pub struct RcHostActionRecord {
    pub name: String,
    pub value: RcHostActionValue,
}

/// Host-visible events emitted by a Remote Compose document.
#[derive(Debug, Clone)]
pub enum RcHostEvent {
    HostAction { action_id: i32 },
    HostNamedAction { name: String, value: Option<String> },
    HostMetadataAction { action_id: i32, metadata: String },
    StateMutated { summary: String },
}

impl RcHostEvent {
    pub fn describe(&self) -> String {
        match self {
            Self::HostAction { action_id } => format!("HostAction(#{action_id})"),
            Self::HostNamedAction { name, value } => match value {
                Some(v) => format!("HostNamedAction({name} = {v})"),
                None => format!("HostNamedAction({name})"),
            },
            Self::HostMetadataAction {
                action_id,
                metadata,
            } => format!("HostMetadataAction(#{action_id}, {metadata:?})"),
            Self::StateMutated { summary } => summary.clone(),
        }
    }
}

/// Visibility state of a Remote Compose node.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum RcVisibility {
    Gone,
    #[default]
    Visible,
    Invisible,
}

impl RcVisibility {
    pub fn from_int(v: i32) -> Self {
        match v {
            0 => Self::Gone,
            2 => Self::Invisible,
            _ => Self::Visible,
        }
    }

    pub fn is_gone(self) -> bool {
        self == Self::Gone
    }
}

/// Converts a 32-bit sRGB ARGB color (`0xAARRGGBB`) into a Rune linear-sRGB [`Color`].
pub fn argb_to_color(argb: u32) -> Color {
    let a = ((argb >> 24) & 0xff) as f32 / 255.0;
    let r = rune::color::srgb_decode(((argb >> 16) & 0xff) as f32 / 255.0);
    let g = rune::color::srgb_decode(((argb >> 8) & 0xff) as f32 / 255.0);
    let b = rune::color::srgb_decode((argb & 0xff) as f32 / 255.0);
    Color { r, g, b, a }
}

/// Converts normalized sRGB RGBA floats into a Rune linear-sRGB [`Color`].
pub fn rgba_floats_to_color(r: f32, g: f32, b: f32, a: f32) -> Color {
    Color {
        r: rune::color::srgb_decode(r.clamp(0.0, 1.0)),
        g: rune::color::srgb_decode(g.clamp(0.0, 1.0)),
        b: rune::color::srgb_decode(b.clamp(0.0, 1.0)),
        a: a.clamp(0.0, 1.0),
    }
}

/// Mutable runtime values shared between frame evaluation and view/canvas rendering.
#[derive(Debug, Clone)]
pub struct RcRuntimeStore {
    pub floats: HashMap<i32, f32>,
    pub integers: HashMap<i32, i32>,
    pub booleans: HashMap<i32, bool>,
    pub longs: HashMap<i32, i64>,
    pub texts: HashMap<i32, String>,
    pub colors: HashMap<i32, u32>,
    pub float_arrays: HashMap<i32, Vec<f32>>,
    pub dynamic_float_lists: HashMap<i32, Vec<f32>>,
    pub computed_matrices: HashMap<i32, [f32; 16]>,
    pub computed_paths: HashMap<i32, RcPath>,
    pub computed_meshes_2d: HashMap<i32, Mesh2DGeometry>,
    pub overridden_floats: HashSet<i32>,
    pub overridden_integers: HashSet<i32>,
    pub overridden_texts: HashSet<i32>,
    pub overridden_colors: HashSet<i32>,
    pub scroll_offsets: HashMap<i32, f32>,
    pub particle_runtime: ParticleRuntime,
    pub float_anims: HashMap<i32, FloatAnimEngine>,
    pub impulse_timelines: HashMap<usize, ImpulseTimeline>,
    pub conditional_prev: HashMap<usize, (f32, f32)>,
    pub branch_evaluations: HashMap<usize, bool>,
    pub touch_states: HashMap<i32, TouchExprState>,
    pub touch_pos: Option<(f32, f32)>,
    pub touch_vel: (f32, f32),
    pub rng: JavaRandom,
    pub host_actions: Vec<RcHostActionRecord>,
    pub has_active_animations: bool,
    pub frame_anim_secs: f32,
    pub frame_wall_millis: i64,
    pub doc_load_millis: i64,
}

impl RcRuntimeStore {
    pub fn from_doc(doc: &RcDocument, load_millis: i64) -> Self {
        let mut floats = doc.floats.clone();
        for te in &doc.touch_expressions {
            let def = resolve_float(te.default_value, &floats);
            floats
                .entry(te.id)
                .or_insert(if def.is_finite() { def } else { 0.0 });
        }
        let mut float_anims = HashMap::new();
        for fe in &doc.float_expressions {
            if let Some(words) = &fe.animation_words
                && let Some(engine) = FloatAnimEngine::from_words(words)
            {
                float_anims.insert(fe.id, engine);
            }
        }
        let mut touch_states = HashMap::new();
        for te in &doc.touch_expressions {
            touch_states.insert(te.id, TouchExprState::default());
        }
        Self {
            floats,
            integers: doc.integers.clone(),
            booleans: doc.booleans.clone(),
            longs: doc.longs.clone(),
            texts: doc.texts.clone(),
            colors: doc.colors.clone(),
            float_arrays: HashMap::new(),
            dynamic_float_lists: HashMap::new(),
            computed_matrices: HashMap::new(),
            computed_paths: doc.paths.clone(),
            computed_meshes_2d: HashMap::new(),
            overridden_floats: HashSet::new(),
            overridden_integers: HashSet::new(),
            overridden_texts: HashSet::new(),
            overridden_colors: HashSet::new(),
            scroll_offsets: HashMap::new(),
            particle_runtime: ParticleRuntime::default(),
            float_anims,
            impulse_timelines: HashMap::new(),
            conditional_prev: HashMap::new(),
            branch_evaluations: HashMap::new(),
            touch_states,
            touch_pos: None,
            touch_vel: (0.0, 0.0),
            rng: JavaRandom::default(),
            host_actions: Vec::new(),
            has_active_animations: false,
            frame_anim_secs: 0.0,
            frame_wall_millis: load_millis,
            doc_load_millis: load_millis,
        }
    }

    pub fn resolve_word(&self, word: FloatWord) -> f32 {
        resolve_float(word, &self.floats)
    }

    pub fn resolve_word_finite(&self, word: FloatWord) -> f32 {
        let v = resolve_float(word, &self.floats);
        if v.is_finite() { v } else { 0.0 }
    }

    pub fn set_float_var(&mut self, id: i32, value: f32) {
        self.floats.insert(id, value);
    }

    pub fn set_int_var(&mut self, id: i32, value: i32) {
        self.integers.insert(id, value);
        self.floats.insert(id, value as f32);
    }

    pub fn resolve_color(&self, color_id: Option<i32>, fallback_argb: u32) -> u32 {
        if let Some(id) = color_id
            && let Some(&c) = self.colors.get(&id)
        {
            return c;
        }
        fallback_argb
    }

    pub fn matrix_4x4(&self, doc: &RcDocument, id: i32) -> [f32; 16] {
        if let Some(&m) = self.computed_matrices.get(&id) {
            return m;
        }
        if let Some(mc) = doc.matrices.get(&id) {
            let resolve = |w: FloatWord| resolve_float(w, &self.floats);
            return matrix_constant_to_4x4(mc, &resolve);
        }
        identity_4x4()
    }

    pub fn refresh_float_arrays(&mut self, doc: &RcDocument) {
        for (&id, words) in &doc.float_lists {
            let resolved: Vec<f32> = words
                .iter()
                .map(|&w| resolve_float(w, &self.floats))
                .collect();
            self.float_arrays.insert(id, resolved);
        }
        for (&id, vals) in &self.dynamic_float_lists {
            self.float_arrays.insert(id, vals.clone());
        }
    }

    pub fn evaluate_conditional(
        &mut self,
        uid: usize,
        cond_type: u8,
        left_w: FloatWord,
        right_w: FloatWord,
    ) -> bool {
        let left = self.resolve_word(left_w);
        let right = self.resolve_word(right_w);
        let result = match cond_type {
            conditional::EQUAL => left == right,
            conditional::NOT_EQUAL => left != right,
            conditional::LESS_THAN => left < right,
            conditional::LESS_THAN_OR_EQUAL => left <= right,
            conditional::GREATER_THAN => left > right,
            conditional::GREATER_THAN_OR_EQUAL => left >= right,
            conditional::CHANGED => {
                let changed = match self.conditional_prev.get(&uid) {
                    None => left != 0.0 || right != 0.0,
                    Some(&(pl, pr)) => pl != left || pr != right,
                };
                self.conditional_prev.insert(uid, (left, right));
                changed
            }
            _ => false,
        };
        self.branch_evaluations.insert(uid, result);
        result
    }

    pub fn eval_conditional_readonly(
        &self,
        uid: usize,
        cond_type: u8,
        left_w: FloatWord,
        right_w: FloatWord,
    ) -> bool {
        if let Some(&v) = self.branch_evaluations.get(&uid) {
            return v;
        }
        let left = self.resolve_word(left_w);
        let right = self.resolve_word(right_w);
        match cond_type {
            conditional::EQUAL => left == right,
            conditional::NOT_EQUAL => left != right,
            conditional::LESS_THAN => left < right,
            conditional::LESS_THAN_OR_EQUAL => left <= right,
            conditional::GREATER_THAN => left > right,
            conditional::GREATER_THAN_OR_EQUAL => left >= right,
            _ => false,
        }
    }

    /// Executes a single `RcEvalOp` against live runtime state.
    pub fn execute_eval_op(
        &mut self,
        op: &RcEvalOp,
        doc: &RcDocument,
        theme: RcThemeMode,
        current_theme_filter: &mut i32,
        animations_enabled: bool,
        depth: usize,
    ) {
        if depth > 16 {
            return;
        }
        if let RcEvalOp::Theme(t) = op {
            *current_theme_filter = *t;
            return;
        }
        if !theme.matches_filter(*current_theme_filter) {
            return;
        }
        match op {
            RcEvalOp::Theme(_) => {}
            RcEvalOp::FloatConst { id, word } => {
                if !self.overridden_floats.contains(id) {
                    let v = resolve_float(*word, &self.floats);
                    self.floats.insert(*id, v);
                }
            }
            RcEvalOp::IntConst { id, value } => {
                if !self.overridden_integers.contains(id) {
                    self.integers.insert(*id, *value);
                }
            }
            RcEvalOp::ColorConst { id, argb } => {
                if !self.overridden_colors.contains(id) {
                    self.colors.insert(*id, *argb);
                }
            }
            RcEvalOp::ColorTheme {
                out_id,
                light_fallback,
                dark_fallback,
            } => {
                if !self.overridden_colors.contains(out_id) {
                    let c = match theme {
                        RcThemeMode::Light => *light_fallback,
                        RcThemeMode::Dark => *dark_fallback,
                    };
                    self.colors.insert(*out_id, c);
                }
            }
            RcEvalOp::FloatExpr(expr) => {
                if self.overridden_floats.contains(&expr.id) {
                    return;
                }
                self.refresh_float_arrays(doc);
                let floats_ref = &self.floats;
                let resolve = |w: FloatWord| resolve_float(w, floats_ref);
                let target = eval_float_expr_with_resolver(
                    &expr.words,
                    &resolve,
                    &self.float_arrays,
                    &[],
                    &mut self.rng,
                );
                let val = if animations_enabled {
                    if let Some(anim) = self.float_anims.get_mut(&expr.id) {
                        let out = anim.evaluate(target, self.frame_anim_secs);
                        if anim.is_animating(self.frame_anim_secs) {
                            self.has_active_animations = true;
                        }
                        out
                    } else {
                        target
                    }
                } else {
                    target
                };
                if val.is_finite() {
                    self.floats.insert(expr.id, val);
                }
            }
            RcEvalOp::IntExpr(expr) => {
                if self.overridden_integers.contains(&expr.out_id) {
                    return;
                }
                let v = eval_int_expr(expr.mask, &expr.values, &self.integers);
                self.integers.insert(expr.out_id, v);
                self.floats.insert(expr.out_id, v as f32);
            }
            RcEvalOp::ColorExpr(expr) => {
                if !self.overridden_colors.contains(&expr.out_id) {
                    let c = eval_color_expr(expr, &self.colors, &self.floats);
                    self.colors.insert(expr.out_id, c);
                }
            }
            RcEvalOp::ColorAttr(attr) => {
                let argb = self.colors.get(&attr.color_id).copied().unwrap_or(0);
                self.floats
                    .insert(attr.out_id, eval_color_attr(attr.attr_type, argb));
            }
            RcEvalOp::TextOp(top) => self.execute_text_op(top, doc),
            RcEvalOp::TextMeasure {
                out_id,
                text_id,
                measure_type,
                text_size,
            } => {
                let text = self.texts.get(text_id).map(String::as_str).unwrap_or("");
                let size = self.resolve_word_finite(*text_size);
                let size = if size > 0.0 { size } else { 16.0 };
                self.floats
                    .insert(*out_id, eval_text_measure(text, size, *measure_type));
            }
            RcEvalOp::BitmapTextMeasure {
                out_id,
                text_id,
                bitmap_font_id,
                measure_type,
                glyph_spacing,
            } => {
                if let Some(font) = doc.bitmap_fonts.get(bitmap_font_id) {
                    let text = self.texts.get(text_id).map(String::as_str).unwrap_or("");
                    let spacing = self.resolve_word_finite(*glyph_spacing);
                    let bounds = measure_bitmap_text(font, text, spacing);
                    self.floats
                        .insert(*out_id, bitmap_text_measure_value(bounds, *measure_type));
                }
            }
            RcEvalOp::TextAttr {
                out_id,
                text_id,
                attr_type,
                text_size,
            } => {
                let text = self.texts.get(text_id).map(String::as_str).unwrap_or("");
                let size = self.resolve_word_finite(*text_size);
                let size = if size > 0.0 { size } else { 16.0 };
                self.floats
                    .insert(*out_id, eval_text_attribute(text, size, *attr_type));
            }
            RcEvalOp::ImageAttr {
                out_id,
                image_id,
                attr_type,
            } => {
                if let Some(bm) = doc.bitmaps.get(image_id) {
                    let v = match *attr_type {
                        0 => bm.width as f32,
                        1 => bm.height as f32,
                        _ => 0.0,
                    };
                    self.floats.insert(*out_id, v);
                }
            }
            RcEvalOp::TimeAttr {
                out_id,
                time_id,
                attr_type,
                arg_ids,
            } => {
                if let Some(v) = eval_time_attribute(
                    *attr_type,
                    *time_id,
                    arg_ids,
                    &self.longs,
                    self.frame_wall_millis,
                    self.doc_load_millis,
                ) {
                    self.floats.insert(*out_id, v);
                }
            }
            RcEvalOp::IdLookup {
                out_id,
                list_id,
                index,
            } => {
                let idx = self.resolve_word_finite(*index).max(0.0) as usize;
                if let Some(list) = doc.id_lists.get(list_id)
                    && let Some(&val) = list.get(idx)
                {
                    self.set_int_var(*out_id, val);
                }
            }
            RcEvalOp::DataMapLookup {
                out_id,
                map_id,
                key_text_id,
            } => {
                let key = self.texts.get(key_text_id).cloned().unwrap_or_default();
                if let Some(map) = doc.id_maps.get(map_id)
                    && let Some(entry) = map.entries.iter().find(|e| e.name == key)
                {
                    match entry.value_type {
                        id_map_type::STRING => {
                            if let Some(s) = self.texts.get(&entry.value_id).cloned() {
                                self.texts.insert(*out_id, s);
                            }
                        }
                        id_map_type::INT => {
                            let v = self.integers.get(&entry.value_id).copied().unwrap_or(0);
                            self.set_int_var(*out_id, v);
                        }
                        id_map_type::FLOAT => {
                            let v = self.floats.get(&entry.value_id).copied().unwrap_or(0.0);
                            self.floats.insert(*out_id, v);
                        }
                        id_map_type::LONG => {
                            let v = self.longs.get(&entry.value_id).copied().unwrap_or(0) as i32;
                            self.set_int_var(*out_id, v);
                        }
                        id_map_type::BOOLEAN => {
                            let v = i32::from(
                                self.booleans.get(&entry.value_id).copied().unwrap_or(false),
                            );
                            self.set_int_var(*out_id, v);
                        }
                        _ => {}
                    }
                }
            }
            RcEvalOp::DynamicFloatList { id, length } => {
                let len = (self.resolve_word_finite(*length) as i32).clamp(0, 65_536) as usize;
                let needs_alloc = self
                    .dynamic_float_lists
                    .get(id)
                    .is_none_or(|v| v.len() != len);
                if needs_alloc {
                    self.dynamic_float_lists.insert(*id, vec![0.0; len]);
                }
                if let Some(v) = self.dynamic_float_lists.get(id) {
                    self.float_arrays.insert(*id, v.clone());
                }
            }
            RcEvalOp::UpdateDynamicFloatList {
                list_id,
                index,
                value,
            } => {
                let idx = self.resolve_word_finite(*index) as i32;
                let val = self.resolve_word(*value);
                if idx >= 0
                    && let Some(arr) = self.dynamic_float_lists.get_mut(list_id)
                    && let Some(slot) = arr.get_mut(idx as usize)
                {
                    *slot = val;
                    let cloned = arr.clone();
                    self.float_arrays.insert(*list_id, cloned);
                }
            }
            RcEvalOp::MatrixExpr { id, words, .. } => {
                let floats_ref = &self.floats;
                let resolve = |w: FloatWord| resolve_float(w, floats_ref);
                let mat = evaluate_matrix_expr(words, &resolve);
                self.computed_matrices.insert(*id, mat);
            }
            RcEvalOp::MatrixVectorMath {
                math_type,
                matrix_id,
                outputs,
                inputs,
            } => {
                let mat = self.matrix_4x4(doc, *matrix_id);
                let resolved_in: Vec<f32> = inputs
                    .iter()
                    .map(|&w| resolve_float(w, &self.floats))
                    .collect();
                let out = eval_matrix_vector_math(*math_type, &mat, &resolved_in, outputs.len());
                for (&out_id, &val) in outputs.iter().zip(out.iter()) {
                    self.floats.insert(out_id, val);
                }
            }
            RcEvalOp::PathCreate { id, sx, sy } => {
                let x = self.resolve_word_finite(*sx);
                let y = self.resolve_word_finite(*sy);
                let even_odd = ((*id >> 24) & 0xff) == 1;
                let words = vec![
                    FloatWord::path_command_word(path_cmd::MOVE),
                    FloatWord::literal(x),
                    FloatWord::literal(y),
                ];
                self.computed_paths.insert(
                    *id,
                    RcPath {
                        id: *id,
                        even_odd,
                        words,
                    },
                );
            }
            RcEvalOp::PathAppend { id, words } => {
                let resolved: Vec<FloatWord> = words
                    .iter()
                    .map(|&w| {
                        if w.reference_id().is_some() {
                            FloatWord::literal(resolve_float(w, &self.floats))
                        } else {
                            w
                        }
                    })
                    .collect();
                self.computed_paths
                    .entry(*id)
                    .or_insert_with(|| RcPath {
                        id: *id,
                        even_odd: false,
                        words: Vec::new(),
                    })
                    .words
                    .extend(resolved);
            }
            RcEvalOp::PathTween {
                out_id,
                p1,
                p2,
                tween,
            } => {
                let t = self.resolve_word_finite(*tween);
                let path1 = self
                    .computed_paths
                    .get(p1)
                    .or_else(|| doc.paths.get(p1))
                    .cloned();
                let path2 = self
                    .computed_paths
                    .get(p2)
                    .or_else(|| doc.paths.get(p2))
                    .cloned();
                if let (Some(a), Some(b)) = (path1, path2) {
                    let floats_ref = &self.floats;
                    let resolve = |w: FloatWord| resolve_float(w, floats_ref);
                    let out = tween_paths(*out_id, &a, &b, t, &resolve);
                    self.computed_paths.insert(*out_id, out);
                }
            }
            RcEvalOp::PathCombine { out_id, p1, p2, op } => {
                let path1 = self
                    .computed_paths
                    .get(p1)
                    .or_else(|| doc.paths.get(p1))
                    .cloned();
                let path2 = self
                    .computed_paths
                    .get(p2)
                    .or_else(|| doc.paths.get(p2))
                    .cloned();
                if let (Some(a), Some(b)) = (path1, path2) {
                    let out = combine_paths(*out_id, &a, &b, *op);
                    self.computed_paths.insert(*out_id, out);
                }
            }
            RcEvalOp::PathExpr {
                id,
                flags,
                min,
                max,
                count,
                expr_x,
                expr_y,
            } => {
                self.refresh_float_arrays(doc);
                let min_v = self.resolve_word_finite(*min);
                let max_v = self.resolve_word_finite(*max);
                let count_v = self.resolve_word_finite(*count);
                let floats_ref = &self.floats;
                let resolve = |w: FloatWord| resolve_float(w, floats_ref);
                let path = generate_path_expr(
                    *id,
                    *flags,
                    min_v,
                    max_v,
                    count_v,
                    expr_x,
                    expr_y,
                    &resolve,
                    &self.float_arrays,
                    &mut self.rng,
                );
                self.computed_paths.insert(*id, path);
            }
            RcEvalOp::Conditional {
                uid,
                cond_type,
                left,
                right,
                body,
            } => {
                if self.evaluate_conditional(*uid, *cond_type, *left, *right) {
                    for sub in body {
                        self.execute_eval_op(
                            sub,
                            doc,
                            theme,
                            current_theme_filter,
                            animations_enabled,
                            depth + 1,
                        );
                    }
                }
            }
            RcEvalOp::Loop {
                index_id,
                from,
                step,
                until,
                body,
            } => {
                let from_v = self.resolve_word_finite(*from);
                let step_v = self.resolve_word_finite(*step);
                let until_v = self.resolve_word_finite(*until);
                if step_v.abs() < 1e-6 {
                    return;
                }
                let mut cur = from_v;
                let mut iters = 0;
                while iters < 2048
                    && ((step_v > 0.0 && cur < until_v) || (step_v < 0.0 && cur > until_v))
                {
                    self.floats.insert(*index_id, cur);
                    self.integers.insert(*index_id, cur as i32);
                    for sub in body {
                        self.execute_eval_op(
                            sub,
                            doc,
                            theme,
                            current_theme_filter,
                            animations_enabled,
                            depth + 1,
                        );
                    }
                    cur += step_v;
                    iters += 1;
                }
            }
            RcEvalOp::Impulse {
                uid,
                duration,
                start_at,
                init_ops,
                process_ops,
            } => {
                let dur = self.resolve_word_finite(*duration);
                let start = self.resolve_word_finite(*start_at);
                let now = self.frame_anim_secs;
                let timeline = self.impulse_timelines.entry(*uid).or_default();
                let phase = timeline.evaluate(now, start, dur);
                match phase {
                    ImpulsePhase::Initialize => {
                        self.has_active_animations = true;
                        for sub in init_ops {
                            self.execute_eval_op(
                                sub,
                                doc,
                                theme,
                                current_theme_filter,
                                animations_enabled,
                                depth + 1,
                            );
                        }
                    }
                    ImpulsePhase::Process => {
                        self.has_active_animations = true;
                        for sub in process_ops {
                            self.execute_eval_op(
                                sub,
                                doc,
                                theme,
                                current_theme_filter,
                                animations_enabled,
                                depth + 1,
                            );
                        }
                    }
                    ImpulsePhase::Waiting | ImpulsePhase::Idle => {}
                }
            }
            RcEvalOp::FunctionCall { id, args } => {
                if let Some(fdef) = doc.functions.get(id) {
                    let arg_vals: Vec<f32> = args
                        .iter()
                        .map(|&w| resolve_float(w, &self.floats))
                        .collect();
                    let saved: Vec<(i32, Option<f32>)> = fdef
                        .arg_ids
                        .iter()
                        .map(|&aid| (aid, self.floats.get(&aid).copied()))
                        .collect();
                    for (&aid, &val) in fdef.arg_ids.iter().zip(arg_vals.iter()) {
                        self.floats.insert(aid, val);
                    }
                    for sub in &fdef.body {
                        self.execute_eval_op(
                            sub,
                            doc,
                            theme,
                            current_theme_filter,
                            animations_enabled,
                            depth + 1,
                        );
                    }
                    for (aid, prev) in saved {
                        if let Some(v) = prev {
                            self.floats.insert(aid, v);
                        } else {
                            self.floats.remove(&aid);
                        }
                    }
                }
            }
            RcEvalOp::ParticleReseed { id } => {
                self.refresh_float_arrays(doc);
                self.particle_runtime
                    .reseed(*id, &self.floats, &self.float_arrays);
            }
            RcEvalOp::ParticleLoop { spec, body } => {
                self.refresh_float_arrays(doc);
                self.particle_runtime.begin_frame(
                    &doc.particle_defines,
                    &self.floats,
                    &self.float_arrays,
                );
                if let Some(def) = doc.particle_defines.iter().find(|d| d.id == spec.id) {
                    let particles = self.particle_runtime.snapshot(spec.id);
                    if !particles.is_empty() {
                        self.has_active_animations = true;
                    }
                    let var_ids = def.variable_ids.clone();
                    for p in &particles {
                        for (&vid, &val) in var_ids.iter().zip(p.iter()) {
                            self.floats.insert(vid, val);
                        }
                        for sub in body {
                            self.execute_eval_op(
                                sub,
                                doc,
                                theme,
                                current_theme_filter,
                                animations_enabled,
                                depth + 1,
                            );
                        }
                    }
                }
            }
            RcEvalOp::ParticleCompare { .. }
            | RcEvalOp::VectorExpr(_)
            | RcEvalOp::RunAction { .. }
            | RcEvalOp::WakeIn { .. }
            | RcEvalOp::DebugMessage { .. }
            | RcEvalOp::HapticFeedback { .. }
            | RcEvalOp::PlaySound { .. } => {}
        }
    }

    pub fn execute_text_op(&mut self, top: &RcTextOp, doc: &RcDocument) {
        match top {
            RcTextOp::FromFloat {
                out_id,
                value,
                digits_before,
                digits_after,
                flags,
            } => {
                if !self.overridden_texts.contains(out_id) {
                    let v = self.resolve_word_finite(*value);
                    let s = format_text_from_float(v, *digits_before, *digits_after, *flags);
                    self.texts.insert(*out_id, s);
                }
            }
            RcTextOp::Merge {
                out_id,
                left_id,
                right_id,
            } => {
                if !self.overridden_texts.contains(out_id) {
                    let left = self.texts.get(left_id).cloned().unwrap_or_default();
                    let right = self.texts.get(right_id).cloned().unwrap_or_default();
                    self.texts.insert(*out_id, format!("{left}{right}"));
                }
            }
            RcTextOp::Lookup {
                out_id,
                list_id,
                index,
            } => {
                if !self.overridden_texts.contains(out_id) {
                    let idx = self.resolve_word_finite(*index).max(0.0) as usize;
                    if let Some(list) = doc.id_lists.get(list_id)
                        && let Some(&tid) = list.get(idx)
                        && let Some(s) = self.texts.get(&tid).cloned()
                    {
                        self.texts.insert(*out_id, s);
                    }
                }
            }
            RcTextOp::LookupInt {
                out_id,
                list_id,
                index_id,
            } => {
                if !self.overridden_texts.contains(out_id) {
                    let idx = self.integers.get(index_id).copied().unwrap_or(0).max(0) as usize;
                    if let Some(list) = doc.id_lists.get(list_id)
                        && let Some(&tid) = list.get(idx)
                        && let Some(s) = self.texts.get(&tid).cloned()
                    {
                        self.texts.insert(*out_id, s);
                    }
                }
            }
            RcTextOp::Transform {
                out_id,
                text_id,
                start,
                length,
                op,
            } => {
                if !self.overridden_texts.contains(out_id) {
                    let src = self.texts.get(text_id).cloned().unwrap_or_default();
                    let s = self.resolve_word_finite(*start) as i32;
                    let len = self.resolve_word_finite(*length) as i32;
                    self.texts
                        .insert(*out_id, apply_text_transform(&src, s, len, *op));
                }
            }
            RcTextOp::Subtext {
                out_id,
                text_id,
                start,
                length,
            } => {
                if !self.overridden_texts.contains(out_id) {
                    let src = self.texts.get(text_id).cloned().unwrap_or_default();
                    let s = self.resolve_word_finite(*start) as i32;
                    let len = self.resolve_word_finite(*length) as i32;
                    self.texts.insert(*out_id, apply_text_subtext(&src, s, len));
                }
            }
            RcTextOp::Length { out_id, text_id } => {
                let len = self
                    .texts
                    .get(text_id)
                    .map(|s| s.chars().count() as f32)
                    .unwrap_or(0.0);
                self.floats.insert(*out_id, len);
                self.integers.insert(*out_id, len as i32);
            }
        }
    }

    pub fn ensure_mesh_2d(&mut self, spec: &RcAddMesh2D, doc: &RcDocument) {
        self.refresh_float_arrays(doc);
        let floats_ref = &self.floats;
        let resolve = |w: FloatWord| resolve_float(w, floats_ref);
        let geom = expand_mesh2d(spec, &resolve, &self.float_arrays, &mut self.rng);
        self.computed_meshes_2d.insert(spec.mesh_id, geom);
    }
}

/// Complete Rune application state for a Remote Compose document.
pub struct RcPlayerState {
    pub doc: Arc<RcDocument>,
    pub store: RcRuntimeStore,
    pub theme: RcThemeMode,
    pub density: f32,
    pub viewport: (f32, f32),
    pub bitmaps: HashMap<i32, Pixels>,
    pub textures_3d: HashMap<i32, Rc3DTexture>,
    pub orbit_3d: Rc3DOrbit,
    pub wireframe_3d: bool,
    pub events: Vec<RcHostEvent>,
    pub frame_count: u64,
    pub start_wall_millis: i64,
}

impl RcPlayerState {
    pub fn new(doc: Arc<RcDocument>) -> Self {
        let now_millis = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as i64)
            .unwrap_or(0);
        let (bitmaps, textures_3d) = decode_doc_bitmaps(&doc);
        let store = RcRuntimeStore::from_doc(&doc, now_millis);
        let viewport = compute_logical_size(&doc, 1.0);
        let mut state = Self {
            doc,
            store,
            theme: RcThemeMode::Light,
            density: 1.0,
            viewport,
            bitmaps,
            textures_3d,
            orbit_3d: Rc3DOrbit::default(),
            wireframe_3d: false,
            events: Vec::new(),
            frame_count: 0,
            start_wall_millis: now_millis,
        };
        state.evaluate_frame(0.0);
        state
    }

    pub fn from_bytes(bytes: &[u8]) -> Result<Self, WireError> {
        let doc = Arc::new(rc_player_core::decode_document(bytes)?);
        Ok(Self::new(doc))
    }

    pub fn logical_size(&self) -> (f32, f32) {
        compute_logical_size(&self.doc, self.density)
    }

    /// Scale factor converting wire units into Rune logical points (`1.0` for DP documents,
    /// `1.0 / density_at_generation` for pixel-space documents).
    pub fn unit_scale(&self) -> f32 {
        logical_unit_scale(&self.doc.header)
    }

    pub fn is_animated(&self) -> bool {
        self.doc.uses_moving_system_vars || self.store.has_active_animations
    }

    pub fn set_theme(&mut self, theme: RcThemeMode) {
        if self.theme != theme {
            self.theme = theme;
            let t = self.store.frame_anim_secs;
            self.evaluate_frame(t);
        }
    }

    pub fn toggle_theme(&mut self) {
        self.set_theme(self.theme.toggle());
    }

    pub fn set_viewport(&mut self, width: f32, height: f32, density: f32) {
        let density = if density.is_finite() && density > 0.0 {
            density
        } else {
            1.0
        };
        self.viewport = (width.max(1.0), height.max(1.0));
        self.density = density;
    }

    pub fn reset(&mut self) {
        self.store = RcRuntimeStore::from_doc(&self.doc, self.start_wall_millis);
        self.orbit_3d = Rc3DOrbit::default();
        self.events.clear();
        self.frame_count = 0;
        self.evaluate_frame(0.0);
    }

    pub fn set_float_override(&mut self, id: i32, value: f32) {
        self.store.overridden_floats.insert(id);
        self.store.set_float_var(id, value);
        let t = self.store.frame_anim_secs;
        self.evaluate_frame(t);
    }

    pub fn set_int_override(&mut self, id: i32, value: i32) {
        self.store.overridden_integers.insert(id);
        self.store.set_int_var(id, value);
        let t = self.store.frame_anim_secs;
        self.evaluate_frame(t);
    }

    pub fn set_text_override(&mut self, id: i32, value: impl Into<String>) {
        self.store.overridden_texts.insert(id);
        self.store.texts.insert(id, value.into());
        let t = self.store.frame_anim_secs;
        self.evaluate_frame(t);
    }

    pub fn set_color_override(&mut self, id: i32, argb: u32) {
        self.store.overridden_colors.insert(id);
        self.store.colors.insert(id, argb);
        let t = self.store.frame_anim_secs;
        self.evaluate_frame(t);
    }

    /// Evaluates all document and node expressions for the given animation time `elapsed_secs`.
    pub fn evaluate_frame(&mut self, elapsed_secs: f32) {
        self.frame_count += 1;
        self.store.has_active_animations = self.doc.uses_moving_system_vars;
        self.store.frame_anim_secs = elapsed_secs;
        self.store.frame_wall_millis =
            self.start_wall_millis + (elapsed_secs as f64 * 1000.0) as i64;

        // Populate system variables
        let cal = CalendarSnapshot::from_epoch_millis_utc(self.store.frame_wall_millis);
        self.store
            .floats
            .insert(system_var::CONTINUOUS_SEC, elapsed_secs);
        self.store
            .floats
            .insert(system_var::ANIMATION_TIME, elapsed_secs);
        self.store
            .floats
            .insert(system_var::TIME_IN_SEC, cal.second as f32);
        self.store
            .floats
            .insert(system_var::TIME_IN_MIN, cal.minute as f32);
        self.store
            .floats
            .insert(system_var::TIME_IN_HR, cal.hour as f32);
        self.store
            .floats
            .insert(system_var::DAY_OF_MONTH, cal.day_of_month as f32);
        self.store
            .floats
            .insert(system_var::CALENDAR_MONTH, cal.month as f32);
        self.store.floats.insert(system_var::YEAR, cal.year as f32);
        self.store
            .floats
            .insert(system_var::WEEK_DAY, cal.iso_day_of_week as f32);
        self.store
            .floats
            .insert(system_var::DAY_OF_YEAR, cal.day_of_year as f32);
        self.store
            .floats
            .insert(system_var::WINDOW_WIDTH, self.viewport.0);
        self.store
            .floats
            .insert(system_var::WINDOW_HEIGHT, self.viewport.1);
        self.store.floats.insert(system_var::DENSITY, self.density);
        if let Some((tx, ty)) = self.store.touch_pos {
            self.store.floats.insert(system_var::TOUCH_POS_X, tx);
            self.store.floats.insert(system_var::TOUCH_POS_Y, ty);
        }
        self.store
            .floats
            .insert(system_var::TOUCH_VEL_X, self.store.touch_vel.0);
        self.store
            .floats
            .insert(system_var::TOUCH_VEL_Y, self.store.touch_vel.1);

        let doc = Arc::clone(&self.doc);
        let theme = self.theme;
        let mut theme_filter = -1;
        for op in &doc.eval_ops {
            self.store
                .execute_eval_op(op, &doc, theme, &mut theme_filter, true, 0);
        }

        // Evaluate node-local eval_ops recursively
        self.eval_node_ops(&doc.root, &doc, theme);
    }

    fn eval_node_ops(&mut self, node: &RcNode, doc: &RcDocument, theme: RcThemeMode) {
        if !theme.matches_filter(node.theme_filter) {
            return;
        }
        if let Some((uid, cond_type, left, right)) = node.conditional_guard
            && !self.store.evaluate_conditional(uid, cond_type, left, right)
        {
            return;
        }
        let mut filter = node.theme_filter;
        for op in &node.eval_ops {
            self.store
                .execute_eval_op(op, doc, theme, &mut filter, true, 0);
        }
        for child in &node.children {
            self.eval_node_ops(child, doc, theme);
        }
    }

    /// Dispatches a slice of Remote Compose actions (e.g. from Click, DoubleClick, TouchDown).
    pub fn dispatch_actions(&mut self, actions: &[RcAction]) {
        if actions.is_empty() {
            return;
        }
        let doc = Arc::clone(&self.doc);
        let mut mutated = false;
        for action in actions {
            match action {
                RcAction::HostAction { action_id } => {
                    let ev = RcHostEvent::HostAction {
                        action_id: *action_id,
                    };
                    self.store.host_actions.push(RcHostActionRecord {
                        name: format!("action:{action_id}"),
                        value: RcHostActionValue::Int(*action_id),
                    });
                    self.push_event(ev);
                }
                RcAction::HostNamedAction {
                    name_text_id,
                    value_type,
                    value_id,
                } => {
                    let name = self
                        .store
                        .texts
                        .get(name_text_id)
                        .cloned()
                        .unwrap_or_else(|| format!("named:{name_text_id}"));
                    let (val_str, val_rec) = match *value_type {
                        0 => (None, RcHostActionValue::None),
                        1 => {
                            let v = self.store.floats.get(value_id).copied().unwrap_or(0.0);
                            (Some(format!("{v}")), RcHostActionValue::Float(v))
                        }
                        2 => {
                            let v = self.store.integers.get(value_id).copied().unwrap_or(0);
                            (Some(format!("{v}")), RcHostActionValue::Int(v))
                        }
                        3 => {
                            let s = self.store.texts.get(value_id).cloned().unwrap_or_default();
                            (Some(s.clone()), RcHostActionValue::Text(s))
                        }
                        _ => (None, RcHostActionValue::None),
                    };
                    self.store.host_actions.push(RcHostActionRecord {
                        name: name.clone(),
                        value: val_rec,
                    });
                    self.push_event(RcHostEvent::HostNamedAction {
                        name,
                        value: val_str,
                    });
                }
                RcAction::HostMetadataAction {
                    action_id,
                    metadata_text_id,
                } => {
                    let metadata = self
                        .store
                        .texts
                        .get(metadata_text_id)
                        .cloned()
                        .unwrap_or_default();
                    self.store.host_actions.push(RcHostActionRecord {
                        name: format!("metadata:{action_id}"),
                        value: RcHostActionValue::Text(metadata.clone()),
                    });
                    self.push_event(RcHostEvent::HostMetadataAction {
                        action_id: *action_id,
                        metadata,
                    });
                }
                RcAction::ValueIntChange { target_id, value } => {
                    self.store.overridden_integers.insert(*target_id);
                    self.store.set_int_var(*target_id, *value);
                    mutated = true;
                    self.push_event(RcHostEvent::StateMutated {
                        summary: format!("int#{target_id} = {value}"),
                    });
                }
                RcAction::ValueIntExprChange { target_id, expr_id } => {
                    if let Some(expr) = doc.int_expressions.iter().find(|e| e.out_id == *expr_id) {
                        let v = eval_int_expr(expr.mask, &expr.values, &self.store.integers);
                        self.store.overridden_integers.insert(*target_id);
                        self.store.set_int_var(*target_id, v);
                        mutated = true;
                        self.push_event(RcHostEvent::StateMutated {
                            summary: format!("int#{target_id} = {v}"),
                        });
                    }
                }
                RcAction::ValueFloatChange { target_id, value } => {
                    let v = self.store.resolve_word_finite(*value);
                    self.store.overridden_floats.insert(*target_id);
                    self.store.set_float_var(*target_id, v);
                    mutated = true;
                    self.push_event(RcHostEvent::StateMutated {
                        summary: format!("float#{target_id} = {v:.2}"),
                    });
                }
                RcAction::ValueFloatExprChange { target_id, expr_id } => {
                    if let Some(expr) = doc.float_expressions.iter().find(|e| e.id == *expr_id) {
                        self.store.refresh_float_arrays(&doc);
                        let floats_ref = &self.store.floats;
                        let resolve = |w: FloatWord| resolve_float(w, floats_ref);
                        let v = eval_float_expr_with_resolver(
                            &expr.words,
                            &resolve,
                            &self.store.float_arrays,
                            &[],
                            &mut self.store.rng,
                        );
                        if v.is_finite() {
                            self.store.overridden_floats.insert(*target_id);
                            self.store.set_float_var(*target_id, v);
                            mutated = true;
                            self.push_event(RcHostEvent::StateMutated {
                                summary: format!("float#{target_id} = {v:.2}"),
                            });
                        }
                    }
                }
                RcAction::ValueStringChange {
                    target_id,
                    value_id,
                } => {
                    let s = self.store.texts.get(value_id).cloned().unwrap_or_default();
                    self.store.overridden_texts.insert(*target_id);
                    self.store.texts.insert(*target_id, s.clone());
                    mutated = true;
                    self.push_event(RcHostEvent::StateMutated {
                        summary: format!("text#{target_id} = {s:?}"),
                    });
                }
                RcAction::HapticFeedback { .. } | RcAction::PlaySound { .. } => {}
            }
        }
        if mutated {
            let t = self.store.frame_anim_secs;
            self.evaluate_frame(t);
        }
    }

    pub fn update_scroll(&mut self, component_id: i32, offset: f32, var_id: Option<i32>) {
        self.store.scroll_offsets.insert(component_id, offset);
        if let Some(vid) = var_id {
            self.store.set_float_var(vid, offset);
            let t = self.store.frame_anim_secs;
            self.evaluate_frame(t);
        }
    }

    fn push_event(&mut self, ev: RcHostEvent) {
        self.events.push(ev);
        if self.events.len() > 64 {
            let drop_n = self.events.len() - 64;
            self.events.drain(0..drop_n);
        }
    }
}

/// Converts wire units into logical Rune points:
/// - `DP` (`density_behavior == 2`): coordinates are already in logical dp (`1.0`).
/// - `LEGACY` / `PIXELS`: coordinates were captured at `density_at_generation` (`1.0 / density`).
pub fn logical_unit_scale(header: &RcHeader) -> f32 {
    if header.density_behavior == density_behavior::DP {
        1.0
    } else if header.density_at_generation.is_finite() && header.density_at_generation > 0.0 {
        1.0 / header.density_at_generation
    } else {
        1.0
    }
}

fn compute_logical_size(doc: &RcDocument, _density: f32) -> (f32, f32) {
    let raw_w = doc.header.width.max(1) as f32;
    let raw_h = doc.header.height.max(1) as f32;
    let scale = logical_unit_scale(&doc.header);
    ((raw_w * scale).max(1.0), (raw_h * scale).max(1.0))
}

fn decode_doc_bitmaps(doc: &RcDocument) -> (HashMap<i32, Pixels>, HashMap<i32, Rc3DTexture>) {
    let mut pixels_map = HashMap::new();
    let mut textures_3d = HashMap::new();

    for (&id, bm) in &doc.bitmaps {
        if let Some((w, h, rgba)) = decode_rc_bitmap_to_rgba(bm) {
            let pixels_argb: Vec<u32> = rgba
                .as_chunks::<4>()
                .0
                .iter()
                .map(|px| {
                    ((px[3] as u32) << 24)
                        | ((px[0] as u32) << 16)
                        | ((px[1] as u32) << 8)
                        | (px[2] as u32)
                })
                .collect();
            textures_3d.insert(
                id,
                Rc3DTexture {
                    width: w as usize,
                    height: h as usize,
                    pixels_argb,
                },
            );
            pixels_map.insert(id, Pixels::from_rgba(w, h, rgba));
        }
    }
    (pixels_map, textures_3d)
}

fn decode_rc_bitmap_to_rgba(bm: &RcBitmap) -> Option<(u32, u32, Vec<u8>)> {
    if bm.data.is_empty() {
        return None;
    }
    // Encoding 0 or 1: PNG / JPEG / WebP encoded bytes; try image crate first.
    if let Ok(dyn_img) = image::load_from_memory(&bm.data) {
        let rgba = dyn_img.to_rgba8();
        let (w, h) = rgba.dimensions();
        return Some((w, h, rgba.into_raw()));
    }
    // Raw RGBA / ARGB pixel buffer fallback if dimensions match.
    let expected = (bm.width as usize).saturating_mul(bm.height as usize) * 4;
    if expected > 0 && bm.data.len() == expected {
        return Some((bm.width, bm.height, bm.data.clone()));
    }
    // Raw alpha-8 mask fallback
    let expected_a8 = (bm.width as usize).saturating_mul(bm.height as usize);
    if expected_a8 > 0 && bm.data.len() == expected_a8 {
        let mut rgba = Vec::with_capacity(expected_a8 * 4);
        for &a in &bm.data {
            rgba.extend_from_slice(&[255, 255, 255, a]);
        }
        return Some((bm.width, bm.height, rgba));
    }
    None
}
