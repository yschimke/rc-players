//! GPUI reactive state entity (`RcDocumentState`) and per-frame evaluated snapshot.
//!
//! Following GPUI's model/view design, all mutable Remote Compose document state lives in a GPUI
//! `Entity<RcDocumentState>` managed by `App`. Views subscribe via `cx.observe` / `cx.subscribe`,
//! and interactive actions mutate state through `entity.update(cx, ...)` with `cx.notify()` and
//! `cx.emit(RcHostEvent)`.

use std::collections::HashMap;
use std::sync::Arc;
use std::time::{Instant, SystemTime, UNIX_EPOCH};

use gpui::{Context, EventEmitter, Hsla, RenderImage, rgba};
use image::{Frame, RgbaImage};
use smallvec::smallvec;

use crate::expr::{
    apply_text_subtext, apply_text_transform, eval_color_attr, eval_color_expr, eval_float_expr,
    eval_int_expr, format_text_from_float, resolve_float,
};
use crate::model::*;
use crate::three_d::{Rc3DOrbit, Rc3DTexture};
use crate::wire::{FloatWord, density_behavior, system_var};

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
}

/// Host-visible events emitted by a Remote Compose document via GPUI's `EventEmitter`.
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

/// Read-only evaluated values for one frame, shared with GPUI elements during render/prepaint/paint.
#[derive(Debug, Clone)]
pub struct RcFrameSnapshot {
    pub doc: Arc<RcDocument>,
    pub floats: HashMap<i32, f32>,
    pub integers: HashMap<i32, i32>,
    pub texts: HashMap<i32, String>,
    pub colors: HashMap<i32, u32>,
    pub float_arrays: HashMap<i32, Vec<f32>>,
    pub images: HashMap<i32, Arc<RenderImage>>,
    pub textures_3d: HashMap<i32, Arc<Rc3DTexture>>,
    pub theme: RcThemeMode,
    /// Factor converting document wire coordinates into GPUI logical `Pixels`.
    pub unit_scale: f32,
    pub viewport_width: f32,
    pub viewport_height: f32,
    pub orbit_3d: Rc3DOrbit,
    pub wireframe_3d: bool,
}

impl RcFrameSnapshot {
    pub fn float(&self, word: FloatWord) -> f32 {
        let v = resolve_float(word, &self.floats);
        if v.is_finite() { v } else { 0.0 }
    }

    /// Resolves a wire coordinate/dimension into GPUI logical pixels.
    pub fn coord(&self, word: FloatWord) -> f32 {
        self.float(word) * self.unit_scale
    }

    pub fn text(&self, id: i32) -> &str {
        self.texts.get(&id).map(String::as_str).unwrap_or("")
    }

    pub fn color_argb(&self, id: i32) -> u32 {
        self.colors.get(&id).copied().unwrap_or(0)
    }

    pub fn int_value(&self, id: i32) -> i32 {
        self.integers
            .get(&id)
            .copied()
            .or_else(|| self.floats.get(&id).map(|v| *v as i32))
            .unwrap_or(0)
    }

    pub fn theme_matches(&self, filter: i32) -> bool {
        match filter {
            -1 => true,
            -2 => self.theme == RcThemeMode::Dark,
            -3 => self.theme == RcThemeMode::Light,
            _ => true,
        }
    }
}

/// Converts an AndroidX ARGB `u32` (`0xAARRGGBB`) into a GPUI [`Hsla`] color.
pub fn argb_to_hsla(argb: u32) -> Hsla {
    let a = (argb >> 24) & 0xff;
    let r = (argb >> 16) & 0xff;
    let g = (argb >> 8) & 0xff;
    let b = argb & 0xff;
    // GPUI's `rgba` takes `0xRRGGBBAA`.
    rgba((r << 24) | (g << 16) | (b << 8) | a).into()
}

/// Converts an AndroidX ARGB `u32` with an additional opacity multiplier into a GPUI [`Hsla`].
pub fn argb_with_alpha(argb: u32, alpha: f32) -> Hsla {
    let base = argb_to_hsla(argb);
    let clamped = if alpha.is_finite() {
        alpha.clamp(0.0, 1.0)
    } else {
        1.0
    };
    base.opacity(clamped)
}

