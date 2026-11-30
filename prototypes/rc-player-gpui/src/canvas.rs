//! Low-level custom GPUI [`Element`] for Remote Compose `CanvasLayout` / `CanvasContent`.
//!
//! Follows GPUI's 3-phase element architecture:
//! - `request_layout`: lets Taffy size the canvas box alongside declarative elements.
//! - `prepaint`: resolves the 2D affine matrix stack, geometry, and shapes canvas text runs
//!   through GPUI's `WindowTextSystem::shape_line`.
//! - `paint`: submits quads, vector paths (`PathBuilder`), linear gradients, images, content masks,
//!   and shaped text directly to GPUI's GPU scene.

use std::collections::HashMap;
use std::collections::hash_map::DefaultHasher;
use std::f32::consts::PI;
use std::hash::{Hash, Hasher};
use std::panic::Location;
use std::sync::Arc;

use gpui::{
    App, Background, Bounds, ContentMask, Corners, Element, ElementId, Font, FontWeight,
    GlobalElementId, Hsla, InspectorElementId, LayoutId, Path, PathBuilder, Pixels, Point,
    RenderImage, ShapedLine, SharedString, Style, TextAlign, TextRun, Window, fill,
    linear_color_stop, linear_gradient, outline, point, px, size,
};

use crate::model::{Rc3DCommand, RcDrawCommand, RcGradient, RcPaint};
use crate::state::{RcFrameSnapshot, argb_to_hsla, argb_with_alpha};
use crate::three_d::{Rc3DComposite, Rc3DEngine, Rc3DMeshData};
use crate::wire::{FloatWord, path_cmd, three_d};

/// A 2D affine transform `[a, b, c, d, tx, ty]` mapping `(x, y)` to `(a*x + c*y + tx, b*x + d*y + ty)`.
#[derive(Debug, Clone, Copy)]
struct Affine2D {
    a: f32,
    b: f32,
    c: f32,
    d: f32,
    tx: f32,
    ty: f32,
}

impl Affine2D {
    const IDENTITY: Self = Self {
        a: 1.0,
        b: 0.0,
        c: 0.0,
        d: 1.0,
        tx: 0.0,
        ty: 0.0,
    };

    fn is_axis_aligned(self) -> bool {
        self.b.abs() < 1e-4 && self.c.abs() < 1e-4
    }

    fn apply(self, x: f32, y: f32) -> (f32, f32) {
        (
            self.a * x + self.c * y + self.tx,
            self.b * x + self.d * y + self.ty,
        )
    }

    fn concat(self, other: Self) -> Self {
        Self {
            a: self.a * other.a + self.c * other.b,
            b: self.b * other.a + self.d * other.b,
            c: self.a * other.c + self.c * other.d,
            d: self.b * other.c + self.d * other.d,
            tx: self.a * other.tx + self.c * other.ty + self.tx,
            ty: self.b * other.tx + self.d * other.ty + self.ty,
        }
    }

    fn translate(self, dx: f32, dy: f32) -> Self {
        self.concat(Self {
            tx: dx,
            ty: dy,
            ..Self::IDENTITY
        })
    }

    fn scale_around(self, sx: f32, sy: f32, px: f32, py: f32) -> Self {
        self.translate(px, py)
            .concat(Self {
                a: sx,
                d: sy,
                ..Self::IDENTITY
            })
            .translate(-px, -py)
    }

    fn rotate_around(self, degrees: f32, px: f32, py: f32) -> Self {
        let rad = degrees * PI / 180.0;
        let (s, c) = rad.sin_cos();
        self.translate(px, py)
            .concat(Self {
                a: c,
                b: s,
                c: -s,
                d: c,
                tx: 0.0,
                ty: 0.0,
            })
            .translate(-px, -py)
    }

    fn skew(self, kx: f32, ky: f32) -> Self {
        self.concat(Self {
            c: kx,
            b: ky,
            ..Self::IDENTITY
        })
    }

    fn avg_scale(self) -> f32 {
        let sx = self.a.hypot(self.b);
        let sy = self.c.hypot(self.d);
        ((sx + sy) * 0.5).max(0.01)
    }
}

/// Retained per-element 3D state stored inside GPUI's element state tree via
/// [`Window::with_element_state`].
///
/// Reuses the depth/color buffers and cached meshes across frames, skips rasterization completely
/// when a 3D scene's resolved inputs are unchanged, and evicts replaced [`RenderImage`] tiles via
/// [`Window::drop_image`] so animated 3D scenes never leak GPU sprite-atlas memory.
struct Canvas3DElementState {
    doc_ptr: usize,
    engine: Rc3DEngine,
    mesh_cache: HashMap<usize, (Vec<u32>, Option<Arc<Rc3DMeshData>>)>,
    last_fingerprint: Option<u64>,
    cached_composites: Vec<Option<Rc3DComposite>>,
}

impl Canvas3DElementState {
    fn new(doc_ptr: usize) -> Self {
        Self {
            doc_ptr,
            engine: Rc3DEngine::new(),
            mesh_cache: HashMap::new(),
            last_fingerprint: None,
            cached_composites: Vec::new(),
        }
    }
}

/// Custom GPUI [`Element`] that renders Remote Compose canvas draw commands natively on the GPU.
pub struct RcCanvasElement {
    id: ElementId,
    owner_ids: Vec<i32>,
    commands: Vec<RcDrawCommand>,
    snapshot: Arc<RcFrameSnapshot>,
    style: Style,
}

impl RcCanvasElement {
    pub fn new(
        id: impl Into<ElementId>,
        owner_ids: Vec<i32>,
        commands: Vec<RcDrawCommand>,
        snapshot: Arc<RcFrameSnapshot>,
        style: Style,
    ) -> Self {
        Self {
            id: id.into(),
            owner_ids,
            commands,
            snapshot,
            style,
        }
    }
}

/// Prepainted GPU draw list produced in `Element::prepaint` and consumed in `Element::paint`.
pub enum PreparedOp {
    PushClip(Bounds<Pixels>),
    PopClip,
    QuadFill {
        bounds: Bounds<Pixels>,
        bg: Background,
        radii: Corners<Pixels>,
    },
    QuadStroke {
        bounds: Bounds<Pixels>,
        color: Hsla,
        width: Pixels,
        radii: Corners<Pixels>,
    },
    Path {
        path: Path,
        bg: Background,
    },
    Text {
        line: Box<ShapedLine>,
        origin: Point<Pixels>,
        line_height: Pixels,
    },
    Image {
        bounds: Bounds<Pixels>,
        image: Arc<RenderImage>,
    },
}

pub struct CanvasPrepaintState {
    ops: Vec<PreparedOp>,
}

impl Element for RcCanvasElement {
    type RequestLayoutState = ();
    type PrepaintState = CanvasPrepaintState;

    fn id(&self) -> Option<ElementId> {
        Some(self.id.clone())
    }

    fn source_location(&self) -> Option<&'static Location<'static>> {
        None
    }

