//! Decoded Remote Compose document IR (immutable once decoded).

use std::collections::HashMap;

use crate::wire::FloatWord;

#[derive(Debug, Clone)]
pub struct RcHeader {
    pub major: i32,
    pub minor: i32,
    pub patch: i32,
    pub width: i32,
    pub height: i32,
    pub density_at_generation: f32,
    pub density_behavior: i32,
    pub modern: bool,
}

#[derive(Debug, Clone)]
pub struct RcDocument {
    pub header: RcHeader,
    pub root: RcNode,
    pub texts: HashMap<i32, String>,
    pub floats: HashMap<i32, f32>,
    pub integers: HashMap<i32, i32>,
    pub booleans: HashMap<i32, bool>,
    pub longs: HashMap<i32, i64>,
    pub colors: HashMap<i32, u32>,
    pub dark_colors: HashMap<i32, u32>,
    pub named_variables: Vec<RcNamedVar>,
    pub float_expressions: Vec<RcFloatExpr>,
    pub int_expressions: Vec<RcIntExpr>,
    pub color_expressions: Vec<RcColorExpr>,
    pub color_attributes: Vec<RcColorAttr>,
    pub text_ops: Vec<RcTextOp>,
    pub id_lists: HashMap<i32, Vec<i32>>,
    pub float_lists: HashMap<i32, Vec<FloatWord>>,
    pub bitmaps: HashMap<i32, RcBitmap>,
    pub paths: HashMap<i32, RcPath>,
    pub click_areas: Vec<RcClickArea>,
    pub component_values: Vec<RcComponentValue>,
    pub vector_expressions: Vec<RcVectorExpr>,
    pub operation_count: usize,
    pub unsupported_ops: Vec<RcUnsupportedOp>,
    pub uses_moving_system_vars: bool,
    pub has_3d: bool,
    pub three_d_draw_count: usize,
    pub three_d_mesh_count: usize,
}

#[derive(Debug, Clone)]
pub struct RcVectorExpr {
    pub id: i32,
    pub dimension: u8,
    pub flags: u8,
    pub program: Vec<FloatWord>,
}

#[derive(Debug, Clone, Copy)]
pub struct RcComponentValue {
    pub value_type: i32,
    pub component_id: i32,
    pub value_id: i32,
}

#[derive(Debug, Clone)]
pub struct RcUnsupportedOp {
    pub opcode: u8,
    pub name: &'static str,
    pub offset: usize,
    pub note: String,
}

#[derive(Debug, Clone)]
pub struct RcNamedVar {
    pub id: i32,
    pub var_type: i32,
    pub name: String,
}

#[derive(Debug, Clone)]
pub struct RcFloatExpr {
    pub id: i32,
    pub words: Vec<FloatWord>,
    pub animation_words: Option<Vec<FloatWord>>,
}

#[derive(Debug, Clone)]
pub struct RcIntExpr {
    pub out_id: i32,
    pub mask: i32,
    pub values: Vec<i32>,
}

#[derive(Debug, Clone)]
pub struct RcColorExpr {
    pub out_id: i32,
    pub mode_and_alpha: i32,
    pub first: i32,
    pub second: i32,
    pub third: i32,
}

#[derive(Debug, Clone)]
pub struct RcColorAttr {
    pub out_id: i32,
    pub color_id: i32,
    pub attr_type: i32,
}

#[derive(Debug, Clone)]
pub enum RcTextOp {
    FromFloat {
        out_id: i32,
        value: FloatWord,
        digits_before: i16,
        digits_after: i16,
        flags: i32,
    },
    Merge {
        out_id: i32,
        left_id: i32,
        right_id: i32,
    },
    Lookup {
        out_id: i32,
        list_id: i32,
        index: FloatWord,
    },
    LookupInt {
        out_id: i32,
        list_id: i32,
        index_id: i32,
    },
    Transform {
        out_id: i32,
        text_id: i32,
        start: FloatWord,
        length: FloatWord,
        op: i32,
    },
    Subtext {
        out_id: i32,
        text_id: i32,
        start: FloatWord,
        length: FloatWord,
    },
    Length {
        out_id: i32,
        text_id: i32,
    },
}