/// GPUI-managed reactive entity owning a decoded Remote Compose document's live runtime state.
pub struct RcDocumentState {
    doc: Arc<RcDocument>,
    theme: RcThemeMode,
    floats: HashMap<i32, f32>,
    integers: HashMap<i32, i32>,
    texts: HashMap<i32, String>,
    colors: HashMap<i32, u32>,
    images: HashMap<i32, Arc<RenderImage>>,
    textures_3d: HashMap<i32, Arc<Rc3DTexture>>,
    started_at: Instant,
    last_tick_at: Instant,
    viewport_width: f32,
    viewport_height: f32,
    host_density: f32,
    orbit_3d: Rc3DOrbit,
    wireframe_3d: bool,
    event_log: Vec<String>,
}

impl EventEmitter<RcHostEvent> for RcDocumentState {}

impl RcDocumentState {
    pub fn new(doc: Arc<RcDocument>) -> Self {
        let (images, textures_3d) = decode_document_bitmaps(&doc);
        let logical_scale = logical_unit_scale(&doc.header);
        let viewport_width = doc.header.width as f32 * logical_scale;
        let viewport_height = doc.header.height as f32 * logical_scale;
        let now = Instant::now();
        let mut state = Self {
            floats: doc.floats.clone(),
            integers: doc.integers.clone(),
            texts: doc.texts.clone(),
            colors: doc.colors.clone(),
            doc,
            theme: RcThemeMode::Light,
            images,
            textures_3d,
            started_at: now,
            last_tick_at: now,
            viewport_width,
            viewport_height,
            host_density: 1.0,
            orbit_3d: Rc3DOrbit::default(),
            wireframe_3d: false,
            event_log: Vec::new(),
        };
        state.reset_variables();
        state
    }

    pub fn document(&self) -> &Arc<RcDocument> {
        &self.doc
    }

    pub fn theme(&self) -> RcThemeMode {
        self.theme
    }

    pub fn logical_size(&self) -> (f32, f32) {
        let scale = logical_unit_scale(&self.doc.header);
        (
            (self.doc.header.width as f32 * scale).max(1.0),
            (self.doc.header.height as f32 * scale).max(1.0),
        )
    }

    pub fn event_log(&self) -> &[String] {
        &self.event_log
    }

    pub fn set_viewport(&mut self, width: f32, height: f32) {
        if width.is_finite() && width > 0.0 {
            self.viewport_width = width;
        }
        if height.is_finite() && height > 0.0 {
            self.viewport_height = height;
        }
    }

    pub fn set_theme(&mut self, theme: RcThemeMode, cx: &mut Context<Self>) {
        if self.theme != theme {
            self.theme = theme;
            cx.notify();
        }
    }

    pub fn toggle_theme(&mut self, cx: &mut Context<Self>) {
        self.theme = self.theme.toggle();
        cx.notify();
    }

    pub fn reset(&mut self, cx: &mut Context<Self>) {
        self.reset_variables();
        self.started_at = Instant::now();
        self.last_tick_at = self.started_at;
        self.orbit_3d = Rc3DOrbit::default();
        self.event_log.clear();
        cx.notify();
    }

    pub fn orbit_3d(&self) -> Rc3DOrbit {
        self.orbit_3d
    }

    pub fn wireframe_3d(&self) -> bool {
        self.wireframe_3d
    }

    pub fn set_wireframe_3d(&mut self, enabled: bool) {
        self.wireframe_3d = enabled;
    }

    pub fn toggle_wireframe_3d(&mut self, cx: &mut Context<Self>) {
        self.wireframe_3d = !self.wireframe_3d;
        cx.notify();
    }

    pub fn orbit_by(&mut self, dyaw: f32, dpitch: f32, cx: &mut Context<Self>) {
        self.orbit_3d.yaw_rad += dyaw;
        self.orbit_3d.pitch_rad = (self.orbit_3d.pitch_rad + dpitch).clamp(-1.45, 1.45);
        cx.notify();
    }

