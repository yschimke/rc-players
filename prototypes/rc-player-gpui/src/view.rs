//! GPUI [`Render`] view (`RcPlayerView`) that lowers a Remote Compose document tree directly into
//! idiomatic GPUI declarative elements (`div`, `img`, and [`RcCanvasElement`]).
//!
//! Layout is delegated to GPUI's Taffy engine, hit-testing and event dispatch to GPUI's
//! interactive element listeners, scrolling to GPUI scroll containers, and frame scheduling for
//! animated documents to `window.on_next_frame`.

use std::sync::Arc;

use gpui::{
    AnyElement, App, BoxShadow, Context, Div, ElementId, Entity, FontWeight, Hsla,
    InteractiveElement, IntoElement, Length, MouseButton, MouseDownEvent, MouseMoveEvent,
    MouseUpEvent, ObjectFit, ParentElement, Pixels, Point, Position, Render, ScrollDelta,
    ScrollEvent, StatefulInteractiveElement, Style, Styled, StyledImage, Subscription, Window, div,
    img, point, px, relative,
};

use crate::canvas::RcCanvasElement;
use crate::expr::pack_argb;
use crate::model::*;
use crate::state::{RcDocumentState, RcFrameSnapshot, argb_to_hsla, argb_with_alpha};
use crate::wire::{dim_type, positioning, visibility};

/// Stateful GPUI view observing an [`Entity<RcDocumentState>`] and rendering it into GPUI elements.
pub struct RcPlayerView {
    state: Entity<RcDocumentState>,
    interactive_3d: bool,
    drag_anchor: Option<Point<Pixels>>,
    _subscription: Subscription,
}

impl RcPlayerView {
    pub fn new(state: Entity<RcDocumentState>, cx: &mut Context<Self>) -> Self {
        let subscription = cx.observe(&state, |_this, _entity, cx| {
            cx.notify();
        });
        Self {
            state,
            interactive_3d: false,
            drag_anchor: None,
            _subscription: subscription,
        }
    }

    /// Enables GPUI mouse-drag orbit and scroll-wheel zoom when the document contains 3D ops.
    pub fn with_interactive_3d(mut self, enabled: bool) -> Self {
        self.interactive_3d = enabled;
        self
    }

    pub fn state(&self) -> &Entity<RcDocumentState> {
        &self.state
    }
}