#[derive(Debug, Clone)]
pub struct RcBitmap {
    pub id: i32,
    pub width: u32,
    pub height: u32,
    pub pixel_type: u16,
    pub encoding: u16,
    pub data: Vec<u8>,
}

#[derive(Debug, Clone)]
pub struct RcPath {
    pub id: i32,
    pub even_odd: bool,
    pub words: Vec<FloatWord>,
}

#[derive(Debug, Clone)]
pub struct RcClickArea {
    pub id: i32,
    pub content_description_id: i32,
    pub left: FloatWord,
    pub top: FloatWord,
    pub right: FloatWord,
    pub bottom: FloatWord,
    pub metadata_id: i32,
}

#[derive(Debug, Clone)]
pub struct RcNode {
    pub component_id: i32,
    pub kind: RcNodeKind,
    pub modifiers: Vec<RcModifier>,
    pub children: Vec<RcNode>,
    pub draw_commands: Vec<RcDrawCommand>,
    pub semantics: Option<RcSemantics>,
    pub theme_filter: i32,
}

impl RcNode {
    pub fn new(component_id: i32, kind: RcNodeKind) -> Self {
        Self {
            component_id,
            kind,
            modifiers: Vec::new(),
            children: Vec::new(),
            draw_commands: Vec::new(),
            semantics: None,
            theme_filter: -1,
        }
    }
}

#[derive(Debug, Clone)]
pub enum RcNodeKind {
    Root,
    Content,
    Box {
        h_pos: i32,
        v_pos: i32,
    },
    Row {
        h_pos: i32,
        v_pos: i32,
        spaced_by: FloatWord,
        collapsible: bool,
    },
    Column {
        h_pos: i32,
        v_pos: i32,
        spaced_by: FloatWord,
        collapsible: bool,
    },
    Flow {
        h_pos: i32,
        v_pos: i32,
        spaced_by: FloatWord,
        max_items_per_row: i32,
        max_lines: i32,
    },
    State {
        h_pos: i32,
        v_pos: i32,
        index_id: i32,
    },
    FitBox {
        h_pos: i32,
        v_pos: i32,
    },
    Canvas,
    CanvasContent,
    Text(RcTextProps),
    Image {
        bitmap_id: i32,
        scale_type: i32,
        alpha: FloatWord,
    },
    Custom {
        config_id: i32,
    },
}

#[derive(Debug, Clone)]
pub struct RcTextProps {
    pub text_id: i32,
    pub color_argb: u32,
    pub color_id: Option<i32>,
    pub font_size: FloatWord,
    pub font_style: i32,
    pub font_weight: FloatWord,
    pub font_family_id: i32,
    pub text_align: i32,
    pub overflow: i32,
    pub max_lines: i32,
    pub letter_spacing: Option<FloatWord>,
    pub line_height_add: Option<FloatWord>,
    pub line_height_mult: Option<FloatWord>,
    pub underline: bool,
    pub strikethrough: bool,
}

impl Default for RcTextProps {
    fn default() -> Self {
        Self {
            text_id: -1,
            color_argb: 0xff00_0000,
            color_id: None,
            font_size: FloatWord::literal(16.0),
            font_style: 0,
            font_weight: FloatWord::literal(400.0),
            font_family_id: -1,
            text_align: 5, // start
            overflow: 1,   // clip
            max_lines: i32::MAX,
            letter_spacing: None,
            line_height_add: None,
            line_height_mult: None,
            underline: false,
            strikethrough: false,
        }
    }
}

#[derive(Debug, Clone)]
pub struct RcSemantics {
    pub content_description_id: i32,
    pub role: i32,
    pub text_id: i32,
    pub clickable: bool,
    pub enabled: bool,
}