    fn request_layout(
        &mut self,
        _id: Option<&GlobalElementId>,
        _inspector_id: Option<&InspectorElementId>,
        window: &mut Window,
        cx: &mut App,
    ) -> (LayoutId, Self::RequestLayoutState) {
        let layout_id = window.request_layout(self.style.clone(), [], cx);
        (layout_id, ())
    }

    fn prepaint(
        &mut self,
        global_id: Option<&GlobalElementId>,
        _inspector_id: Option<&InspectorElementId>,
        bounds: Bounds<Pixels>,
        _request_layout: &mut Self::RequestLayoutState,
        window: &mut Window,
        _cx: &mut App,
    ) -> Self::PrepaintState {
        let has_3d_cmds = self
            .commands
            .iter()
            .any(|c| matches!(c, RcDrawCommand::ThreeD(_)));
        let has_vec_expr = self.commands.iter().any(|c| {
            matches!(
                c,
                RcDrawCommand::ThreeD(Rc3DCommand::VectorExpression { .. })
            )
        });
        let has_comp_vals = self
            .snapshot
            .doc
            .component_values
            .iter()
            .any(|cv| self.owner_ids.contains(&cv.component_id));

        // Bind Taffy's exact laid-out width/height into any `ComponentValue` slots owned by this
        // canvas/container and re-evaluate dependent float/color expressions right here in prepaint.
        let mut local_snap: Option<RcFrameSnapshot> = if has_comp_vals || has_vec_expr {
            let mut s = (*self.snapshot).clone();
            if has_comp_vals {
                let doc_w = f32::from(bounds.size.width) / s.unit_scale;
                let doc_h = f32::from(bounds.size.height) / s.unit_scale;
                for cv in &s.doc.component_values {
                    if self.owner_ids.contains(&cv.component_id) {
                        let val = match cv.value_type {
                            0 | 6 => doc_w, // WIDTH / CONTENT_WIDTH
                            1 | 7 => doc_h, // HEIGHT / CONTENT_HEIGHT
                            2 | 4 => f32::from(bounds.origin.x) / s.unit_scale,
                            3 | 5 => f32::from(bounds.origin.y) / s.unit_scale,
                            _ => continue,
                        };
                        s.floats.insert(cv.value_id, val);
                    }
                }
                for expr in &s.doc.float_expressions {
                    let v =
                        crate::expr::eval_float_expr(&expr.words, &s.floats, &s.float_arrays, &[]);
                    if v.is_finite() {
                        s.floats.insert(expr.id, v);
                    }
                }
                for expr in &s.doc.color_expressions {
                    let c = crate::expr::eval_color_expr(expr, &s.colors, &s.floats);
                    s.colors.insert(expr.out_id, c);
                }
            }
            Some(s)
        } else {
            None
        };

        // Pre-resolve and rasterize any 3D draws via GPUI's retained element state so we get:
        // - physical HiDPI resolution (`window.scale_factor()`),
        // - retained mesh caches and depth/color buffers across frames,
        // - zero-work reuse on unchanged static frames, and
        // - deterministic `window.drop_image` eviction on dynamic frames.
        let mut composites_3d: Vec<Option<Rc3DComposite>> = if has_3d_cmds {
            let scale_factor = window.scale_factor().max(1.0);
            let buf_w = (f32::from(bounds.size.width) * scale_factor)
                .round()
                .clamp(1.0, 4096.0) as usize;
            let buf_h = (f32::from(bounds.size.height) * scale_factor)
                .round()
                .clamp(1.0, 4096.0) as usize;

            let (fingerprint, resolved_pass) = if let Some(ref mut s) = local_snap {
                prepare_3d_pass_mut(&self.commands, s, buf_w, buf_h)
            } else {
                prepare_3d_pass_ref(&self.commands, &self.snapshot, buf_w, buf_h)
            };

            let snap_ref = local_snap.as_ref().unwrap_or(&self.snapshot);
            let doc_ptr = Arc::as_ptr(&snap_ref.doc) as usize;
            if let Some(gid) = global_id {
                window.with_element_state::<Canvas3DElementState, _>(gid, |prev, window| {
                    let mut st = prev.unwrap_or_else(|| Canvas3DElementState::new(doc_ptr));
                    if st.doc_ptr != doc_ptr {
                        for comp in st.cached_composites.drain(..).flatten() {
                            let _ = window.drop_image(comp.image);
                        }
                        st.mesh_cache.clear();
                        st.last_fingerprint = None;
                        st.doc_ptr = doc_ptr;
                    }
                    if st.last_fingerprint != Some(fingerprint) {
                        for comp in st.cached_composites.drain(..).flatten() {
                            let _ = window.drop_image(comp.image);
                        }
                        st.cached_composites = execute_3d_pass(
                            &mut st.engine,
                            &mut st.mesh_cache,
                            &resolved_pass,
                            snap_ref,
                            buf_w,
                            buf_h,
                        );
                        st.last_fingerprint = Some(fingerprint);
                    }
                    let out = st.cached_composites.clone();
                    (out, st)
                })
            } else {
                let mut engine = Rc3DEngine::new();
                let mut cache = HashMap::new();
                execute_3d_pass(
                    &mut engine,
                    &mut cache,
                    &resolved_pass,
                    snap_ref,
                    buf_w,
                    buf_h,
                )
            }
        } else {
            Vec::new()
        };
        let mut draw3d_cursor = 0usize;

        let snap: &RcFrameSnapshot = local_snap.as_ref().unwrap_or(&self.snapshot);
        let ox = f32::from(bounds.origin.x);
        let oy = f32::from(bounds.origin.y);
        let scale = snap.unit_scale;

        let mut ops = Vec::with_capacity(self.commands.len());
        let mut matrix = Affine2D::IDENTITY;
        let mut matrix_stack: Vec<(Affine2D, usize)> = Vec::new();
        let mut active_clips: usize = 0;

        let to_pt = |m: Affine2D, x: f32, y: f32| -> Point<Pixels> {
            let (tx, ty) = m.apply(x * scale, y * scale);
            point(px(ox + tx), px(oy + ty))
        };

        for cmd in &self.commands {
            match cmd {
                RcDrawCommand::MatrixSave => {
                    matrix_stack.push((matrix, active_clips));
                }
                RcDrawCommand::MatrixRestore => {
                    if let Some((prev_m, prev_clips)) = matrix_stack.pop() {
                        matrix = prev_m;
                        while active_clips > prev_clips {
                            ops.push(PreparedOp::PopClip);
                            active_clips -= 1;
                        }
                    }
                }
                RcDrawCommand::MatrixTranslate { dx, dy } => {
                    matrix = matrix.translate(snap.coord(*dx), snap.coord(*dy));
                }
                RcDrawCommand::MatrixScale {
                    sx,
                    sy,
                    px: cx_w,
                    py: cy_w,
                } => {
                    matrix = matrix.scale_around(
                        snap.float(*sx),
                        snap.float(*sy),
                        snap.coord(*cx_w),
                        snap.coord(*cy_w),
                    );
                }
                RcDrawCommand::MatrixRotate {
                    angle,
                    px: cx_w,
                    py: cy_w,
                } => {
                    matrix = matrix.rotate_around(
                        snap.float(*angle),
                        snap.coord(*cx_w),
                        snap.coord(*cy_w),
                    );
                }
                RcDrawCommand::MatrixSkew { kx, ky } => {
                    matrix = matrix.skew(snap.float(*kx), snap.float(*ky));
                }
                RcDrawCommand::ClipRect {
                    left,
                    top,
                    right,
                    bottom,
                } => {
                    let p0 = to_pt(matrix, snap.float(*left), snap.float(*top));
                    let p1 = to_pt(matrix, snap.float(*right), snap.float(*bottom));
                    let clip_bounds = bounds_from_corners(p0, p1);
                    ops.push(PreparedOp::PushClip(clip_bounds));
                    active_clips += 1;
                }
                RcDrawCommand::ClipPath { .. } => {}

                RcDrawCommand::DrawRect {
                    left,
                    top,
                    right,
                    bottom,
                    paint,
                } => {
                    let l = snap.float(*left);
                    let t = snap.float(*top);
                    let r = snap.float(*right);
                    let b = snap.float(*bottom);
                    if matrix.is_axis_aligned() {
                        let rect = bounds_from_corners(to_pt(matrix, l, t), to_pt(matrix, r, b));
                        emit_quad_shape(&mut ops, rect, Corners::default(), paint, snap, matrix);
                    } else {
                        let pts = [
                            to_pt(matrix, l, t),
                            to_pt(matrix, r, t),
                            to_pt(matrix, r, b),
                            to_pt(matrix, l, b),
                        ];
                        emit_polygon(&mut ops, &pts, true, paint, snap, matrix);
                    }
                }

                RcDrawCommand::DrawRoundRect {
                    left,
                    top,
                    right,
                    bottom,
                    rx,
                    ry,
                    paint,
                } => {
                    let l = snap.float(*left);
                    let t = snap.float(*top);
                    let r = snap.float(*right);
                    let b = snap.float(*bottom);
                    let rx_v = snap.float(*rx).max(0.0);
                    let ry_v = snap.float(*ry).max(0.0);
                    if matrix.is_axis_aligned() {
                        let radius = ((snap.coord(*rx) + snap.coord(*ry)) * 0.5).max(0.0)
                            * matrix.avg_scale();
                        let rect = bounds_from_corners(to_pt(matrix, l, t), to_pt(matrix, r, b));
                        emit_quad_shape(
                            &mut ops,
                            rect,
                            Corners::all(px(radius)),
                            paint,
                            snap,
                            matrix,
                        );
                    } else {
                        let pts =
                            sample_round_rect(l, t, r, b, rx_v, ry_v, |x, y| to_pt(matrix, x, y));
                        emit_polygon(&mut ops, &pts, true, paint, snap, matrix);
                    }
                }

                RcDrawCommand::DrawCircle {
                    cx: cx_w,
                    cy: cy_w,
                    radius,
                    paint,
                } => {
                    let cx_v = snap.float(*cx_w);
                    let cy_v = snap.float(*cy_w);
                    let r_v = snap.float(*radius).max(0.0);
                    let uniform_axis_aligned =
                        matrix.is_axis_aligned() && (matrix.a.abs() - matrix.d.abs()).abs() < 1e-4;
                    if uniform_axis_aligned {
                        let center = to_pt(matrix, cx_v, cy_v);
                        let r_px = px(r_v * scale * matrix.a.abs());
                        let rect = Bounds {
                            origin: point(center.x - r_px, center.y - r_px),
                            size: size(r_px * 2.0, r_px * 2.0),
                        };
                        emit_quad_shape(&mut ops, rect, Corners::all(r_px), paint, snap, matrix);
                    } else {
                        let pts =
                            sample_ellipse_arc(cx_v, cy_v, r_v, r_v, 0.0, 360.0, 48, |x, y| {
                                to_pt(matrix, x, y)
                            });
                        emit_polygon(&mut ops, &pts, true, paint, snap, matrix);
                    }
                }

                RcDrawCommand::DrawOval {
                    left,
                    top,
                    right,
                    bottom,
                    paint,
                } => {
                    let l = snap.float(*left);
                    let t = snap.float(*top);
                    let r = snap.float(*right);
                    let b = snap.float(*bottom);
                    let cx_v = (l + r) * 0.5;
                    let cy_v = (t + b) * 0.5;
                    let rx = (r - l).abs() * 0.5;
                    let ry = (b - t).abs() * 0.5;
                    let pts = sample_ellipse_arc(cx_v, cy_v, rx, ry, 0.0, 360.0, 48, |x, y| {
                        to_pt(matrix, x, y)
                    });
                    emit_polygon(&mut ops, &pts, true, paint, snap, matrix);
                }

                RcDrawCommand::DrawLine {
                    x1,
                    y1,
                    x2,
                    y2,
                    paint,
                } => {
                    let p0 = to_pt(matrix, snap.float(*x1), snap.float(*y1));
                    let p1 = to_pt(matrix, snap.float(*x2), snap.float(*y2));
                    let stroke_w = (snap.coord(paint.stroke_width) * matrix.avg_scale()).max(1.0);
                    let mut pb = PathBuilder::stroke(px(stroke_w));
                    pb.move_to(p0);
                    pb.line_to(p1);
                    if let Ok(path) = pb.build() {
                        ops.push(PreparedOp::Path {
                            path,
                            bg: resolve_paint_background(paint, snap, bounds),
                        });
                    }
                }

                RcDrawCommand::DrawArc {
                    left,
                    top,
                    right,
                    bottom,
                    start_angle,
                    sweep_angle,
                    paint,
                } => {
                    let l = snap.float(*left);
                    let t = snap.float(*top);
                    let r = snap.float(*right);
                    let b = snap.float(*bottom);
                    let cx_v = (l + r) * 0.5;
                    let cy_v = (t + b) * 0.5;
                    let rx = (r - l).abs() * 0.5;
                    let ry = (b - t).abs() * 0.5;
                    let start = snap.float(*start_angle);
                    let sweep = snap.float(*sweep_angle);
                    let steps = ((sweep.abs() / 6.0).ceil() as usize).clamp(8, 96);
                    let pts =
                        sample_ellipse_arc(cx_v, cy_v, rx, ry, start, sweep, steps, |x, y| {
                            to_pt(matrix, x, y)
                        });
                    emit_polygon(&mut ops, &pts, false, paint, snap, matrix);
                }

                RcDrawCommand::DrawSector {
                    left,
                    top,
                    right,
                    bottom,
                    start_angle,
                    sweep_angle,
                    paint,
                } => {
                    let l = snap.float(*left);
                    let t = snap.float(*top);
                    let r = snap.float(*right);
                    let b = snap.float(*bottom);
                    let cx_v = (l + r) * 0.5;
                    let cy_v = (t + b) * 0.5;
                    let rx = (r - l).abs() * 0.5;
                    let ry = (b - t).abs() * 0.5;
                    let start = snap.float(*start_angle);
                    let sweep = snap.float(*sweep_angle);
                    let steps = ((sweep.abs() / 6.0).ceil() as usize).clamp(8, 96);
                    let mut pts = Vec::with_capacity(steps + 2);
                    pts.push(to_pt(matrix, cx_v, cy_v));
                    pts.extend(sample_ellipse_arc(
                        cx_v,
                        cy_v,
                        rx,
                        ry,
                        start,
                        sweep,
                        steps,
                        |x, y| to_pt(matrix, x, y),
                    ));
                    emit_polygon(&mut ops, &pts, true, paint, snap, matrix);
                }

                RcDrawCommand::DrawPath { path_id, paint } => {
                    let resolved_id = if (*path_id & (1 << 30)) != 0 {
                        snap.int_value(*path_id & 0xffff)
                    } else {
                        *path_id
                    };
                    if let Some(rc_path) = snap.doc.paths.get(&resolved_id) {
                        emit_rc_path(
                            &mut ops,
                            &rc_path.words,
                            paint,
                            snap,
                            matrix,
                            ox,
                            oy,
                            scale,
                            bounds,
                        );
                    }
                }

                RcDrawCommand::DrawText {
                    text_id,
                    start,
                    end,
                    x,
                    y,
                    paint,
                    ..
                } => {
                    let full = snap.text(*text_id);
                    let chars: Vec<char> = full.chars().collect();
                    let s = (*start).max(0) as usize;
                    let e = if *end < 0 {
                        chars.len()
                    } else {
                        (*end as usize).min(chars.len())
                    };
                    if s < e {
                        let slice: String = chars[s..e]
                            .iter()
                            .map(|&ch| if ch == '\n' { ' ' } else { ch })
                            .collect();
                        let font_size = (snap.coord(paint.text_size) * matrix.avg_scale()).max(6.0);
                        let color = resolve_paint_color(paint, snap);
                        let run = TextRun {
                            len: slice.len(),
                            font: Font {
                                family: SharedString::from(".SystemUIFont"),
                                weight: FontWeight::NORMAL,
                                ..Default::default()
                            },
                            color,
                            background_color: None,
                            underline: None,
                            strikethrough: None,
                        };
                        let shaped = window.text_system().shape_line(
                            SharedString::from(slice),
                            px(font_size),
                            &[run],
                            None,
                        );
                        let pt = to_pt(matrix, snap.float(*x), snap.float(*y));
                        // Android `drawText` uses baseline Y; shift up by ascent for GPUI top-left origin.
                        let origin = point(pt.x, pt.y - shaped.ascent);
                        ops.push(PreparedOp::Text {
                            line: Box::new(shaped),
                            origin,
                            line_height: px(font_size * 1.2),
                        });
                    }
                }

                RcDrawCommand::DrawTextAnchored {
                    text_id,
                    x,
                    y,
                    pan_x,
                    pan_y,
                    paint,
                    ..
                } => {
                    let raw = snap.text(*text_id);
                    if !raw.is_empty() {
                        let single_line = raw.replace('\n', " ");
                        let font_size = (snap.coord(paint.text_size) * matrix.avg_scale()).max(6.0);
                        let color = resolve_paint_color(paint, snap);
                        let run = TextRun {
                            len: single_line.len(),
                            font: Font {
                                family: SharedString::from(".SystemUIFont"),
                                weight: FontWeight::NORMAL,
                                ..Default::default()
                            },
                            color,
                            background_color: None,
                            underline: None,
                            strikethrough: None,
                        };
                        let shaped = window.text_system().shape_line(
                            SharedString::from(single_line),
                            px(font_size),
                            &[run],
                            None,
                        );
                        let anchor = to_pt(matrix, snap.float(*x), snap.float(*y));
                        let px_f = snap.float(*pan_x);
                        let py_f = snap.float(*pan_y);
                        let text_w = f32::from(shaped.width);
                        let text_h = f32::from(shaped.ascent + shaped.descent);
                        let dx = -(px_f + 1.0) * 0.5 * text_w;
                        let dy = -(1.0 - py_f) * 0.5 * text_h;
                        let origin = point(anchor.x + px(dx), anchor.y + px(dy));
                        ops.push(PreparedOp::Text {
                            line: Box::new(shaped),
                            origin,
                            line_height: px(font_size * 1.2),
                        });
                    }
                }

                RcDrawCommand::DrawBitmap {
                    image_id,
                    left,
                    top,
                    right,
                    bottom,
                    ..
                } => {
                    if let Some(image) = snap.images.get(image_id) {
                        let rect = bounds_from_corners(
                            to_pt(matrix, snap.float(*left), snap.float(*top)),
                            to_pt(matrix, snap.float(*right), snap.float(*bottom)),
                        );
                        ops.push(PreparedOp::Image {
                            bounds: rect,
                            image: image.clone(),
                        });
                    }
                }

                RcDrawCommand::DrawBitmapScaled {
                    image_id,
                    dst_left,
                    dst_top,
                    dst_right,
                    dst_bottom,
                    ..
                } => {
                    if let Some(image) = snap.images.get(image_id) {
                        let rect = bounds_from_corners(
                            to_pt(matrix, snap.float(*dst_left), snap.float(*dst_top)),
                            to_pt(matrix, snap.float(*dst_right), snap.float(*dst_bottom)),
                        );
                        ops.push(PreparedOp::Image {
                            bounds: rect,
                            image: image.clone(),
                        });
                    }
                }

                RcDrawCommand::DrawContent => {}

                RcDrawCommand::ThreeD(cmd3d) => {
                    if matches!(cmd3d, Rc3DCommand::DrawMesh { .. }) {
                        if let Some(Some(composite)) =
                            composites_3d.get_mut(draw3d_cursor).map(Option::take)
                        {
                            let (l, t, r, b) = composite.pixel_rect;
                            let (bw, bh) = composite.buffer_size;
                            if bw > 0 && bh > 0 && r > l && b > t {
                                let sx = f32::from(bounds.size.width) / (bw as f32);
                                let sy = f32::from(bounds.size.height) / (bh as f32);
                                let dst = Bounds {
                                    origin: point(
                                        px(ox + (l as f32) * sx),
                                        px(oy + (t as f32) * sy),
                                    ),
                                    size: size(
                                        px(((r - l) as f32) * sx),
                                        px(((b - t) as f32) * sy),
                                    ),
                                };
                                ops.push(PreparedOp::Image {
                                    bounds: dst,
                                    image: composite.image,
                                });
                            }
                        }
                        draw3d_cursor += 1;
                    }
                }
            }
        }

        while active_clips > 0 {
            ops.push(PreparedOp::PopClip);
            active_clips -= 1;
        }

        CanvasPrepaintState { ops }
    }