    pub fn zoom_by(&mut self, factor: f32, cx: &mut Context<Self>) {
        if factor.is_finite() && factor > 0.0 {
            self.orbit_3d.zoom = (self.orbit_3d.zoom * factor).clamp(0.35, 3.5);
            cx.notify();
        }
    }

    pub fn reset_camera_3d(&mut self, cx: &mut Context<Self>) {
        if !self.orbit_3d.is_identity() {
            self.orbit_3d = Rc3DOrbit::default();
            cx.notify();
        }
    }

    pub fn tick_animation(&mut self, cx: &mut Context<Self>) {
        self.last_tick_at = Instant::now();
        cx.notify();
    }

    /// Sets a document-declared named variable (float, int, string, or color) from the host.
    pub fn set_named_float(&mut self, name: &str, value: f32, cx: &mut Context<Self>) {
        if let Some(var) = self.doc.named_variables.iter().find(|v| v.name == name) {
            self.floats.insert(var.id, value);
            self.integers.insert(var.id, value as i32);
            cx.notify();
        }
    }

    pub fn set_named_int(&mut self, name: &str, value: i32, cx: &mut Context<Self>) {
        if let Some(var) = self.doc.named_variables.iter().find(|v| v.name == name) {
            self.integers.insert(var.id, value);
            self.floats.insert(var.id, value as f32);
            cx.notify();
        }
    }

    pub fn set_named_text(&mut self, name: &str, value: String, cx: &mut Context<Self>) {
        if let Some(var) = self.doc.named_variables.iter().find(|v| v.name == name) {
            self.texts.insert(var.id, value);
            cx.notify();
        }
    }

    /// Executes a list of Remote Compose actions sequentially against live state, refreshing the
    /// evaluated snapshot after each mutation so subsequent actions observe earlier writes.
    pub fn apply_actions(&mut self, actions: &[RcAction]) -> Vec<RcHostEvent> {
        let mut emitted = Vec::new();
        if actions.is_empty() {
            return emitted;
        }
        let mut snap = self.evaluate_snapshot();
        for action in actions {
            let mut mutated = false;
            let event = match action {
                RcAction::HostAction { action_id } => RcHostEvent::HostAction {
                    action_id: *action_id,
                },
                RcAction::HostNamedAction {
                    name_text_id,
                    value_type,
                    value_id,
                } => {
                    let name = snap.text(*name_text_id).to_string();
                    let value = match *value_type {
                        0 => Some(format!(
                            "{}",
                            snap.floats.get(value_id).copied().unwrap_or(0.0)
                        )),
                        1 => Some(format!("{}", snap.int_value(*value_id))),
                        2 => Some(snap.text(*value_id).to_string()),
                        _ => None,
                    };
                    RcHostEvent::HostNamedAction { name, value }
                }
                RcAction::HostMetadataAction {
                    action_id,
                    metadata_text_id,
                } => RcHostEvent::HostMetadataAction {
                    action_id: *action_id,
                    metadata: snap.text(*metadata_text_id).to_string(),
                },
                RcAction::ValueIntChange { target_id, value } => {
                    self.integers.insert(*target_id, *value);
                    self.floats.insert(*target_id, *value as f32);
                    mutated = true;
                    RcHostEvent::StateMutated {
                        summary: format!("int[{target_id}] = {value}"),
                    }
                }
                RcAction::ValueIntExprChange { target_id, expr_id } => {
                    let v = if let Some(expr) = self
                        .doc
                        .int_expressions
                        .iter()
                        .find(|e| e.out_id == *expr_id)
                    {
                        eval_int_expr(expr.mask, &expr.values, &snap.integers)
                    } else {
                        snap.int_value(*expr_id)
                    };
                    self.integers.insert(*target_id, v);
                    self.floats.insert(*target_id, v as f32);
                    mutated = true;
                    RcHostEvent::StateMutated {
                        summary: format!("int[{target_id}] = {v} (expr #{expr_id})"),
                    }
                }
                RcAction::ValueFloatChange { target_id, value } => {
                    let v = snap.float(*value);
                    self.floats.insert(*target_id, v);
                    self.integers.insert(*target_id, v as i32);
                    mutated = true;
                    RcHostEvent::StateMutated {
                        summary: format!("float[{target_id}] = {v:.2}"),
                    }
                }
                RcAction::ValueFloatExprChange { target_id, expr_id } => {
                    let v = if let Some(expr) =
                        self.doc.float_expressions.iter().find(|e| e.id == *expr_id)
                    {
                        eval_float_expr(&expr.words, &snap.floats, &snap.float_arrays, &[])
                    } else {
                        snap.floats.get(expr_id).copied().unwrap_or(0.0)
                    };
                    self.floats.insert(*target_id, v);
                    self.integers.insert(*target_id, v as i32);
                    mutated = true;
                    RcHostEvent::StateMutated {
                        summary: format!("float[{target_id}] = {v:.2} (expr #{expr_id})"),
                    }
                }
                RcAction::ValueStringChange {
                    target_id,
                    value_id,
                } => {
                    let s = snap.text(*value_id).to_string();
                    self.texts.insert(*target_id, s.clone());
                    mutated = true;
                    RcHostEvent::StateMutated {
                        summary: format!("text[{target_id}] = {s:?}"),
                    }
                }
            };
            self.record_event(&event);
            emitted.push(event);
            if mutated {
                snap = self.evaluate_snapshot();
            }
        }
        emitted
    }