#[derive(Debug, Clone)]
pub enum RcModifier {
    Width {
        dim_type: i32,
        value: FloatWord,
    },
    Height {
        dim_type: i32,
        value: FloatWord,
    },
    WidthIn {
        min: FloatWord,
        max: FloatWord,
    },
    HeightIn {
        min: FloatWord,
        max: FloatWord,
    },
    Padding {
        left: FloatWord,
        top: FloatWord,
        right: FloatWord,
        bottom: FloatWord,
    },
    Background {
        flags: i32,
        color_id: i32,
        red: FloatWord,
        green: FloatWord,
        blue: FloatWord,
        alpha: FloatWord,
        shape_type: i32,
    },
    Border {
        flags: i32,
        color_id: i32,
        width: FloatWord,
        rounded_corner: FloatWord,
        red: FloatWord,
        green: FloatWord,
        blue: FloatWord,
        alpha: FloatWord,
        shape_type: i32,
    },
    ClipRect,
    RoundedClipRect {
        top_start: FloatWord,
        top_end: FloatWord,
        bottom_start: FloatWord,
        bottom_end: FloatWord,
    },
    Offset {
        x: FloatWord,
        y: FloatWord,
    },
    Visibility {
        visibility_id: i32,
    },
    ZIndex {
        value: FloatWord,
    },
    GraphicsLayer {
        alpha: Option<FloatWord>,
        scale_x: Option<FloatWord>,
        scale_y: Option<FloatWord>,
        rotation_z: Option<FloatWord>,
        translation_x: Option<FloatWord>,
        translation_y: Option<FloatWord>,
        shadow_elevation: Option<FloatWord>,
        shape: Option<i32>,
        shape_radius: Option<FloatWord>,
    },
    Scroll {
        direction: i32,
        position: FloatWord,
        max: FloatWord,
        notch_max: FloatWord,
    },
    Click {
        actions: Vec<RcAction>,
    },
    TouchDown {
        actions: Vec<RcAction>,
    },
    TouchUp {
        actions: Vec<RcAction>,
    },
    CollapsiblePriority {
        orientation: i32,
        priority: FloatWord,
    },
}

#[derive(Debug, Clone)]
pub enum RcAction {
    HostAction {
        action_id: i32,
    },
    HostNamedAction {
        name_text_id: i32,
        value_type: i32,
        value_id: i32,
    },
    HostMetadataAction {
        action_id: i32,
        metadata_text_id: i32,
    },
    ValueIntChange {
        target_id: i32,
        value: i32,
    },
    ValueIntExprChange {
        target_id: i32,
        expr_id: i32,
    },
    ValueFloatChange {
        target_id: i32,
        value: FloatWord,
    },
    ValueFloatExprChange {
        target_id: i32,
        expr_id: i32,
    },
    ValueStringChange {
        target_id: i32,
        value_id: i32,
    },
}

#[derive(Debug, Clone)]
pub struct RcGradient {
    pub kind: u32, // 0 linear, 1 radial, 2 sweep
    pub color_words: Vec<i32>,
    pub color_register: u32,
    pub stop_words: Vec<FloatWord>,
    pub coord_words: Vec<FloatWord>,
    pub tile_mode: i32,
}

#[derive(Debug, Clone)]
pub struct RcPaint {
    pub color_argb: u32,
    pub color_id: Option<i32>,
    pub alpha: FloatWord,
    pub stroke_width: FloatWord,
    pub style: u32, // 0 fill, 1 stroke, 2 fill+stroke
    pub stroke_cap: u32,
    pub stroke_join: u32,
    pub text_size: FloatWord,
    pub gradient: Option<RcGradient>,
}

impl Default for RcPaint {
    fn default() -> Self {
        Self {
            color_argb: 0xff00_0000,
            color_id: None,
            alpha: FloatWord::literal(1.0),
            stroke_width: FloatWord::literal(1.0),
            style: 0,
            stroke_cap: 0,
            stroke_join: 0,
            text_size: FloatWord::literal(16.0),
            gradient: None,
        }
    }
}