    fn paint(
        &mut self,
        _id: Option<&GlobalElementId>,
        _inspector_id: Option<&InspectorElementId>,
        bounds: Bounds<Pixels>,
        _request_layout: &mut Self::RequestLayoutState,
        prepaint: &mut Self::PrepaintState,
        window: &mut Window,
        cx: &mut App,
    ) {
        let mut ops = std::mem::take(&mut prepaint.ops);
        let mut cursor = 0usize;
        paint_ops_range(&mut ops, &mut cursor, bounds, window, cx);
    }
}

fn paint_ops_range(
    ops: &mut [PreparedOp],
    cursor: &mut usize,
    clip_bounds: Bounds<Pixels>,
    window: &mut Window,
    cx: &mut App,
) {
    window.with_content_mask(
        Some(ContentMask {
            bounds: clip_bounds,
        }),
        |window| {
            while *cursor < ops.len() {
                let idx = *cursor;
                *cursor += 1;
                match &ops[idx] {
                    PreparedOp::PushClip(inner_clip) => {
                        let next_clip = clip_bounds.intersect(inner_clip);
                        paint_ops_range(ops, cursor, next_clip, window, cx);
                    }
                    PreparedOp::PopClip => {
                        return;
                    }
                    PreparedOp::QuadFill { bounds, bg, radii } => {
                        window.paint_quad(fill(*bounds, *bg).corner_radii(*radii));
                    }
                    PreparedOp::QuadStroke {
                        bounds,
                        color,
                        width,
                        radii,
                    } => {
                        let mut quad = outline(*bounds, *color, gpui::BorderStyle::Solid);
                        quad.border_widths = gpui::Edges::all(*width);
                        quad.corner_radii = *radii;
                        window.paint_quad(quad);
                    }
                    PreparedOp::Path { path, bg } => {
                        window.paint_path(path.clone(), *bg);
                    }
                    PreparedOp::Text {
                        line,
                        origin,
                        line_height,
                    } => {
                        let _ =
                            line.paint(*origin, *line_height, TextAlign::Left, None, window, cx);
                    }
                    PreparedOp::Image { bounds, image } => {
                        let _ = window.paint_image(
                            *bounds,
                            *bounds,
                            Corners::default(),
                            image.clone(),
                            0,
                            false,
                        );
                    }
                }
            }
        },
    );
}