    /// Executes a list of Remote Compose actions triggered by a GPUI click/touch listener.
    pub fn dispatch_actions(&mut self, actions: &[RcAction], cx: &mut Context<Self>) {
        if actions.is_empty() {
            return;
        }
        for event in self.apply_actions(actions) {
            cx.emit(event);
        }
        cx.notify();
    }

    /// Evaluates expressions, color themes, color expressions, and derived texts into a frame snapshot.
    pub fn evaluate_snapshot(&self) -> RcFrameSnapshot {
        let mut floats = self.floats.clone();
        let mut integers = self.integers.clone();
        let mut texts = self.texts.clone();
        let mut colors = self.colors.clone();

        let unit_scale = logical_unit_scale(&self.doc.header);

        // Apply Dark theme fallbacks from `ColorTheme`.
        if self.theme == RcThemeMode::Dark {
            for (&id, &dark_argb) in &self.doc.dark_colors {
                colors.insert(id, dark_argb);
            }
        }

        // Seed system variables (viewport, density, wall clock, animation clock).
        let now = Instant::now();
        let anim_secs = now.duration_since(self.started_at).as_secs_f32();
        let delta_secs = now
            .duration_since(self.last_tick_at)
            .as_secs_f32()
            .max(1.0 / 60.0);
        let unix_secs = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_secs_f64())
            .unwrap_or(0.0);
        let secs_in_day = (unix_secs % 86_400.0) as f32;
        let hr = (secs_in_day / 3600.0).floor();
        let min = ((secs_in_day % 3600.0) / 60.0).floor();
        let sec = secs_in_day % 60.0;

        let doc_w = self.viewport_width / unit_scale;
        let doc_h = self.viewport_height / unit_scale;

        floats
            .entry(system_var::CONTINUOUS_SEC)
            .or_insert(min * 60.0 + sec);
        floats
            .entry(system_var::TIME_IN_SEC)
            .or_insert((min * 60.0 + sec).floor());
        floats
            .entry(system_var::TIME_IN_MIN)
            .or_insert(hr * 60.0 + min);
        floats.entry(system_var::TIME_IN_HR).or_insert(hr);
        floats.insert(system_var::WINDOW_WIDTH, doc_w);
        floats.insert(system_var::WINDOW_HEIGHT, doc_h);
        floats
            .entry(system_var::DENSITY)
            .or_insert(self.host_density);
        floats.insert(system_var::ANIMATION_TIME, anim_secs);
        floats.insert(system_var::ANIMATION_DELTA_TIME, delta_secs);
        floats
            .entry(system_var::FONT_SIZE)
            .or_insert(14.0 * self.host_density);
        integers
            .entry(system_var::EPOCH_SECOND)
            .or_insert(unix_secs as i32);