impl Render for RcPlayerView {
    fn render(&mut self, window: &mut Window, cx: &mut Context<Self>) -> impl IntoElement {
        let snap = Arc::new(self.state.read(cx).evaluate_snapshot());

        // Vsync-aligned frame scheduling only when the document references moving system variables
        // (such as `ANIMATION_TIME` or `CONTINUOUS_SEC`); static documents use zero idle CPU.
        if snap.doc.uses_moving_system_vars {
            let state = self.state.clone();
            window.on_next_frame(move |_window, cx| {
                state.update(cx, |s, cx| s.tick_animation(cx));
            });
        }

        let mut id_counter = 0usize;
        let root_el = render_node(
            &snap.doc.root,
            &snap,
            &self.state,
            &mut id_counter,
            ParentAxis::None,
        );

        let (w, h) = self.state.read(cx).logical_size();
        let mut viewport = div()
            .id("rc-player-viewport")
            .relative()
            .overflow_hidden()
            .w(px(w))
            .h(px(h))
            .flex()
            .flex_col();

        if self.interactive_3d && snap.doc.has_3d {
            viewport = viewport
                .cursor_grab()
                .on_mouse_down(
                    MouseButton::Left,
                    cx.listener(|this, ev: &MouseDownEvent, _window, _cx| {
                        this.drag_anchor = Some(ev.position);
                    }),
                )
                .on_mouse_move(cx.listener(|this, ev: &MouseMoveEvent, _window, cx| {
                    if let Some(prev) = this.drag_anchor {
                        let dx = f32::from(ev.position.x - prev.x);
                        let dy = f32::from(ev.position.y - prev.y);
                        this.drag_anchor = Some(ev.position);
                        this.state
                            .update(cx, |s, cx| s.orbit_by(dx * 0.01, dy * 0.01, cx));
                    }
                }))
                .on_mouse_up(
                    MouseButton::Left,
                    cx.listener(|this, _ev: &MouseUpEvent, _window, _cx| {
                        this.drag_anchor = None;
                    }),
                )
                .on_scroll(cx.listener(|this, ev: &ScrollEvent, _window, cx| {
                    let delta_y = match ev.delta {
                        ScrollDelta::Lines(p) => p.y * 16.0,
                        ScrollDelta::Pixels(p) => f32::from(p.y),
                    };
                    if delta_y.abs() > 0.01 {
                        let factor = (1.0 + delta_y * 0.0025).clamp(0.75, 1.35);
                        this.state.update(cx, |s, cx| s.zoom_by(factor, cx));
                    }
                }));
        }

        viewport.child(root_el)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ParentAxis {
    None,
    Row,
    Column,
    BoxOverlay,
}

fn next_id(prefix: &'static str, component_id: i32, counter: &mut usize) -> ElementId {
    let idx = *counter;
    *counter += 1;
    let combined = ((idx as u64) << 32) | ((component_id as u32) as u64);
    ElementId::NamedInteger(prefix.into(), combined)
}

fn render_node(
    node: &RcNode,
    snap: &Arc<RcFrameSnapshot>,
    state: &Entity<RcDocumentState>,
    counter: &mut usize,
    parent_axis: ParentAxis,
) -> AnyElement {
    if !snap.theme_matches(node.theme_filter) {
        return div().into_any_element();
    }

    let vis = resolve_visibility(node, snap);
    if vis == visibility::GONE {
        return div().into_any_element();
    }

    // Flatten bare `LayoutContent` wrappers that have no visual/layout modifiers or draw commands.
    if matches!(node.kind, RcNodeKind::Content)
        && node.modifiers.is_empty()
        && node.draw_commands.is_empty()
        && node.children.len() == 1
    {
        return render_node(&node.children[0], snap, state, counter, parent_axis);
    }

    let has_explicit_w = node
        .modifiers
        .iter()
        .any(|m| matches!(m, RcModifier::Width { .. }));
    let has_explicit_h = node
        .modifiers
        .iter()
        .any(|m| matches!(m, RcModifier::Height { .. }));
    let needs_fill_w = has_explicit_w || (!has_explicit_w && children_request_fill_width(node));
    let needs_fill_h = has_explicit_h || (!has_explicit_h && children_request_fill_height(node));

    // Collect any draw commands directly attached to this container or its transparent `Content`
    // wrapper (e.g., Remote Compose Box/Row/Column background canvas draws such as capsule pills).
    let (bg_draws, owner_ids) = collect_container_draws(node);

    // Build the inner content element for this node kind.
    let inner = match &node.kind {
        RcNodeKind::Root => {
            let mut el = div().flex().flex_col().size_full();
            for child in flattened_children(node) {
                el = el.child(render_node(child, snap, state, counter, ParentAxis::Column));
            }
            el.into_any_element()
        }

        RcNodeKind::Content => {
            let mut el = div().relative().flex().flex_col();
            if needs_fill_w {
                el = el.w_full();
            }
            if needs_fill_h {
                el = el.h_full();
            }
            if !bg_draws.is_empty() {
                el = el.child(make_overlay_canvas(
                    node.component_id,
                    owner_ids,
                    bg_draws,
                    snap,
                    counter,
                ));
            }
            for child in flattened_children(node) {
                el = el.child(render_node(child, snap, state, counter, ParentAxis::Column));
            }
            el.into_any_element()
        }

        RcNodeKind::Box { h_pos, v_pos } | RcNodeKind::FitBox { h_pos, v_pos } => {
            render_box_container(
                node,
                *h_pos,
                *v_pos,
                needs_fill_w,
                needs_fill_h,
                bg_draws,
                owner_ids,
                snap,
                state,
                counter,
            )
        }

        RcNodeKind::Row {
            h_pos,
            v_pos,
            spaced_by,
            ..
        } => {
            let gap = snap.coord(*spaced_by).max(0.0);
            let mut el = div().relative().flex().flex_row().gap(px(gap));
            if needs_fill_w {
                el = el.w_full();
            }
            if needs_fill_h {
                el = el.h_full();
            }
            el = apply_main_axis_alignment(el, *h_pos);
            el = apply_cross_axis_alignment(el, *v_pos);
            if !bg_draws.is_empty() {
                el = el.child(make_overlay_canvas(
                    node.component_id,
                    owner_ids,
                    bg_draws,
                    snap,
                    counter,
                ));
            }
            for child in flattened_children(node) {
                el = el.child(render_node(child, snap, state, counter, ParentAxis::Row));
            }
            el.into_any_element()
        }

        RcNodeKind::Column {
            h_pos,
            v_pos,
            spaced_by,
            ..
        } => {
            let gap = snap.coord(*spaced_by).max(0.0);
            let mut el = div().relative().flex().flex_col().gap(px(gap));
            if needs_fill_w {
                el = el.w_full();
            }
            if needs_fill_h {
                el = el.h_full();
            }
            el = apply_main_axis_alignment(el, *v_pos);
            el = apply_cross_axis_alignment(el, *h_pos);
            if !bg_draws.is_empty() {
                el = el.child(make_overlay_canvas(
                    node.component_id,
                    owner_ids,
                    bg_draws,
                    snap,
                    counter,
                ));
            }
            for child in flattened_children(node) {
                el = el.child(render_node(child, snap, state, counter, ParentAxis::Column));
            }
            el.into_any_element()
        }

        RcNodeKind::Flow {
            h_pos,
            v_pos,
            spaced_by,
            ..
        } => {
            let gap = snap.coord(*spaced_by).max(0.0);
            let mut el = div().relative().flex().flex_row().flex_wrap().gap(px(gap));
            if has_explicit_w {
                el = el.w_full();
            }
            if has_explicit_h {
                el = el.h_full();
            }
            el = apply_main_axis_alignment(el, *h_pos);
            el = apply_cross_axis_alignment(el, *v_pos);
            if !bg_draws.is_empty() {
                el = el.child(make_overlay_canvas(
                    node.component_id,
                    owner_ids,
                    bg_draws,
                    snap,
                    counter,
                ));
            }
            for child in flattened_children(node) {
                el = el.child(render_node(child, snap, state, counter, ParentAxis::Row));
            }
            el.into_any_element()
        }

        RcNodeKind::State {
            h_pos,
            v_pos,
            index_id,
        } => {
            let children = flattened_children(node);
            let raw_idx = snap.int_value(*index_id);
            let active = if children.is_empty() {
                None
            } else {
                let idx = (raw_idx.max(0) as usize).min(children.len() - 1);
                Some(children[idx])
            };
            let mut el = div().relative().flex().flex_col();
            if has_explicit_w {
                el = el.w_full();
            }
            if has_explicit_h {
                el = el.h_full();
            }
            el = apply_cross_axis_alignment(el, *h_pos);
            el = apply_main_axis_alignment(el, *v_pos);
            if let Some(child) = active {
                el = el.child(render_node(child, snap, state, counter, ParentAxis::Column));
            }
            el.into_any_element()
        }

        RcNodeKind::Canvas | RcNodeKind::CanvasContent => {
            render_canvas_node(node, snap, state, counter)
        }

        RcNodeKind::Text(props) => render_text_node(props, snap),

        RcNodeKind::Image {
            bitmap_id,
            scale_type,
            alpha,
        } => render_image_node(*bitmap_id, *scale_type, *alpha, snap),

        RcNodeKind::Custom { config_id } => div()
            .px_2()
            .py_1()
            .rounded_sm()
            .border_1()
            .border_color(argb_to_hsla(0x88f5_9e0b))
            .bg(argb_to_hsla(0x22f5_9e0b))
            .text_xs()
            .text_color(argb_to_hsla(0xffb4_5309))
            .child(format!("[Custom #{config_id}]"))
            .into_any_element(),
    };

    let wrapped = apply_modifier_chain(inner, node, snap, state, counter, parent_axis);
    if vis == visibility::INVISIBLE {
        div().opacity(0.0).child(wrapped).into_any_element()
    } else {
        wrapped
    }
}

/// Collects direct canvas draw commands and owning component IDs from a container and its
/// immediate `Content` child (excluding `Canvas`/`CanvasContent`, which render via `render_canvas_node`).
fn collect_container_draws(node: &RcNode) -> (Vec<RcDrawCommand>, Vec<i32>) {
    if matches!(node.kind, RcNodeKind::Canvas | RcNodeKind::CanvasContent) {
        return (Vec::new(), Vec::new());
    }
    let mut draws = node.draw_commands.clone();
    let mut owners = vec![node.component_id];
    for child in &node.children {
        if matches!(child.kind, RcNodeKind::Content) && child.modifiers.is_empty() {
            owners.push(child.component_id);
            draws.extend(child.draw_commands.iter().cloned());
        }
    }
    (draws, owners)
}

fn make_overlay_canvas(
    component_id: i32,
    owner_ids: Vec<i32>,
    commands: Vec<RcDrawCommand>,
    snap: &Arc<RcFrameSnapshot>,
    counter: &mut usize,
) -> RcCanvasElement {
    let id = next_id("rc-bg-canvas", component_id, counter);
    let mut style = Style {
        position: Position::Absolute,
        inset: gpui::Edges::all(px(0.0).into()),
        ..Default::default()
    };
    style.size.width = Length::Definite(relative(1.0));
    style.size.height = Length::Definite(relative(1.0));
    RcCanvasElement::new(id, owner_ids, commands, snap.clone(), style)
}

#[allow(clippy::too_many_arguments)]
fn render_box_container(
    node: &RcNode,
    h_pos: i32,
    v_pos: i32,
    has_explicit_w: bool,
    has_explicit_h: bool,
    bg_draws: Vec<RcDrawCommand>,
    owner_ids: Vec<i32>,
    snap: &Arc<RcFrameSnapshot>,
    state: &Entity<RcDocumentState>,
    counter: &mut usize,
) -> AnyElement {
    let children = flattened_children(node);
    let mut el = div().relative().flex().flex_col();
    if has_explicit_w {
        el = el.w_full();
    }
    if has_explicit_h {
        el = el.h_full();
    }
    el = apply_cross_axis_alignment(el, h_pos);
    el = apply_main_axis_alignment(el, v_pos);

    if !bg_draws.is_empty() {
        el = el.child(make_overlay_canvas(
            node.component_id,
            owner_ids,
            bg_draws,
            snap,
            counter,
        ));
    }

    if children.len() <= 1 {
        if let Some(child) = children.first() {
            el = el.child(render_node(child, snap, state, counter, ParentAxis::Column));
        }
        return el.into_any_element();
    }

    // Multi-child `BoxLayout` (ZStack): first child sits in normal flow to drive intrinsic size
    // when wrapping; subsequent children overlay inside the same box aligned by (h_pos, v_pos).
    for (idx, child) in children.iter().enumerate() {
        let rendered = render_node(
            child,
            snap,
            state,
            counter,
            if idx == 0 {
                ParentAxis::Column
            } else {
                ParentAxis::BoxOverlay
            },
        );
        if idx == 0 {
            el = el.child(rendered);
        } else {
            let mut layer = div().absolute().inset_0().flex().flex_col();
            layer = apply_cross_axis_alignment(layer, h_pos);
            layer = apply_main_axis_alignment(layer, v_pos);
            el = el.child(layer.child(rendered));
        }
    }
    el.into_any_element()
}

fn render_canvas_node(
    node: &RcNode,
    snap: &Arc<RcFrameSnapshot>,
    state: &Entity<RcDocumentState>,
    counter: &mut usize,
) -> AnyElement {
    let mut commands = node.draw_commands.clone();
    let mut owner_ids = vec![node.component_id];
    let mut non_canvas_children: Vec<&RcNode> = Vec::new();
    for child in &node.children {
        if matches!(child.kind, RcNodeKind::CanvasContent | RcNodeKind::Content) {
            owner_ids.push(child.component_id);
            commands.extend(child.draw_commands.iter().cloned());
            for grand in &child.children {
                if matches!(grand.kind, RcNodeKind::CanvasContent) {
                    owner_ids.push(grand.component_id);
                    commands.extend(grand.draw_commands.iter().cloned());
                } else {
                    non_canvas_children.push(grand);
                }
            }
        } else {
            non_canvas_children.push(child);
        }
    }

    let canvas_id = next_id("rc-canvas", node.component_id, counter);
    let mut style = Style::default();
    style.size.width = Length::Definite(relative(1.0));
    style.size.height = Length::Definite(relative(1.0));

    let canvas_el = RcCanvasElement::new(canvas_id, owner_ids, commands, snap.clone(), style);

    if non_canvas_children.is_empty() {
        div()
            .relative()
            .size_full()
            .child(canvas_el)
            .into_any_element()
    } else {
        let mut container = div().relative().size_full().child(canvas_el);
        for child in non_canvas_children {
            let overlay = div()
                .absolute()
                .inset_0()
                .flex()
                .flex_col()
                .child(render_node(child, snap, state, counter, ParentAxis::Column));
            container = container.child(overlay);
        }
        container.into_any_element()
    }
}

fn render_text_node(props: &RcTextProps, snap: &RcFrameSnapshot) -> AnyElement {
    let text = snap.text(props.text_id).to_string();
    let argb = match props.color_id {
        Some(id) => snap.color_argb(id),
        None => props.color_argb,
    };
    let font_size = snap.coord(props.font_size).max(4.0);
    let weight_val = snap.float(props.font_weight).clamp(100.0, 900.0);

    let mut el = div()
        .text_size(px(font_size))
        .text_color(argb_to_hsla(argb))
        .font_weight(FontWeight(weight_val));

    // Resolve generic font families cleanly on Linux/macOS/Windows.
    if props.font_family_id >= 0 {
        let fam = snap.text(props.font_family_id);
        match fam {
            "monospace" => el = el.font_family("DejaVu Sans Mono"),
            "serif" => el = el.font_family("DejaVu Serif"),
            "sans-serif" | "default" | "" => el = el.font_family("DejaVu Sans"),
            other if !other.starts_with("apple:") && !other.starts_with("google:") => {
                el = el.font_family(other.to_string());
            }
            _ => el = el.font_family("DejaVu Sans"),
        }
    } else {
        el = el.font_family("DejaVu Sans");
    }

    if props.font_style == 1 {
        el = el.italic();
    }
    if props.underline {
        el = el.underline();
    }
    if props.strikethrough {
        el = el.line_through();
    }
    match props.text_align {
        2 | 6 => el = el.text_right(),
        3 => el = el.text_center(),
        _ => el = el.text_left(),
    }

    if let Some(lh_mult) = props.line_height_mult {
        let m = snap.float(lh_mult);
        if m > 0.1 {
            el = el.line_height(px(font_size * m));
        }
    } else if let Some(lh_add) = props.line_height_add {
        let add = snap.coord(lh_add);
        if font_size + add > 4.0 {
            el = el.line_height(px(font_size + add));
        }
    } else {
        el = el.line_height(px(font_size * 1.25));
    }

    if props.max_lines == 1 {
        el = el.whitespace_nowrap().overflow_hidden();
        if props.overflow == 3 {
            el = el.text_ellipsis();
        }
    }

    el.child(text).into_any_element()
}

fn render_image_node(
    bitmap_id: i32,
    scale_type: i32,
    alpha: crate::wire::FloatWord,
    snap: &RcFrameSnapshot,
) -> AnyElement {
    let opacity = snap.float(alpha).clamp(0.0, 1.0);
    if let Some(render_image) = snap.images.get(&bitmap_id) {
        let fit = match scale_type {
            0 => ObjectFit::None,
            1 => ObjectFit::ScaleDown,
            2..=4 => ObjectFit::Contain,
            5 => ObjectFit::Cover,
            6 => ObjectFit::Fill,
            _ => ObjectFit::Contain,
        };
        img(render_image.clone())
            .object_fit(fit)
            .size_full()
            .opacity(opacity)
            .into_any_element()
    } else {
        div()
            .size_full()
            .bg(argb_to_hsla(0x2264_748b))
            .flex()
            .items_center()
            .justify_center()
            .text_xs()
            .text_color(argb_to_hsla(0xff64_748b))
            .child(format!("[Img #{bitmap_id}]"))
            .into_any_element()
    }
}

/// Applies Remote Compose's ordered modifier chain around `inner` using composable GPUI `div()`
/// layers so padding/background/clip/border ordering matches Jetpack Compose semantics.
fn apply_modifier_chain(
    inner: AnyElement,
    node: &RcNode,
    snap: &Arc<RcFrameSnapshot>,
    state: &Entity<RcDocumentState>,
    counter: &mut usize,
    parent_axis: ParentAxis,
) -> AnyElement {
    if node.modifiers.is_empty() {
        return inner;
    }

    let mut layers: Vec<Vec<&RcModifier>> = vec![Vec::new()];
    let mut current_has_padding = false;

    for m in &node.modifiers {
        let is_visual = matches!(
            m,
            RcModifier::Background { .. }
                | RcModifier::Border { .. }
                | RcModifier::ClipRect
                | RcModifier::RoundedClipRect { .. }
                | RcModifier::Scroll { .. }
        );
        if is_visual && current_has_padding {
            layers.push(Vec::new());
            current_has_padding = false;
        }
        if matches!(m, RcModifier::Padding { .. }) {
            current_has_padding = true;
        }
        layers.last_mut().unwrap().push(m);
    }

    let mut current = inner;
    let total_layers = layers.len();

    for (layer_idx, mods) in layers.into_iter().enumerate().rev() {
        let is_outermost = layer_idx == 0;
        let is_innermost = layer_idx + 1 == total_layers;

        let mut layer_div = div().flex().flex_col();
        if !is_outermost {
            layer_div = layer_div.size_full();
        }

        let mut pad_l = 0.0f32;
        let mut pad_t = 0.0f32;
        let mut pad_r = 0.0f32;
        let mut pad_b = 0.0f32;
        let mut has_pad = false;

        let mut click_actions: Vec<RcAction> = Vec::new();
        let mut touch_down_actions: Vec<RcAction> = Vec::new();
        let mut touch_up_actions: Vec<RcAction> = Vec::new();
        let mut scroll_spec: Option<(i32, f32)> = None;

        for m in mods {
            match m {
                RcModifier::Width { dim_type, value } => {
                    let v = snap.float(*value);
                    match *dim_type {
                        dim_type::EXACT => {
                            layer_div = layer_div
                                .w(px((v * snap.unit_scale).max(0.0)))
                                .flex_shrink_0();
                        }
                        dim_type::EXACT_DP => {
                            layer_div = layer_div.w(px(v.max(0.0))).flex_shrink_0();
                        }
                        dim_type::FILL | dim_type::FILL_PARENT_MAX_WIDTH => {
                            let frac = if v > 0.0 && v <= 1.0 { v } else { 1.0 };
                            layer_div = layer_div.w(relative(frac));
                        }
                        dim_type::WEIGHT => {
                            if parent_axis == ParentAxis::Row {
                                layer_div = layer_div.flex_grow(v.max(0.0)).flex_basis(px(0.0));
                            } else {
                                layer_div = layer_div.w_full();
                            }
                        }
                        _ => {}
                    }
                }
                RcModifier::Height { dim_type, value } => {
                    let v = snap.float(*value);
                    match *dim_type {
                        dim_type::EXACT => {
                            layer_div = layer_div
                                .h(px((v * snap.unit_scale).max(0.0)))
                                .flex_shrink_0();
                        }
                        dim_type::EXACT_DP => {
                            layer_div = layer_div.h(px(v.max(0.0))).flex_shrink_0();
                        }
                        dim_type::FILL | dim_type::FILL_PARENT_MAX_HEIGHT => {
                            let frac = if v > 0.0 && v <= 1.0 { v } else { 1.0 };
                            layer_div = layer_div.h(relative(frac));
                        }
                        dim_type::WEIGHT => {
                            if parent_axis == ParentAxis::Column {
                                layer_div = layer_div.flex_grow(v.max(0.0)).flex_basis(px(0.0));
                            } else {
                                layer_div = layer_div.h_full();
                            }
                        }
                        _ => {}
                    }
                }
                RcModifier::WidthIn { min, max } => {
                    let min_v = snap.coord(*min);
                    let max_v = snap.coord(*max);
                    if min_v > 0.0 {
                        layer_div = layer_div.min_w(px(min_v));
                    }
                    if max_v > 0.0 && max_v < 100_000.0 {
                        layer_div = layer_div.max_w(px(max_v));
                    }
                }
                RcModifier::HeightIn { min, max } => {
                    let min_v = snap.coord(*min);
                    let max_v = snap.coord(*max);
                    if min_v > 0.0 {
                        layer_div = layer_div.min_h(px(min_v));
                    }
                    if max_v > 0.0 && max_v < 100_000.0 {
                        layer_div = layer_div.max_h(px(max_v));
                    }
                }
                RcModifier::Padding {
                    left,
                    top,
                    right,
                    bottom,
                } => {
                    pad_l += snap.coord(*left).max(0.0);
                    pad_t += snap.coord(*top).max(0.0);
                    pad_r += snap.coord(*right).max(0.0);
                    pad_b += snap.coord(*bottom).max(0.0);
                    has_pad = true;
                }
                RcModifier::Background {
                    flags,
                    color_id,
                    red,
                    green,
                    blue,
                    alpha,
                    shape_type,
                } => {
                    let color = resolve_modifier_color(
                        *flags, *color_id, *red, *green, *blue, *alpha, snap,
                    );
                    layer_div = layer_div.bg(color);
                    if *shape_type == 1 {
                        layer_div = layer_div.rounded_full();
                    }
                }
                RcModifier::Border {
                    flags,
                    color_id,
                    width,
                    rounded_corner,
                    red,
                    green,
                    blue,
                    alpha,
                    shape_type,
                } => {
                    let color = resolve_modifier_color(
                        *flags, *color_id, *red, *green, *blue, *alpha, snap,
                    );
                    let bw = snap.coord(*width).max(0.5);
                    let rad = snap.coord(*rounded_corner).max(0.0);
                    layer_div = layer_div.border(px(bw)).border_color(color);
                    if *shape_type == 1 {
                        layer_div = layer_div.rounded_full();
                    } else if rad > 0.0 {
                        layer_div = layer_div.rounded(px(rad));
                    }
                }
                RcModifier::ClipRect => {
                    layer_div = layer_div.overflow_hidden();
                }
                RcModifier::RoundedClipRect {
                    top_start,
                    top_end,
                    bottom_start,
                    bottom_end,
                } => {
                    layer_div = layer_div
                        .overflow_hidden()
                        .rounded_tl(px(snap.coord(*top_start).max(0.0)))
                        .rounded_tr(px(snap.coord(*top_end).max(0.0)))
                        .rounded_bl(px(snap.coord(*bottom_start).max(0.0)))
                        .rounded_br(px(snap.coord(*bottom_end).max(0.0)));
                }
                RcModifier::Offset { x, y } => {
                    let dx = snap.coord(*x);
                    let dy = snap.coord(*y);
                    if dx != 0.0 || dy != 0.0 {
                        layer_div = layer_div.relative().left(px(dx)).top(px(dy));
                    }
                }
                RcModifier::GraphicsLayer {
                    alpha,
                    translation_x,
                    translation_y,
                    shadow_elevation,
                    shape,
                    shape_radius,
                    ..
                } => {
                    if let Some(a) = alpha {
                        layer_div = layer_div.opacity(snap.float(*a).clamp(0.0, 1.0));
                    }
                    let tx = translation_x.map(|w| snap.coord(w)).unwrap_or(0.0);
                    let ty = translation_y.map(|w| snap.coord(w)).unwrap_or(0.0);
                    if tx != 0.0 || ty != 0.0 {
                        layer_div = layer_div.relative().left(px(tx)).top(px(ty));
                    }
                    if let Some(elev) = shadow_elevation {
                        let e = snap.coord(*elev);
                        if e > 0.5 {
                            layer_div = layer_div.shadow(vec![BoxShadow {
                                color: argb_with_alpha(0x3300_0000, 1.0),
                                offset: point(px(0.0), px(e * 0.4)),
                                blur_radius: px(e * 1.4),
                                spread_radius: px(0.0),
                                inset: false,
                            }]);
                        }
                    }
                    if *shape == Some(1) {
                        layer_div = layer_div.rounded_full().overflow_hidden();
                    } else if let Some(r) = shape_radius {
                        let rv = snap.coord(*r);
                        if rv > 0.0 {
                            layer_div = layer_div.rounded(px(rv)).overflow_hidden();
                        }
                    }
                }
                RcModifier::Scroll {
                    direction,
                    position,
                    ..
                } => {
                    let offset = snap.coord(*position);
                    scroll_spec = Some((*direction, offset));
                }
                RcModifier::Click { actions } => click_actions.extend(actions.iter().cloned()),
                RcModifier::TouchDown { actions } => {
                    touch_down_actions.extend(actions.iter().cloned())
                }
                RcModifier::TouchUp { actions } => touch_up_actions.extend(actions.iter().cloned()),
                RcModifier::Visibility { .. }
                | RcModifier::ZIndex { .. }
                | RcModifier::CollapsiblePriority { .. } => {}
            }
        }

        if has_pad {
            layer_div = layer_div
                .pl(px(pad_l))
                .pt(px(pad_t))
                .pr(px(pad_r))
                .pb(px(pad_b));
        }

        let child_to_mount = if let Some((dir, offset)) = scroll_spec {
            if offset.abs() > 0.1 {
                if dir == 0 {
                    div()
                        .relative()
                        .top(px(-offset))
                        .w_full()
                        .child(current)
                        .into_any_element()
                } else {
                    div()
                        .relative()
                        .left(px(-offset))
                        .h_full()
                        .child(current)
                        .into_any_element()
                }
            } else {
                current
            }
        } else {
            current
        };

        let needs_stateful = scroll_spec.is_some()
            || !click_actions.is_empty()
            || !touch_down_actions.is_empty()
            || !touch_up_actions.is_empty();

        if needs_stateful {
            let el_id = next_id("rc-mod", node.component_id, counter);
            let mut stateful = layer_div.id(el_id);

            if let Some((dir, _)) = scroll_spec {
                stateful = if dir == 0 {
                    stateful.overflow_y_scroll()
                } else {
                    stateful.overflow_x_scroll()
                };
            }

            if !click_actions.is_empty() {
                let st = state.clone();
                stateful =
                    stateful
                        .cursor_pointer()
                        .on_click(move |_event, _window, cx: &mut App| {
                            st.update(cx, |s, cx| s.dispatch_actions(&click_actions, cx));
                        });
            }

            if !touch_down_actions.is_empty() {
                let st = state.clone();
                stateful = stateful.on_mouse_down(
                    gpui::MouseButton::Left,
                    move |_event, _window, cx: &mut App| {
                        st.update(cx, |s, cx| s.dispatch_actions(&touch_down_actions, cx));
                    },
                );
            }

            if !touch_up_actions.is_empty() {
                let st = state.clone();
                stateful = stateful.on_mouse_up(
                    gpui::MouseButton::Left,
                    move |_event, _window, cx: &mut App| {
                        st.update(cx, |s, cx| s.dispatch_actions(&touch_up_actions, cx));
                    },
                );
            }

            current = stateful.child(child_to_mount).into_any_element();
        } else {
            if is_innermost && matches!(node.kind, RcNodeKind::Canvas | RcNodeKind::Image { .. }) {
                layer_div = layer_div.overflow_hidden();
            }
            current = layer_div.child(child_to_mount).into_any_element();
        }
    }

    current
}

fn children_request_fill_width(node: &RcNode) -> bool {
    flattened_children(node).iter().any(|child| {
        child.modifiers.iter().any(|m| {
            matches!(
                m,
                RcModifier::Width {
                    dim_type: dim_type::FILL | dim_type::FILL_PARENT_MAX_WIDTH,
                    ..
                }
            )
        }) || (!child
            .modifiers
            .iter()
            .any(|m| matches!(m, RcModifier::Width { .. }))
            && children_request_fill_width(child))
    })
}

fn children_request_fill_height(node: &RcNode) -> bool {
    flattened_children(node).iter().any(|child| {
        child.modifiers.iter().any(|m| {
            matches!(
                m,
                RcModifier::Height {
                    dim_type: dim_type::FILL | dim_type::FILL_PARENT_MAX_HEIGHT,
                    ..
                }
            )
        }) || (!child
            .modifiers
            .iter()
            .any(|m| matches!(m, RcModifier::Height { .. }))
            && children_request_fill_height(child))
    })
}

fn flattened_children(node: &RcNode) -> Vec<&RcNode> {
    let mut out = Vec::new();
    for child in &node.children {
        if matches!(child.kind, RcNodeKind::Content) && child.modifiers.is_empty() {
            out.extend(flattened_children(child));
        } else {
            out.push(child);
        }
    }
    out
}

fn resolve_visibility(node: &RcNode, snap: &RcFrameSnapshot) -> i32 {
    let mut result = visibility::VISIBLE;
    for m in &node.modifiers {
        if let RcModifier::Visibility { visibility_id } = m {
            let raw = snap.int_value(*visibility_id);
            let low = raw & 0x0f;
            result = match low {
                visibility::VISIBLE => visibility::VISIBLE,
                visibility::INVISIBLE => visibility::INVISIBLE,
                _ => visibility::GONE,
            };
        }
    }
    result
}

fn resolve_modifier_color(
    flags: i32,
    color_id: i32,
    red: crate::wire::FloatWord,
    green: crate::wire::FloatWord,
    blue: crate::wire::FloatWord,
    alpha: crate::wire::FloatWord,
    snap: &RcFrameSnapshot,
) -> Hsla {
    if (flags & 2) != 0 {
        argb_to_hsla(snap.color_argb(color_id))
    } else {
        let argb = pack_argb(
            snap.float(alpha),
            snap.float(red),
            snap.float(green),
            snap.float(blue),
        );
        argb_to_hsla(argb)
    }
}

fn apply_main_axis_alignment(div: Div, pos: i32) -> Div {
    match pos {
        positioning::CENTER => div.justify_center(),
        positioning::END | positioning::BOTTOM => div.justify_end(),
        positioning::SPACE_BETWEEN => div.justify_between(),
        positioning::SPACE_AROUND => div.justify_around(),
        positioning::SPACE_EVENLY => div.justify_evenly(),
        _ => div.justify_start(),
    }
}

fn apply_cross_axis_alignment(div: Div, pos: i32) -> Div {
    match pos {
        positioning::CENTER => div.items_center(),
        positioning::END | positioning::BOTTOM => div.items_end(),
        _ => div.items_start(),
    }
}