fn bounds_from_corners(p0: Point<Pixels>, p1: Point<Pixels>) -> Bounds<Pixels> {
    let min_x = p0.x.min(p1.x);
    let min_y = p0.y.min(p1.y);
    let max_x = p0.x.max(p1.x);
    let max_y = p0.y.max(p1.y);
    Bounds {
        origin: point(min_x, min_y),
        size: size(max_x - min_x, max_y - min_y),
    }
}

fn resolve_paint_color(paint: &RcPaint, snap: &RcFrameSnapshot) -> Hsla {
    let argb = match paint.color_id {
        Some(id) => snap.color_argb(id),
        None => paint.color_argb,
    };
    let alpha = snap.float(paint.alpha);
    argb_with_alpha(argb, alpha)
}

fn resolve_paint_argb(paint: &RcPaint, snap: &RcFrameSnapshot) -> u32 {
    let base = match paint.color_id {
        Some(id) => snap.color_argb(id),
        None => paint.color_argb,
    };
    let alpha = snap.float(paint.alpha);
    if !alpha.is_finite() || (alpha - 1.0).abs() < 1e-4 {
        return base;
    }
    let a = ((((base >> 24) & 0xff) as f32) * alpha.clamp(0.0, 1.0)).round() as u32;
    (a.min(255) << 24) | (base & 0x00ff_ffff)
}