        // Evaluate color attributes into floats before float expressions.
        for attr in &self.doc.color_attributes {
            let argb = colors.get(&attr.color_id).copied().unwrap_or(0);
            floats.insert(attr.out_id, eval_color_attr(attr.attr_type, argb));
        }

        // Resolve static float lists.
        let mut float_arrays: HashMap<i32, Vec<f32>> = HashMap::new();
        for (&id, words) in &self.doc.float_lists {
            let resolved = words.iter().map(|&w| resolve_float(w, &floats)).collect();
            float_arrays.insert(id, resolved);
        }

        // Evaluate integer, float, and top-level vector expressions (2 passes for dependencies).
        for _ in 0..2 {
            for expr in &self.doc.int_expressions {
                let v = eval_int_expr(expr.mask, &expr.values, &integers);
                integers.insert(expr.out_id, v);
                floats.insert(expr.out_id, v as f32);
            }
            for expr in &self.doc.float_expressions {
                let v = eval_float_expr(&expr.words, &floats, &float_arrays, &[]);
                if v.is_finite() {
                    floats.insert(expr.id, v);
                    if !self.integers.contains_key(&expr.id) {
                        integers.insert(expr.id, v as i32);
                    }
                }
            }
            for vexpr in &self.doc.vector_expressions {
                crate::three_d::vector_rpn::apply_vector_expression(
                    vexpr.id,
                    vexpr.dimension,
                    &vexpr.program,
                    &mut floats,
                );
            }
        }

        // Evaluate color expressions.
        for expr in &self.doc.color_expressions {
            let c = eval_color_expr(expr, &colors, &floats);
            colors.insert(expr.out_id, c);
        }

        // Re-evaluate color attributes against updated colors.
        for attr in &self.doc.color_attributes {
            let argb = colors.get(&attr.color_id).copied().unwrap_or(0);
            floats.insert(attr.out_id, eval_color_attr(attr.attr_type, argb));
        }

        // Evaluate derived text operations in wire order.
        for op in &self.doc.text_ops {
            match op {
                RcTextOp::FromFloat {
                    out_id,
                    value,
                    digits_before,
                    digits_after,
                    flags,
                } => {
                    let v = resolve_float(*value, &floats);
                    texts.insert(
                        *out_id,
                        format_text_from_float(v, *digits_before, *digits_after, *flags),
                    );
                }
                RcTextOp::Merge {
                    out_id,
                    left_id,
                    right_id,
                } => {
                    let l = texts.get(left_id).cloned().unwrap_or_default();
                    let r = texts.get(right_id).cloned().unwrap_or_default();
                    texts.insert(*out_id, format!("{l}{r}"));
                }
                RcTextOp::Lookup {
                    out_id,
                    list_id,
                    index,
                } => {
                    let idx = resolve_float(*index, &floats).max(0.0) as usize;
                    if let Some(list) = self.doc.id_lists.get(list_id)
                        && let Some(&tid) = list.get(idx)
                        && let Some(s) = texts.get(&tid).cloned()
                    {
                        texts.insert(*out_id, s);
                    }
                }
                RcTextOp::LookupInt {
                    out_id,
                    list_id,
                    index_id,
                } => {
                    let idx = integers.get(index_id).copied().unwrap_or(0).max(0) as usize;
                    if let Some(list) = self.doc.id_lists.get(list_id)
                        && let Some(&tid) = list.get(idx)
                        && let Some(s) = texts.get(&tid).cloned()
                    {
                        texts.insert(*out_id, s);
                    }
                }
                RcTextOp::Transform {
                    out_id,
                    text_id,
                    start,
                    length,
                    op,
                } => {
                    let src = texts.get(text_id).cloned().unwrap_or_default();
                    let s = resolve_float(*start, &floats) as i32;
                    let len = resolve_float(*length, &floats) as i32;
                    texts.insert(*out_id, apply_text_transform(&src, s, len, *op));
                }
                RcTextOp::Subtext {
                    out_id,
                    text_id,
                    start,
                    length,
                } => {
                    let src = texts.get(text_id).cloned().unwrap_or_default();
                    let s = resolve_float(*start, &floats) as i32;
                    let len = resolve_float(*length, &floats) as i32;
                    texts.insert(*out_id, apply_text_subtext(&src, s, len));
                }
                RcTextOp::Length { out_id, text_id } => {
                    let len = texts
                        .get(text_id)
                        .map(|s| s.chars().count() as f32)
                        .unwrap_or(0.0);
                    floats.insert(*out_id, len);
                }
            }
        }