#[derive(Debug, Clone)]
pub enum RcDrawCommand {
    MatrixSave,
    MatrixRestore,
    MatrixTranslate {
        dx: FloatWord,
        dy: FloatWord,
    },
    MatrixScale {
        sx: FloatWord,
        sy: FloatWord,
        px: FloatWord,
        py: FloatWord,
    },
    MatrixRotate {
        angle: FloatWord,
        px: FloatWord,
        py: FloatWord,
    },
    MatrixSkew {
        kx: FloatWord,
        ky: FloatWord,
    },
    ClipRect {
        left: FloatWord,
        top: FloatWord,
        right: FloatWord,
        bottom: FloatWord,
    },
    ClipPath {
        path_id: i32,
        region_op: i32,
    },
    DrawRect {
        left: FloatWord,
        top: FloatWord,
        right: FloatWord,
        bottom: FloatWord,
        paint: RcPaint,
    },
    DrawRoundRect {
        left: FloatWord,
        top: FloatWord,
        right: FloatWord,
        bottom: FloatWord,
        rx: FloatWord,
        ry: FloatWord,
        paint: RcPaint,
    },
    DrawCircle {
        cx: FloatWord,
        cy: FloatWord,
        radius: FloatWord,
        paint: RcPaint,
    },
    DrawOval {
        left: FloatWord,
        top: FloatWord,
        right: FloatWord,
        bottom: FloatWord,
        paint: RcPaint,
    },
    DrawLine {
        x1: FloatWord,
        y1: FloatWord,
        x2: FloatWord,
        y2: FloatWord,
        paint: RcPaint,
    },
    DrawArc {
        left: FloatWord,
        top: FloatWord,
        right: FloatWord,
        bottom: FloatWord,
        start_angle: FloatWord,
        sweep_angle: FloatWord,
        paint: RcPaint,
    },
    DrawSector {
        left: FloatWord,
        top: FloatWord,
        right: FloatWord,
        bottom: FloatWord,
        start_angle: FloatWord,
        sweep_angle: FloatWord,
        paint: RcPaint,
    },
    DrawPath {
        path_id: i32,
        paint: RcPaint,
    },
    DrawText {
        text_id: i32,
        start: i32,
        end: i32,
        x: FloatWord,
        y: FloatWord,
        rtl: bool,
        paint: RcPaint,
    },
    DrawTextAnchored {
        text_id: i32,
        x: FloatWord,
        y: FloatWord,
        pan_x: FloatWord,
        pan_y: FloatWord,
        flags: i32,
        paint: RcPaint,
    },
    DrawBitmap {
        image_id: i32,
        left: FloatWord,
        top: FloatWord,
        right: FloatWord,
        bottom: FloatWord,
        paint: RcPaint,
    },
    DrawBitmapScaled {
        image_id: i32,
        src_left: FloatWord,
        src_top: FloatWord,
        src_right: FloatWord,
        src_bottom: FloatWord,
        dst_left: FloatWord,
        dst_top: FloatWord,
        dst_right: FloatWord,
        dst_bottom: FloatWord,
        scale_type: i32,
        scale_factor: FloatWord,
        paint: RcPaint,
    },
    DrawContent,
    ThreeD(Rc3DCommand),
}

/// Draft 3D extension commands (`androidx.remote.draft-3d`, opcodes 110–118 and 120),
/// preserved in document order alongside 2D draw commands.
#[derive(Debug, Clone)]
pub enum Rc3DCommand {
    DefineMesh {
        id: i32,
        indices: Vec<i32>,
        verts: Vec<f32>,
        normals: Vec<f32>,
        uv: Vec<f32>,
    },
    SetCamera {
        projection: i32,
        proj_params: Vec<FloatWord>,
        view_params: Vec<FloatWord>,
    },
    MatrixOp {
        sub: i32,
        args: Vec<FloatWord>,
    },
    DrawMesh {
        mesh_id: i32,
        mode: i32,
        paint: RcPaint,
    },
    PaintState {
        sub: i32,
        params: Vec<FloatWord>,
    },
    SetLights {
        types: Vec<i32>,
        colors: Vec<u32>,
        params: Vec<FloatWord>,
    },
    VectorExpression {
        id: i32,
        dimension: u8,
        flags: u8,
        program: Vec<FloatWord>,
    },
    MeshExpression {
        id: i32,
        surface_type: i32,
        flags: i32,
        params: Vec<FloatWord>,
        position: Vec<Vec<FloatWord>>,
        normal: Vec<Vec<FloatWord>>,
        uv: Vec<Vec<FloatWord>>,
    },
    SetTexture {
        bitmap_id: i32,
    },
    MeshPrimitive {
        id: i32,
        prim_type: i32,
        segments: FloatWord,
        flags: i32,
        channels: Vec<Vec<FloatWord>>,
    },
}