enum Resolved3DStep<'a> {
    DefineMesh {
        cmd_idx: usize,
        id: i32,
        indices: &'a [i32],
        verts: &'a [f32],
        normals: &'a [f32],
        uv: &'a [f32],
    },
    SetCamera {
        projection: i32,
        proj: Vec<f32>,
        view: Vec<f32>,
    },
    MatrixOp {
        sub: i32,
        args: Vec<f32>,
    },
    DrawMesh {
        mesh_id: i32,
        mode: i32,
        color_argb: u32,
    },
    PaintState {
        sub: i32,
        params: Vec<f32>,
    },
    SetLights {
        types: &'a [i32],
        colors: &'a [u32],
        params: Vec<f32>,
    },
    SetTexture {
        bitmap_id: i32,
    },
    MeshPrimitive {
        cmd_idx: usize,
        id: i32,
        prim_type: i32,
        segments: f32,
        flags: i32,
        channels: Vec<Vec<f32>>,
        cache_key: Vec<u32>,
    },
    MeshExpression {
        cmd_idx: usize,
        id: i32,
        surface_type: i32,
        flags: i32,
        params: Vec<f32>,
        position: &'a [Vec<FloatWord>],
        normal: &'a [Vec<FloatWord>],
        uv: &'a [Vec<FloatWord>],
        cache_key: Vec<u32>,
    },
}

fn hash_f32_slice(h: &mut DefaultHasher, values: &[f32]) {
    values.len().hash(h);
    for &v in values {
        v.to_bits().hash(h);
    }
}

fn prepare_3d_pass_ref<'a>(
    commands: &'a [RcDrawCommand],
    snap: &RcFrameSnapshot,
    buf_w: usize,
    buf_h: usize,
) -> (u64, Vec<Resolved3DStep<'a>>) {
    prepare_3d_pass_inner(commands, snap, None, buf_w, buf_h)
}

fn prepare_3d_pass_mut<'a>(
    commands: &'a [RcDrawCommand],
    snap: &mut RcFrameSnapshot,
    buf_w: usize,
    buf_h: usize,
) -> (u64, Vec<Resolved3DStep<'a>>) {
    let mut h = DefaultHasher::new();
    (Arc::as_ptr(&snap.doc) as usize).hash(&mut h);
    buf_w.hash(&mut h);
    buf_h.hash(&mut h);
    snap.orbit_3d.to_bits_key().hash(&mut h);
    snap.wireframe_3d.hash(&mut h);

    let mut steps = Vec::new();
    for (cmd_idx, cmd) in commands.iter().enumerate() {
        let RcDrawCommand::ThreeD(cmd3d) = cmd else {
            continue;
        };
        if let Rc3DCommand::VectorExpression {
            id,
            dimension,
            program,
            ..
        } = cmd3d
        {
            crate::three_d::vector_rpn::apply_vector_expression(
                *id,
                *dimension,
                program,
                &mut snap.floats,
            );
            continue;
        }
        resolve_one_3d_cmd(cmd_idx, cmd3d, snap, &mut h, &mut steps);
    }
    (h.finish(), steps)
}

fn prepare_3d_pass_inner<'a>(
    commands: &'a [RcDrawCommand],
    snap: &RcFrameSnapshot,
    _unused: Option<()>,
    buf_w: usize,
    buf_h: usize,
) -> (u64, Vec<Resolved3DStep<'a>>) {
    let mut h = DefaultHasher::new();
    (Arc::as_ptr(&snap.doc) as usize).hash(&mut h);
    buf_w.hash(&mut h);
    buf_h.hash(&mut h);
    snap.orbit_3d.to_bits_key().hash(&mut h);
    snap.wireframe_3d.hash(&mut h);

    let mut steps = Vec::new();
    for (cmd_idx, cmd) in commands.iter().enumerate() {
        let RcDrawCommand::ThreeD(cmd3d) = cmd else {
            continue;
        };
        resolve_one_3d_cmd(cmd_idx, cmd3d, snap, &mut h, &mut steps);
    }
    (h.finish(), steps)
}