        RcFrameSnapshot {
            doc: self.doc.clone(),
            floats,
            integers,
            texts,
            colors,
            float_arrays,
            images: self.images.clone(),
            textures_3d: self.textures_3d.clone(),
            theme: self.theme,
            unit_scale,
            viewport_width: self.viewport_width,
            viewport_height: self.viewport_height,
            orbit_3d: self.orbit_3d,
            wireframe_3d: self.wireframe_3d,
        }
    }

    fn reset_variables(&mut self) {
        self.floats = self.doc.floats.clone();
        self.integers = self.doc.integers.clone();
        self.texts = self.doc.texts.clone();
        self.colors = self.doc.colors.clone();
    }

    fn record_event(&mut self, event: &RcHostEvent) {
        self.event_log.push(event.describe());
        if self.event_log.len() > 64 {
            self.event_log.remove(0);
        }
    }
}

/// Converts wire units into logical GPUI pixels:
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

/// Decodes embedded `.rc` bitmaps once into both GPUI's BGRA [`RenderImage`] format and
/// unpremultiplied ARGB [`Rc3DTexture`] buffers for `SET_TEXTURE_3D`.
fn decode_document_bitmaps(
    doc: &RcDocument,
) -> (
    HashMap<i32, Arc<RenderImage>>,
    HashMap<i32, Arc<Rc3DTexture>>,
) {
    let mut images = HashMap::new();
    let mut textures_3d = HashMap::new();
    for (&id, bm) in &doc.bitmaps {
        if bm.encoding != 0 || bm.data.is_empty() {
            continue;
        }
        let rgba_img: Option<RgbaImage> = match bm.pixel_type {
            // PNG / encoded image bytes
            0 | 1 | 4 => image::load_from_memory(&bm.data).ok().map(|i| i.to_rgba8()),
            // Raw RGBA8888
            3 => RgbaImage::from_raw(bm.width, bm.height, bm.data.clone()),
            // Raw alpha8
            2 => {
                let mut rgba = Vec::with_capacity(bm.data.len() * 4);
                for &a in &bm.data {
                    rgba.extend_from_slice(&[255, 255, 255, a]);
                }
                RgbaImage::from_raw(bm.width, bm.height, rgba)
            }
            _ => None,
        };
        if let Some(mut img) = rgba_img {
            let (w, h) = (img.width() as usize, img.height() as usize);
            if doc.has_3d && w > 0 && h > 0 {
                let mut pixels_argb = Vec::with_capacity(w * h);
                for px in img.as_chunks::<4>().0 {
                    let argb = ((px[3] as u32) << 24)
                        | ((px[0] as u32) << 16)
                        | ((px[1] as u32) << 8)
                        | (px[2] as u32);
                    pixels_argb.push(argb);
                }
                textures_3d.insert(
                    id,
                    Arc::new(Rc3DTexture {
                        width: w,
                        height: h,
                        pixels_argb,
                    }),
                );
            }
            // GPUI's `RenderImage` expects BGRA channel order.
            for pixel in img.as_chunks_mut::<4>().0 {
                pixel.swap(0, 2);
            }
            let frame = Frame::new(img);
            images.insert(id, Arc::new(RenderImage::new(smallvec![frame])));
        }
    }
    (images, textures_3d)
}