fn resolve_one_3d_cmd<'a>(
    cmd_idx: usize,
    cmd3d: &'a Rc3DCommand,
    snap: &RcFrameSnapshot,
    h: &mut DefaultHasher,
    steps: &mut Vec<Resolved3DStep<'a>>,
) {
    match cmd3d {
        Rc3DCommand::DefineMesh {
            id,
            indices,
            verts,
            normals,
            uv,
        } => {
            0u8.hash(h);
            id.hash(h);
            cmd_idx.hash(h);
            steps.push(Resolved3DStep::DefineMesh {
                cmd_idx,
                id: *id,
                indices,
                verts,
                normals,
                uv,
            });
        }
        Rc3DCommand::SetCamera {
            projection,
            proj_params,
            view_params,
        } => {
            let proj: Vec<f32> = proj_params.iter().map(|&w| snap.float(w)).collect();
            let view: Vec<f32> = view_params.iter().map(|&w| snap.float(w)).collect();
            1u8.hash(h);
            projection.hash(h);
            hash_f32_slice(h, &proj);
            hash_f32_slice(h, &view);
            steps.push(Resolved3DStep::SetCamera {
                projection: *projection,
                proj,
                view,
            });
        }
        Rc3DCommand::MatrixOp { sub, args } => {
            let resolved: Vec<f32> = args.iter().map(|&w| snap.float(w)).collect();
            2u8.hash(h);
            sub.hash(h);
            hash_f32_slice(h, &resolved);
            steps.push(Resolved3DStep::MatrixOp {
                sub: *sub,
                args: resolved,
            });
        }
        Rc3DCommand::DrawMesh {
            mesh_id,
            mode,
            paint,
        } => {
            let color_argb = resolve_paint_argb(paint, snap);
            3u8.hash(h);
            mesh_id.hash(h);
            mode.hash(h);
            color_argb.hash(h);
            steps.push(Resolved3DStep::DrawMesh {
                mesh_id: *mesh_id,
                mode: *mode,
                color_argb,
            });
        }
        Rc3DCommand::PaintState { sub, params } => {
            let resolved: Vec<f32> = params.iter().map(|&w| snap.float(w)).collect();
            4u8.hash(h);
            sub.hash(h);
            hash_f32_slice(h, &resolved);
            steps.push(Resolved3DStep::PaintState {
                sub: *sub,
                params: resolved,
            });
        }
        Rc3DCommand::SetLights {
            types,
            colors,
            params,
        } => {
            let resolved: Vec<f32> = params.iter().map(|&w| snap.float(w)).collect();
            5u8.hash(h);
            types.hash(h);
            colors.hash(h);
            hash_f32_slice(h, &resolved);
            steps.push(Resolved3DStep::SetLights {
                types,
                colors,
                params: resolved,
            });
        }
        Rc3DCommand::VectorExpression { .. } => {}
        Rc3DCommand::SetTexture { bitmap_id } => {
            6u8.hash(h);
            bitmap_id.hash(h);
            steps.push(Resolved3DStep::SetTexture {
                bitmap_id: *bitmap_id,
            });
        }
        Rc3DCommand::MeshPrimitive {
            id,
            prim_type,
            segments,
            flags,
            channels,
        } => {
            let seg = snap.float(*segments);
            let resolved_channels: Vec<Vec<f32>> = channels
                .iter()
                .map(|ch| ch.iter().map(|&w| snap.float(w)).collect())
                .collect();
            let mut cache_key = Vec::new();
            cache_key.push(seg.to_bits());
            for ch in &resolved_channels {
                cache_key.push(ch.len() as u32);
                for &v in ch {
                    cache_key.push(v.to_bits());
                }
            }
            7u8.hash(h);
            id.hash(h);
            prim_type.hash(h);
            flags.hash(h);
            cache_key.hash(h);
            steps.push(Resolved3DStep::MeshPrimitive {
                cmd_idx,
                id: *id,
                prim_type: *prim_type,
                segments: seg,
                flags: *flags,
                channels: resolved_channels,
                cache_key,
            });
        }
        Rc3DCommand::MeshExpression {
            id,
            surface_type,
            flags,
            params,
            position,
            normal,
            uv,
        } => {
            let resolved_params: Vec<f32> = params.iter().map(|&w| snap.float(w)).collect();
            let mut cache_key = Vec::new();
            for &v in &resolved_params {
                cache_key.push(v.to_bits());
            }
            // Capture every referenced float variable and float array into the cache key so
            // time-varying surfaces rebuild while static surfaces stay cached.
            for group in [position, normal, uv] {
                for expr in group {
                    for &word in expr {
                        if word.is_array_reference() {
                            if let Some(arr_id) = word.reference_id() {
                                if let Some(arr) = snap.float_arrays.get(&arr_id) {
                                    cache_key.push(arr.len() as u32);
                                    for &v in arr {
                                        cache_key.push(v.to_bits());
                                    }
                                } else {
                                    cache_key.push(u32::MAX);
                                }
                            }
                        } else if crate::three_d::vector_rpn::is_resolvable_token(word) {
                            cache_key.push(snap.float(word).to_bits());
                        }
                    }
                }
            }
            8u8.hash(h);
            id.hash(h);
            surface_type.hash(h);
            flags.hash(h);
            cache_key.hash(h);
            steps.push(Resolved3DStep::MeshExpression {
                cmd_idx,
                id: *id,
                surface_type: *surface_type,
                flags: *flags,
                params: resolved_params,
                position,
                normal,
                uv,
                cache_key,
            });
        }
    }
}

fn execute_3d_pass(
    engine: &mut Rc3DEngine,
    mesh_cache: &mut HashMap<usize, (Vec<u32>, Option<Arc<Rc3DMeshData>>)>,
    steps: &[Resolved3DStep<'_>],
    snap: &RcFrameSnapshot,
    buf_w: usize,
    buf_h: usize,
) -> Vec<Option<Rc3DComposite>> {
    engine.begin_pass(buf_w, buf_h, snap.orbit_3d, snap.wireframe_3d);
    let mut composites = Vec::new();

    for step in steps {
        match step {
            Resolved3DStep::DefineMesh {
                cmd_idx,
                id,
                indices,
                verts,
                normals,
                uv,
            } => {
                let mesh = mesh_cache
                    .entry(*cmd_idx)
                    .or_insert_with(|| {
                        (
                            Vec::new(),
                            Some(Arc::new(Rc3DMeshData {
                                verts: verts.to_vec(),
                                normals: normals.to_vec(),
                                indices: indices.to_vec(),
                                uv: if uv.is_empty() {
                                    None
                                } else {
                                    Some(uv.to_vec())
                                },
                            })),
                        )
                    })
                    .1
                    .clone();
                if let Some(m) = mesh {
                    engine.define_mesh(*id, m);
                }
            }
            Resolved3DStep::SetCamera {
                projection,
                proj,
                view,
            } => {
                engine.set_camera(*projection, proj, view);
            }
            Resolved3DStep::MatrixOp { sub, args } => {
                engine.matrix_op(*sub, args);
            }
            Resolved3DStep::PaintState { sub, params } => match *sub {
                three_d::P3_CLEAR_DEPTH => engine.clear_depth(),
                three_d::P3_MATERIAL if params.len() >= 2 => {
                    engine.set_material(params[0], params[1]);
                }
                three_d::P3_DEPTH_BIAS if params.len() >= 2 => {
                    engine.set_depth_bias(params[0], params[1]);
                }
                _ => {}
            },
            Resolved3DStep::SetLights {
                types,
                colors,
                params,
            } => {
                engine.set_lights(types, colors, params);
            }
            Resolved3DStep::SetTexture { bitmap_id } => {
                let resolved_id = if *bitmap_id == 0 {
                    0
                } else if (*bitmap_id & 0x4000_0000) != 0 {
                    snap.int_value(*bitmap_id & 0xffff)
                } else {
                    *bitmap_id & 0xffff
                };
                let tex = if resolved_id == 0 {
                    None
                } else {
                    snap.textures_3d.get(&resolved_id).cloned()
                };
                engine.set_texture(tex);
            }
            Resolved3DStep::MeshPrimitive {
                cmd_idx,
                id,
                prim_type,
                segments,
                flags,
                channels,
                cache_key,
            } => {
                let mesh = match mesh_cache.get(cmd_idx) {
                    Some((k, m)) if k == cache_key => m.clone(),
                    _ => {
                        let built = crate::three_d::primitives::build_primitive(
                            *prim_type, *segments, *flags, channels,
                        )
                        .map(Arc::new);
                        mesh_cache.insert(*cmd_idx, (cache_key.clone(), built.clone()));
                        built
                    }
                };
                if let Some(m) = mesh {
                    engine.define_mesh(*id, m);
                }
            }
            Resolved3DStep::MeshExpression {
                cmd_idx,
                id,
                surface_type,
                flags,
                params,
                position,
                normal,
                uv,
                cache_key,
            } => {
                let mesh = match mesh_cache.get(cmd_idx) {
                    Some((k, m)) if k == cache_key => m.clone(),
                    _ => {
                        let built = crate::three_d::mesh_expr::generate_mesh_expression(
                            *surface_type,
                            *flags,
                            params,
                            position,
                            normal,
                            uv,
                            &snap.floats,
                            &snap.float_arrays,
                        )
                        .map(Arc::new);
                        mesh_cache.insert(*cmd_idx, (cache_key.clone(), built.clone()));
                        built
                    }
                };
                if let Some(m) = mesh {
                    engine.define_mesh(*id, m);
                }
            }
            Resolved3DStep::DrawMesh {
                mesh_id,
                mode,
                color_argb,
            } => {
                engine.set_base_color(*color_argb);
                composites.push(engine.draw_mesh_to_composite(*mesh_id, *mode));
            }
        }
    }

    composites
}

fn resolve_paint_background(
    paint: &RcPaint,
    snap: &RcFrameSnapshot,
    bounds: Bounds<Pixels>,
) -> Background {
    if let Some(grad) = &paint.gradient {
        return resolve_gradient_background(grad, paint, snap, bounds);
    }
    Background::from(resolve_paint_color(paint, snap))
}

fn resolve_gradient_background(
    grad: &RcGradient,
    paint: &RcPaint,
    snap: &RcFrameSnapshot,
    _bounds: Bounds<Pixels>,
) -> Background {
    let alpha = snap.float(paint.alpha);
    let resolve_stop_color = |idx: usize| -> Hsla {
        let word = grad.color_words.get(idx).copied().unwrap_or(0);
        let argb = if (grad.color_register & (1u32 << idx.min(15))) != 0 {
            snap.color_argb(word)
        } else {
            word as u32
        };
        argb_with_alpha(argb, alpha)
    };

    if grad.color_words.len() >= 2 && grad.kind == 0 && grad.coord_words.len() >= 4 {
        let x0 = snap.float(grad.coord_words[0]);
        let y0 = snap.float(grad.coord_words[1]);
        let x1 = snap.float(grad.coord_words[2]);
        let y1 = snap.float(grad.coord_words[3]);
        // CSS linear-gradient angle: 0 deg = bottom->top, 90 deg = left->right, 180 deg = top->bottom.
        let angle = (x1 - x0).atan2(-(y1 - y0)).to_degrees().rem_euclid(360.0);
        let c0 = resolve_stop_color(0);
        let c1 = resolve_stop_color(grad.color_words.len() - 1);
        let s0 = grad
            .stop_words
            .first()
            .map(|w| snap.float(*w))
            .unwrap_or(0.0);
        let s1 = grad
            .stop_words
            .last()
            .map(|w| snap.float(*w))
            .unwrap_or(1.0);
        linear_gradient(angle, linear_color_stop(c0, s0), linear_color_stop(c1, s1))
    } else if !grad.color_words.is_empty() {
        Background::from(resolve_stop_color(0))
    } else {
        Background::from(argb_to_hsla(paint.color_argb))
    }
}

fn emit_quad_shape(
    ops: &mut Vec<PreparedOp>,
    rect: Bounds<Pixels>,
    radii: Corners<Pixels>,
    paint: &RcPaint,
    snap: &RcFrameSnapshot,
    matrix: Affine2D,
) {
    let do_fill = paint.style == 0 || paint.style == 2;
    let do_stroke = paint.style == 1 || paint.style == 2;
    if do_fill {
        ops.push(PreparedOp::QuadFill {
            bounds: rect,
            bg: resolve_paint_background(paint, snap, rect),
            radii,
        });
    }
    if do_stroke {
        let w = (snap.coord(paint.stroke_width) * matrix.avg_scale()).max(1.0);
        ops.push(PreparedOp::QuadStroke {
            bounds: rect,
            color: resolve_paint_color(paint, snap),
            width: px(w),
            radii,
        });
    }
}

fn emit_polygon(
    ops: &mut Vec<PreparedOp>,
    pts: &[Point<Pixels>],
    closed: bool,
    paint: &RcPaint,
    snap: &RcFrameSnapshot,
    matrix: Affine2D,
) {
    if pts.len() < 2 {
        return;
    }
    let do_fill = (paint.style == 0 || paint.style == 2) && closed;
    let do_stroke = paint.style == 1 || paint.style == 2 || !closed;

    if do_fill {
        let mut pb = PathBuilder::fill();
        pb.move_to(pts[0]);
        for &p in &pts[1..] {
            pb.line_to(p);
        }
        pb.close();
        if let Ok(path) = pb.build() {
            ops.push(PreparedOp::Path {
                path,
                bg: resolve_paint_background(paint, snap, Bounds::default()),
            });
        }
    }
    if do_stroke {
        let w = (snap.coord(paint.stroke_width) * matrix.avg_scale()).max(1.0);
        let mut pb = PathBuilder::stroke(px(w));
        pb.move_to(pts[0]);
        for &p in &pts[1..] {
            pb.line_to(p);
        }
        if closed {
            pb.close();
        }
        if let Ok(path) = pb.build() {
            ops.push(PreparedOp::Path {
                path,
                bg: Background::from(resolve_paint_color(paint, snap)),
            });
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn emit_rc_path(
    ops: &mut Vec<PreparedOp>,
    words: &[crate::wire::FloatWord],
    paint: &RcPaint,
    snap: &RcFrameSnapshot,
    matrix: Affine2D,
    ox: f32,
    oy: f32,
    scale: f32,
    bounds: Bounds<Pixels>,
) {
    let to_pt = |x: f32, y: f32| -> Point<Pixels> {
        let (tx, ty) = matrix.apply(x * scale, y * scale);
        point(px(ox + tx), px(oy + ty))
    };

    let build = |mut pb: PathBuilder| -> Option<Path> {
        let mut i = 0;
        let mut has_verb = false;
        while i < words.len() {
            let Some(verb) = words[i].reference_id() else {
                break;
            };
            i += 1;
            match verb {
                path_cmd::MOVE => {
                    if i + 2 > words.len() {
                        break;
                    }
                    let x = snap.float(words[i]);
                    let y = snap.float(words[i + 1]);
                    pb.move_to(to_pt(x, y));
                    has_verb = true;
                    i += 2;
                }
                path_cmd::LINE => {
                    if i + 4 > words.len() {
                        break;
                    }
                    // Skip 2 legacy padding words after verb.
                    let x = snap.float(words[i + 2]);
                    let y = snap.float(words[i + 3]);
                    pb.line_to(to_pt(x, y));
                    has_verb = true;
                    i += 4;
                }
                path_cmd::QUADRATIC => {
                    if i + 6 > words.len() {
                        break;
                    }
                    let cx = snap.float(words[i + 2]);
                    let cy = snap.float(words[i + 3]);
                    let x = snap.float(words[i + 4]);
                    let y = snap.float(words[i + 5]);
                    pb.curve_to(to_pt(x, y), to_pt(cx, cy));
                    has_verb = true;
                    i += 6;
                }
                path_cmd::CONIC => {
                    if i + 7 > words.len() {
                        break;
                    }
                    let cx = snap.float(words[i + 2]);
                    let cy = snap.float(words[i + 3]);
                    let x = snap.float(words[i + 4]);
                    let y = snap.float(words[i + 5]);
                    pb.curve_to(to_pt(x, y), to_pt(cx, cy));
                    has_verb = true;
                    i += 7;
                }
                path_cmd::CUBIC => {
                    if i + 8 > words.len() {
                        break;
                    }
                    let c1x = snap.float(words[i + 2]);
                    let c1y = snap.float(words[i + 3]);
                    let c2x = snap.float(words[i + 4]);
                    let c2y = snap.float(words[i + 5]);
                    let x = snap.float(words[i + 6]);
                    let y = snap.float(words[i + 7]);
                    pb.cubic_bezier_to(to_pt(x, y), to_pt(c1x, c1y), to_pt(c2x, c2y));
                    has_verb = true;
                    i += 8;
                }
                path_cmd::CLOSE => {
                    pb.close();
                    has_verb = true;
                }
                path_cmd::DONE => break,
                _ => break,
            }
        }
        if has_verb { pb.build().ok() } else { None }
    };

    let do_fill = paint.style == 0 || paint.style == 2;
    let do_stroke = paint.style == 1 || paint.style == 2;
    if do_fill && let Some(path) = build(PathBuilder::fill()) {
        ops.push(PreparedOp::Path {
            path,
            bg: resolve_paint_background(paint, snap, bounds),
        });
    }
    if do_stroke {
        let w = (snap.coord(paint.stroke_width) * matrix.avg_scale()).max(1.0);
        if let Some(path) = build(PathBuilder::stroke(px(w))) {
            ops.push(PreparedOp::Path {
                path,
                bg: Background::from(resolve_paint_color(paint, snap)),
            });
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn sample_ellipse_arc<F>(
    cx: f32,
    cy: f32,
    rx: f32,
    ry: f32,
    start_deg: f32,
    sweep_deg: f32,
    steps: usize,
    to_pt: F,
) -> Vec<Point<Pixels>>
where
    F: Fn(f32, f32) -> Point<Pixels>,
{
    let mut pts = Vec::with_capacity(steps + 1);
    for i in 0..=steps {
        let t = i as f32 / steps as f32;
        let deg = start_deg + sweep_deg * t;
        let rad = deg * PI / 180.0;
        let x = cx + rx * rad.cos();
        let y = cy + ry * rad.sin();
        pts.push(to_pt(x, y));
    }
    pts
}

fn sample_round_rect<F>(
    left: f32,
    top: f32,
    right: f32,
    bottom: f32,
    rx: f32,
    ry: f32,
    to_pt: F,
) -> Vec<Point<Pixels>>
where
    F: Fn(f32, f32) -> Point<Pixels>,
{
    let l = left.min(right);
    let r = left.max(right);
    let t = top.min(bottom);
    let b = top.max(bottom);
    let rx = rx.min((r - l) * 0.5).max(0.0);
    let ry = ry.min((b - t) * 0.5).max(0.0);
    if rx < 1e-3 && ry < 1e-3 {
        return vec![to_pt(l, t), to_pt(r, t), to_pt(r, b), to_pt(l, b)];
    }
    let mut pts = Vec::with_capacity(36);
    let corners = [
        (r - rx, t + ry, -90.0, 90.0),
        (r - rx, b - ry, 0.0, 90.0),
        (l + rx, b - ry, 90.0, 90.0),
        (l + rx, t + ry, 180.0, 90.0),
    ];
    for (cx, cy, start, sweep) in corners {
        pts.extend(sample_ellipse_arc(cx, cy, rx, ry, start, sweep, 8, &to_pt));
    }
    pts
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rotated_circle_at_45_degrees_retains_full_diameter() {
        let m = Affine2D::IDENTITY.rotate_around(45.0, 50.0, 50.0);
        let pts = sample_ellipse_arc(50.0, 50.0, 20.0, 20.0, 0.0, 360.0, 48, |x, y| {
            let (tx, ty) = m.apply(x, y);
            point(px(tx), px(ty))
        });
        let min_x = pts
            .iter()
            .map(|p| f32::from(p.x))
            .fold(f32::INFINITY, f32::min);
        let max_x = pts
            .iter()
            .map(|p| f32::from(p.x))
            .fold(f32::NEG_INFINITY, f32::max);
        let min_y = pts
            .iter()
            .map(|p| f32::from(p.y))
            .fold(f32::INFINITY, f32::min);
        let max_y = pts
            .iter()
            .map(|p| f32::from(p.y))
            .fold(f32::NEG_INFINITY, f32::max);
        assert!(
            (max_x - min_x - 40.0).abs() < 0.2,
            "width={}",
            max_x - min_x
        );
        assert!(
            (max_y - min_y - 40.0).abs() < 0.2,
            "height={}",
            max_y - min_y
        );
    }
}
