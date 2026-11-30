//! Binary `.rc` stream decoder producing an immutable [`RcDocument`].

use std::collections::HashMap;

use crate::model::*;
use crate::wire::*;

const LIBRARY_API_LEVEL: i32 = 8;
const PROFILE_BITS: i32 = 0x7fff_ffff;

/// A scope pushed onto the decoder stack; every scope is closed by `CONTAINER_END` (214).
#[derive(Debug)]
enum Scope {
    Node(RcNode),
    ActionList {
        target: ActionTarget,
        actions: Vec<RcAction>,
    },
    /// Structural/inert container whose body is either executed inline or skipped (e.g. CanvasOperations, RunAction, LayoutCompute).
    Transparent,
    /// Skipped container (e.g. a non-taken ConditionalOperations branch or unsupported container).
    Ignored,
}

#[derive(Debug, Clone, Copy)]
enum ActionTarget {
    Click,
    TouchDown,
    TouchUp,
    TouchCancel,
    RunAction,
}

#[derive(Debug, Clone, Default)]
struct RawTextStyle {
    ints: HashMap<u8, i32>,
    floats: HashMap<u8, FloatWord>,
    bools: HashMap<u8, bool>,
}

/// Options controlling which optional wire extensions are accepted when decoding `.rc` streams.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DecodeOptions {
    /// Enable the draft 3D extension (`androidx.remote.draft-3d`, opcodes 110–118 and 120).
    pub enable_3d: bool,
}

impl DecodeOptions {
    /// Decode only core AndroidX operations; draft 3D opcodes fail with `WireError::Unsupported`.
    pub const fn core_only() -> Self {
        Self { enable_3d: false }
    }

    /// Decode core operations plus the draft 3D extension.
    pub const fn with_3d() -> Self {
        Self { enable_3d: true }
    }
}

impl Default for DecodeOptions {
    fn default() -> Self {
        Self::with_3d()
    }
}

/// Decodes a Remote Compose `.rc` binary payload into an [`RcDocument`] with default extensions.
pub fn decode_document(bytes: &[u8]) -> Result<RcDocument, WireError> {
    decode_document_with_options(bytes, DecodeOptions::default())
}

/// Decodes a Remote Compose `.rc` binary payload with explicit [`DecodeOptions`].
pub fn decode_document_with_options(
    bytes: &[u8],
    options: DecodeOptions,
) -> Result<RcDocument, WireError> {
    let mut r = WireReader::new(bytes);

    let first_op = r.read_u8("header opcode")?;
    if first_op != opcode::HEADER {
        return Err(r.malformed(format!(
            "document must start with Header (0), got opcode {first_op}"
        )));
    }
    let header = decode_header(&mut r)?;

    let mut texts: HashMap<i32, String> = HashMap::new();
    let mut floats: HashMap<i32, f32> = HashMap::new();
    let mut integers: HashMap<i32, i32> = HashMap::new();
    let mut booleans: HashMap<i32, bool> = HashMap::new();
    let mut longs: HashMap<i32, i64> = HashMap::new();
    let mut colors: HashMap<i32, u32> = HashMap::new();
    let mut dark_colors: HashMap<i32, u32> = HashMap::new();
    let mut named_variables: Vec<RcNamedVar> = Vec::new();
    let mut float_expressions: Vec<RcFloatExpr> = Vec::new();
    let mut int_expressions: Vec<RcIntExpr> = Vec::new();
    let mut color_expressions: Vec<RcColorExpr> = Vec::new();
    let mut color_attributes: Vec<RcColorAttr> = Vec::new();
    let mut text_ops: Vec<RcTextOp> = Vec::new();
    let mut id_lists: HashMap<i32, Vec<i32>> = HashMap::new();
    let mut float_lists: HashMap<i32, Vec<FloatWord>> = HashMap::new();
    let mut bitmaps: HashMap<i32, RcBitmap> = HashMap::new();
    let mut paths: HashMap<i32, RcPath> = HashMap::new();
    let mut click_areas: Vec<RcClickArea> = Vec::new();
    let mut component_values: Vec<RcComponentValue> = Vec::new();
    let mut vector_expressions: Vec<RcVectorExpr> = Vec::new();
    let mut text_styles: HashMap<i32, RawTextStyle> = HashMap::new();
    let mut unsupported_ops: Vec<RcUnsupportedOp> = Vec::new();

    let mut paint = RcPaint::default();
    let mut current_theme_filter: i32 = -1;
    let mut scopes: Vec<Scope> = Vec::new();
    let mut root: Option<RcNode> = None;
    let mut implicit_canvas: Option<RcNode> = None;
    let mut operation_count: usize = 1;
    let mut uses_moving_system_vars = false;
    let mut has_3d = false;
    let mut three_d_draw_count: usize = 0;
    let mut three_d_mesh_count: usize = 0;

    while !r.is_at_end() {
        if operation_count >= MAX_OPERATIONS {
            return Err(r.malformed("operation count limit exceeded"));
        }
        let op_offset = r.offset();
        let op = r.read_u8("opcode")?;
        operation_count += 1;

        let in_ignored = scopes.iter().any(|s| matches!(s, Scope::Ignored));

        match op {
            opcode::CONTAINER_END => {
                if let Some(popped) = scopes.pop() {
                    match popped {
                        Scope::Node(node) => {
                            if let Some(parent) = find_top_node_mut(&mut scopes) {
                                parent.children.push(node);
                            } else if root.is_none() {
                                root = Some(node);
                            } else if let Some(ref mut r_node) = root {
                                r_node.children.push(node);
                            }
                        }
                        Scope::ActionList { target, actions } => {
                            if !in_ignored && let Some(node) = find_top_node_mut(&mut scopes) {
                                match target {
                                    ActionTarget::Click => {
                                        node.modifiers.push(RcModifier::Click { actions })
                                    }
                                    ActionTarget::TouchDown => {
                                        node.modifiers.push(RcModifier::TouchDown { actions })
                                    }
                                    ActionTarget::TouchUp => {
                                        node.modifiers.push(RcModifier::TouchUp { actions })
                                    }
                                    ActionTarget::TouchCancel | ActionTarget::RunAction => {}
                                }
                            }
                        }
                        Scope::Transparent | Scope::Ignored => {}
                    }
                }
            }

            opcode::SKIP => {
                let cond = r.read_i32("skip.cond")?;
                let value = r.read_i32("skip.value")?;
                let skip_len = r.read_count("skip.length", MAX_BLOB_BYTES)?;
                let should_skip = match cond {
                    1 => LIBRARY_API_LEVEL < value,
                    2 => LIBRARY_API_LEVEL > value,
                    3 => LIBRARY_API_LEVEL == value,
                    4 => LIBRARY_API_LEVEL != value,
                    5 => (PROFILE_BITS & value) != 0,
                    6 => (PROFILE_BITS & value) == 0,
                    _ => false,
                };
                if should_skip {
                    r.skip_raw_bytes("skip.bytes", skip_len)?;
                }
            }

            opcode::THEME => {
                let t = r.read_i32("theme")?;
                if !in_ignored {
                    current_theme_filter = t;
                }
            }

            opcode::ROOT_CONTENT_BEHAVIOR => {
                let _scroll = r.read_i32("scroll")?;
                let _alignment = r.read_i32("alignment")?;
                let _sizing = r.read_i32("sizing")?;
                let _mode = r.read_i32("mode")?;
            }

            opcode::ROOT_CONTENT_DESCRIPTION => {
                let _text_id = r.read_i32("text_id")?;
            }

            opcode::REM => {
                let _ = r.read_utf8("rem")?;
            }

            opcode::DEBUG_MESSAGE => {
                let _ = r.read_i32("text_id")?;
                let _ = r.read_float_word("value")?;
                let _ = r.read_i32("flags")?;
            }

            opcode::WAKE_IN => {
                let _ = r.read_float_word("wake")?;
            }

            opcode::HAPTIC_FEEDBACK => {
                let _ = r.read_i32("haptic_type")?;
            }

            opcode::ANIMATION_SPEC => {
                let _anim_id = r.read_i32("animation_id")?;
                let _motion_dur = r.read_float_word("motion_dur")?;
                let _motion_ease = r.read_i32("motion_ease")?;
                let _vis_dur = r.read_float_word("vis_dur")?;
                let _vis_ease = r.read_i32("vis_ease")?;
                let enter = r.read_i32("enter_anim")?;
                let exit = r.read_i32("exit_anim")?;
                if (enter & 0xff) == 8 || (exit & 0xff) == 8 {
                    let _ = r.read_i32("enter_fn")?;
                    let _ = r.read_i32("exit_fn")?;
                }
            }

            // ----- Data definitions -----
            opcode::DATA_TEXT => {
                let id = r.read_i32("text.id")?;
                let text = r.read_utf8("text.value")?;
                if !in_ignored {
                    texts.insert(id, text);
                }
            }

            opcode::DATA_FLOAT => {
                let id = r.read_i32("float.id")?;
                let word = r.read_float_word("float.value")?;
                if !in_ignored {
                    if let Some(lit) = word.as_literal_f32() {
                        floats.insert(id, lit);
                        integers.entry(id).or_insert(lit as i32);
                    } else {
                        if let Some(ref_id) = word.reference_id()
                            && system_var::is_moving(ref_id)
                        {
                            uses_moving_system_vars = true;
                        }
                        float_expressions.push(RcFloatExpr {
                            id,
                            words: vec![word],
                            animation_words: None,
                        });
                    }
                }
            }

            opcode::ANIMATED_FLOAT => {
                let id = r.read_i32("float_expr.id")?;
                let lengths = r.read_u32("float_expr.lengths")?;
                let expr_len = (lengths & 0xffff) as usize;
                let anim_len = (lengths >> 16) as usize;
                if expr_len > 64 {
                    return Err(r.malformed(format!("float expression too long: {expr_len}")));
                }
                let mut words = Vec::with_capacity(expr_len);
                for _ in 0..expr_len {
                    let w = r.read_float_word("float_expr.word")?;
                    if let Some(ref_id) = w.reference_id()
                        && system_var::is_moving(ref_id)
                    {
                        uses_moving_system_vars = true;
                    }
                    words.push(w);
                }
                let animation_words = if anim_len > 0 {
                    let mut anim = Vec::with_capacity(anim_len);
                    for _ in 0..anim_len {
                        anim.push(r.read_float_word("float_expr.anim")?);
                    }
                    Some(anim)
                } else {
                    None
                };
                if !in_ignored {
                    float_expressions.push(RcFloatExpr {
                        id,
                        words,
                        animation_words,
                    });
                }
            }

            opcode::DATA_INT => {
                let id = r.read_i32("int.id")?;
                let v = r.read_i32("int.value")?;
                if !in_ignored {
                    integers.insert(id, v);
                    floats.entry(id).or_insert(v as f32);
                }
            }

            opcode::INTEGER_EXPRESSION => {
                let out_id = r.read_i32("int_expr.out_id")?;
                let mask = r.read_i32("int_expr.mask")?;
                let count = r.read_count("int_expr.count", 512)?;
                let mut values = Vec::with_capacity(count);
                for idx in 0..count {
                    let v = r.read_i32("int_expr.val")?;
                    if idx < 32
                        && ((mask as u32) & (1u32 << idx)) != 0
                        && v < int_op::OFFSET
                        && system_var::is_moving(v)
                    {
                        uses_moving_system_vars = true;
                    }
                    values.push(v);
                }
                if !in_ignored {
                    int_expressions.push(RcIntExpr {
                        out_id,
                        mask,
                        values,
                    });
                }
            }

            opcode::DATA_BOOLEAN => {
                let id = r.read_i32("bool.id")?;
                let v = r.read_bool("bool.val")?;
                if !in_ignored {
                    booleans.insert(id, v);
                    integers.insert(id, if v { 1 } else { 0 });
                }
            }

            opcode::DATA_LONG => {
                let id = r.read_i32("long.id")?;
                let v = r.read_i64("long.val")?;
                if !in_ignored {
                    longs.insert(id, v);
                }
            }

            opcode::COLOR_CONSTANT => {
                let id = r.read_i32("color.id")?;
                let argb = r.read_u32("color.argb")?;
                if !in_ignored {
                    colors.insert(id, argb);
                }
            }

            opcode::COLOR_EXPRESSIONS => {
                let out_id = r.read_i32("color_expr.out_id")?;
                let mode_and_alpha = r.read_i32("color_expr.mode_and_alpha")?;
                let first = r.read_i32("color_expr.first")?;
                let second = r.read_i32("color_expr.second")?;
                let third = r.read_i32("color_expr.third")?;
                if !in_ignored {
                    color_expressions.push(RcColorExpr {
                        out_id,
                        mode_and_alpha,
                        first,
                        second,
                        third,
                    });
                }
            }

            opcode::COLOR_THEME => {
                let out_id = r.read_i32("color_theme.out_id")?;
                let _group_id = r.read_i32("color_theme.group_id")?;
                let _light_idx = r.read_i16("color_theme.light_idx")?;
                let _dark_idx = r.read_i16("color_theme.dark_idx")?;
                let light_fallback = r.read_u32("color_theme.light_fallback")?;
                let dark_fallback = r.read_u32("color_theme.dark_fallback")?;
                if !in_ignored {
                    colors.insert(out_id, light_fallback);
                    dark_colors.insert(out_id, dark_fallback);
                }
            }

            opcode::ATTRIBUTE_COLOR => {
                let out_id = r.read_i32("color_attr.out_id")?;
                let color_id = r.read_i32("color_attr.color_id")?;
                let attr_type = r.read_i16("color_attr.type")? as i32;
                if !in_ignored {
                    color_attributes.push(RcColorAttr {
                        out_id,
                        color_id,
                        attr_type,
                    });
                }
            }

            opcode::NAMED_VARIABLE => {
                let id = r.read_i32("named_var.id")?;
                let var_type = r.read_i32("named_var.type")?;
                let name = r.read_utf8("named_var.name")?;
                if !in_ignored {
                    named_variables.push(RcNamedVar { id, var_type, name });
                }
            }

            opcode::ID_LIST => {
                let id = r.read_i32("id_list.id")?;
                let count = r.read_count("id_list.count", MAX_COLLECTION_ENTRIES)?;
                let mut ids = Vec::with_capacity(count);
                for _ in 0..count {
                    ids.push(r.read_i32("id_list.item")?);
                }
                if !in_ignored {
                    id_lists.insert(id, ids);
                }
            }

            opcode::FLOAT_LIST => {
                let id = r.read_i32("float_list.id")?;
                let count = r.read_count("float_list.count", MAX_COLLECTION_ENTRIES)?;
                let mut vals = Vec::with_capacity(count);
                for _ in 0..count {
                    vals.push(r.read_float_word("float_list.item")?);
                }
                if !in_ignored {
                    float_lists.insert(id, vals);
                }
            }

            opcode::DYNAMIC_FLOAT_LIST => {
                let id = r.read_i32("dyn_float_list.id")?;
                let len_word = r.read_float_word("dyn_float_list.len")?;
                let len = len_word.as_literal_f32().unwrap_or(0.0).max(0.0) as usize;
                if !in_ignored {
                    float_lists.insert(id, vec![FloatWord::literal(0.0); len.min(2_000)]);
                }
            }

            opcode::UPDATE_DYNAMIC_FLOAT_LIST => {
                let _list_id = r.read_i32("update_dyn_list.id")?;
                let _idx = r.read_float_word("update_dyn_list.idx")?;
                let _val = r.read_float_word("update_dyn_list.val")?;
            }

            opcode::ID_MAP => {
                let _id = r.read_i32("id_map.id")?;
                let count = r.read_count("id_map.count", MAX_COLLECTION_ENTRIES)?;
                for _ in 0..count {
                    let _name = r.read_utf8("id_map.name")?;
                    let _ty = r.read_u8("id_map.type")?;
                    let _val_id = r.read_i32("id_map.val_id")?;
                }
            }

            opcode::DATA_MAP_LOOKUP => {
                let _out_id = r.read_i32("map_lookup.out")?;
                let _map_id = r.read_i32("map_lookup.map")?;
                let _key_id = r.read_i32("map_lookup.key")?;
            }

            opcode::ID_LOOKUP => {
                let _out_id = r.read_i32("id_lookup.out")?;
                let _list_id = r.read_i32("id_lookup.list")?;
                let _idx = r.read_float_word("id_lookup.idx")?;
            }

            opcode::DATA_BITMAP => {
                let id = r.read_i32("bitmap.id")?;
                let width_and_type = r.read_u32("bitmap.width_and_type")?;
                let height_and_enc = r.read_u32("bitmap.height_and_enc")?;
                let width = width_and_type & 0xffff;
                let pixel_type = (width_and_type >> 16) as u16;
                let height = height_and_enc & 0xffff;
                let encoding = (height_and_enc >> 16) as u16;
                let data = r.read_byte_array("bitmap.data", MAX_BLOB_BYTES)?;
                if !in_ignored {
                    bitmaps.insert(
                        id,
                        RcBitmap {
                            id,
                            width,
                            height,
                            pixel_type,
                            encoding,
                            data,
                        },
                    );
                }
            }

            opcode::DATA_FONT => {
                let _id = r.read_i32("font.id")?;
                let _ty = r.read_i32("font.type")?;
                let _data = r.read_byte_array("font.data", MAX_BLOB_BYTES)?;
            }

            opcode::BINARY_DATA => {
                let _id = r.read_i32("bin.id")?;
                let _ty = r.read_i32("bin.type")?;
                let _flags = r.read_i32("bin.flags")?;
                let _data = r.read_byte_array("bin.data", MAX_BLOB_BYTES)?;
            }

            opcode::DATA_PATH => {
                let id_and_winding = r.read_u32("path.id_and_winding")?;
                let id = (id_and_winding & 0x00ff_ffff) as i32;
                let even_odd = ((id_and_winding >> 24) & 0xff) == 1;
                let count = r.read_count("path.count", MAX_COLLECTION_ENTRIES)?;
                let mut words = Vec::with_capacity(count);
                for _ in 0..count {
                    words.push(r.read_float_word("path.word")?);
                }
                if !in_ignored {
                    paths.insert(
                        id,
                        RcPath {
                            id,
                            even_odd,
                            words,
                        },
                    );
                }
            }

            opcode::PATH_CREATE => {
                let id = r.read_i32("path_create.id")?;
                let sx = r.read_float_word("path_create.sx")?;
                let sy = r.read_float_word("path_create.sy")?;
                if !in_ignored {
                    let move_tok = FloatWord(0x7fc0_0000 | (path_cmd::MOVE as u32));
                    paths.insert(
                        id,
                        RcPath {
                            id,
                            even_odd: false,
                            words: vec![move_tok, sx, sy],
                        },
                    );
                }
            }

            opcode::PATH_ADD => {
                let id = r.read_i32("path_add.id")?;
                let count = r.read_count("path_add.count", MAX_COLLECTION_ENTRIES)?;
                let mut words = Vec::with_capacity(count);
                for _ in 0..count {
                    words.push(r.read_float_word("path_add.word")?);
                }
                if !in_ignored && let Some(path) = paths.get_mut(&id) {
                    path.words.extend(words);
                }
            }

            opcode::PATH_TWEEN => {
                let _out = r.read_i32("path_tween.out")?;
                let _p1 = r.read_i32("path_tween.p1")?;
                let _p2 = r.read_i32("path_tween.p2")?;
                let _t = r.read_float_word("path_tween.t")?;
                unsupported_ops.push(RcUnsupportedOp {
                    opcode: op,
                    name: opcode::name(op),
                    offset: op_offset,
                    note: "path tweening not yet rendered".into(),
                });
            }

            opcode::PATH_COMBINE => {
                let _out = r.read_i32("path_combine.out")?;
                let _p1 = r.read_i32("path_combine.p1")?;
                let _p2 = r.read_i32("path_combine.p2")?;
                let _op = r.read_u8("path_combine.op")?;
                unsupported_ops.push(RcUnsupportedOp {
                    opcode: op,
                    name: opcode::name(op),
                    offset: op_offset,
                    note: "boolean path combine not yet rendered".into(),
                });
            }

            opcode::PATH_EXPRESSION => {
                let _id = r.read_i32("path_expr.id")?;
                let _flags = r.read_i32("path_expr.flags")?;
                let _min = r.read_float_word("path_expr.min")?;
                let _max = r.read_float_word("path_expr.max")?;
                let _cnt = r.read_float_word("path_expr.cnt")?;
                let xc = r.read_count("path_expr.xc", 64)?;
                for _ in 0..xc {
                    let _ = r.read_float_word("path_expr.x")?;
                }
                let yc = r.read_count("path_expr.yc", 64)?;
                for _ in 0..yc {
                    let _ = r.read_float_word("path_expr.y")?;
                }
                unsupported_ops.push(RcUnsupportedOp {
                    opcode: op,
                    name: opcode::name(op),
                    offset: op_offset,
                    note: "parametric path expression not yet rendered".into(),
                });
            }

            // ----- Text operations -----
            opcode::TEXT_FROM_FLOAT => {
                let out_id = r.read_i32("text_from_float.out")?;
                let value = r.read_float_word("text_from_float.value")?;
                let digits = r.read_u32("text_from_float.digits")?;
                let digits_before = (digits >> 16) as i16;
                let digits_after = (digits & 0xffff) as i16;
                let flags = r.read_i32("text_from_float.flags")?;
                if !in_ignored {
                    text_ops.push(RcTextOp::FromFloat {
                        out_id,
                        value,
                        digits_before,
                        digits_after,
                        flags,
                    });
                }
            }

            opcode::TEXT_MERGE => {
                let out_id = r.read_i32("text_merge.out")?;
                let left_id = r.read_i32("text_merge.left")?;
                let right_id = r.read_i32("text_merge.right")?;
                if !in_ignored {
                    text_ops.push(RcTextOp::Merge {
                        out_id,
                        left_id,
                        right_id,
                    });
                }
            }

            opcode::TEXT_LOOKUP => {
                let out_id = r.read_i32("text_lookup.out")?;
                let list_id = r.read_i32("text_lookup.list")?;
                let index = r.read_float_word("text_lookup.index")?;
                if !in_ignored {
                    text_ops.push(RcTextOp::Lookup {
                        out_id,
                        list_id,
                        index,
                    });
                }
            }

            opcode::TEXT_LOOKUP_INT => {
                let out_id = r.read_i32("text_lookup_int.out")?;
                let list_id = r.read_i32("text_lookup_int.list")?;
                let index_id = r.read_i32("text_lookup_int.index")?;
                if !in_ignored {
                    text_ops.push(RcTextOp::LookupInt {
                        out_id,
                        list_id,
                        index_id,
                    });
                }
            }

            opcode::TEXT_TRANSFORM => {
                let out_id = r.read_i32("text_transform.out")?;
                let text_id = r.read_i32("text_transform.text")?;
                let start = r.read_float_word("text_transform.start")?;
                let length = r.read_float_word("text_transform.length")?;
                let transform_op = r.read_i32("text_transform.op")?;
                if !in_ignored {
                    text_ops.push(RcTextOp::Transform {
                        out_id,
                        text_id,
                        start,
                        length,
                        op: transform_op,
                    });
                }
            }

            opcode::TEXT_SUBTEXT => {
                let out_id = r.read_i32("text_subtext.out")?;
                let text_id = r.read_i32("text_subtext.text")?;
                let start = r.read_float_word("text_subtext.start")?;
                let length = r.read_float_word("text_subtext.length")?;
                if !in_ignored {
                    text_ops.push(RcTextOp::Subtext {
                        out_id,
                        text_id,
                        start,
                        length,
                    });
                }
            }

            opcode::TEXT_LENGTH => {
                let out_id = r.read_i32("text_length.out")?;
                let text_id = r.read_i32("text_length.text")?;
                if !in_ignored {
                    text_ops.push(RcTextOp::Length { out_id, text_id });
                }
            }

            opcode::TEXT_MEASURE => {
                let _out = r.read_i32("text_measure.out")?;
                let _text = r.read_i32("text_measure.text")?;
                let _ty = r.read_i32("text_measure.type")?;
            }

            opcode::ATTRIBUTE_TEXT => {
                let out_id = r.read_i32("attr_text.out")?;
                let text_id = r.read_i32("attr_text.text")?;
                let ty = r.read_i16("attr_text.type")?;
                let _reserved = r.read_u16("attr_text.reserved")?;
                if !in_ignored && ty == 0 {
                    text_ops.push(RcTextOp::Length { out_id, text_id });
                }
            }

            opcode::ATTRIBUTE_IMAGE => {
                let out_id = r.read_i32("attr_img.out")?;
                let image_id = r.read_i32("attr_img.img")?;
                let ty = r.read_i16("attr_img.type")?;
                let argc = r.read_u16("attr_img.argc")? as usize;
                for _ in 0..argc {
                    let _ = r.read_i32("attr_img.arg")?;
                }
                if !in_ignored && let Some(bm) = bitmaps.get(&image_id) {
                    let val = if ty == 0 {
                        bm.width as f32
                    } else {
                        bm.height as f32
                    };
                    floats.insert(out_id, val);
                }
            }

            opcode::ATTRIBUTE_TIME => {
                let _out = r.read_i32("attr_time.out")?;
                let _time_id = r.read_i32("attr_time.time_id")?;
                let _ty = r.read_i16("attr_time.type")?;
                let argc = r.read_i16("attr_time.argc")?.max(0) as usize;
                for _ in 0..argc {
                    let _ = r.read_i32("attr_time.arg")?;
                }
            }

            opcode::COMPONENT_VALUE => {
                let value_type = r.read_i32("comp_val.type")?;
                let component_id = r.read_i32("comp_val.comp_id")?;
                let value_id = r.read_i32("comp_val.val_id")?;
                if !in_ignored {
                    component_values.push(RcComponentValue {
                        value_type,
                        component_id,
                        value_id,
                    });
                }
            }

            opcode::TOUCH_EXPRESSION => {
                let id = r.read_i32("touch_expr.id")?;
                let def = r.read_float_word("touch_expr.default")?;
                let _min = r.read_float_word("touch_expr.min")?;
                let _max = r.read_float_word("touch_expr.max")?;
                let _vel = r.read_float_word("touch_expr.vel")?;
                let _eff = r.read_i32("touch_expr.eff")?;
                let ec = r.read_count("touch_expr.ec", 64)?;
                for _ in 0..ec {
                    let _ = r.read_float_word("touch_expr.e")?;
                }
                let stop_mode_cnt = r.read_u32("touch_expr.stop_cnt")?;
                let sc = (stop_mode_cnt & 0xffff) as usize;
                for _ in 0..sc {
                    let _ = r.read_float_word("touch_expr.s")?;
                }
                let eas_c = r.read_count("touch_expr.eas_cnt", 512)?;
                for _ in 0..eas_c {
                    let _ = r.read_float_word("touch_expr.eas")?;
                }
                if !in_ignored && let Some(v) = def.as_literal_f32() {
                    floats.insert(id, v);
                }
            }

            // ----- TextStyle & Layout components -----
            opcode::TEXT_STYLE => {
                let props = read_text_style_properties(&mut r)?;
                if !in_ignored && let Some(&style_id) = props.ints.get(&text_prop::COMPONENT_ID) {
                    text_styles.insert(style_id, props);
                }
            }

            opcode::LAYOUT_ROOT => {
                let id = r.read_i32("root.id")?;
                if in_ignored {
                    scopes.push(Scope::Ignored);
                } else {
                    let mut node = RcNode::new(id, RcNodeKind::Root);
                    node.theme_filter = current_theme_filter;
                    scopes.push(Scope::Node(node));
                }
            }

            opcode::LAYOUT_CONTENT => {
                let id = r.read_i32("content.id")?;
                if in_ignored {
                    scopes.push(Scope::Ignored);
                } else {
                    let mut node = RcNode::new(id, RcNodeKind::Content);
                    node.theme_filter = current_theme_filter;
                    scopes.push(Scope::Node(node));
                }
            }

            opcode::LAYOUT_BOX => {
                let id = r.read_i32("box.id")?;
                let _anim = r.read_i32("box.anim")?;
                let h_pos = r.read_i32("box.h_pos")?;
                let v_pos = r.read_i32("box.v_pos")?;
                if in_ignored {
                    scopes.push(Scope::Ignored);
                } else {
                    let mut node = RcNode::new(id, RcNodeKind::Box { h_pos, v_pos });
                    node.theme_filter = current_theme_filter;
                    scopes.push(Scope::Node(node));
                }
            }

            opcode::LAYOUT_ROW | opcode::LAYOUT_COLLAPSIBLE_ROW => {
                let id = r.read_i32("row.id")?;
                let _anim = r.read_i32("row.anim")?;
                let h_pos = r.read_i32("row.h_pos")?;
                let v_pos = r.read_i32("row.v_pos")?;
                let spaced_by = r.read_float_word("row.spaced_by")?;
                if in_ignored {
                    scopes.push(Scope::Ignored);
                } else {
                    let mut node = RcNode::new(
                        id,
                        RcNodeKind::Row {
                            h_pos,
                            v_pos,
                            spaced_by,
                            collapsible: op == opcode::LAYOUT_COLLAPSIBLE_ROW,
                        },
                    );
                    node.theme_filter = current_theme_filter;
                    scopes.push(Scope::Node(node));
                }
            }

            opcode::LAYOUT_COLUMN | opcode::LAYOUT_COLLAPSIBLE_COLUMN => {
                let id = r.read_i32("col.id")?;
                let _anim = r.read_i32("col.anim")?;
                let h_pos = r.read_i32("col.h_pos")?;
                let v_pos = r.read_i32("col.v_pos")?;
                let spaced_by = r.read_float_word("col.spaced_by")?;
                if in_ignored {
                    scopes.push(Scope::Ignored);
                } else {
                    let mut node = RcNode::new(
                        id,
                        RcNodeKind::Column {
                            h_pos,
                            v_pos,
                            spaced_by,
                            collapsible: op == opcode::LAYOUT_COLLAPSIBLE_COLUMN,
                        },
                    );
                    node.theme_filter = current_theme_filter;
                    scopes.push(Scope::Node(node));
                }
            }

            opcode::LAYOUT_FLOW => {
                let id = r.read_i32("flow.id")?;
                let _anim = r.read_i32("flow.anim")?;
                let h_pos = r.read_i32("flow.h_pos")?;
                let v_pos = r.read_i32("flow.v_pos")?;
                let spaced_by = r.read_float_word("flow.spaced_by")?;
                let max_items_per_row = r.read_i32("flow.max_items")?;
                let max_lines = r.read_i32("flow.max_lines")?;
                if in_ignored {
                    scopes.push(Scope::Ignored);
                } else {
                    let mut node = RcNode::new(
                        id,
                        RcNodeKind::Flow {
                            h_pos,
                            v_pos,
                            spaced_by,
                            max_items_per_row,
                            max_lines,
                        },
                    );
                    node.theme_filter = current_theme_filter;
                    scopes.push(Scope::Node(node));
                }
            }

            opcode::LAYOUT_STATE => {
                let id = r.read_i32("state.id")?;
                let _anim = r.read_i32("state.anim")?;
                let h_pos = r.read_i32("state.h_pos")?;
                let v_pos = r.read_i32("state.v_pos")?;
                let index_id = r.read_i32("state.index_id")?;
                if in_ignored {
                    scopes.push(Scope::Ignored);
                } else {
                    let mut node = RcNode::new(
                        id,
                        RcNodeKind::State {
                            h_pos,
                            v_pos,
                            index_id,
                        },
                    );
                    node.theme_filter = current_theme_filter;
                    scopes.push(Scope::Node(node));
                }
            }

            opcode::LAYOUT_FIT_BOX => {
                let id = r.read_i32("fitbox.id")?;
                let _anim = r.read_i32("fitbox.anim")?;
                let h_pos = r.read_i32("fitbox.h_pos")?;
                let v_pos = r.read_i32("fitbox.v_pos")?;
                if in_ignored {
                    scopes.push(Scope::Ignored);
                } else {
                    let mut node = RcNode::new(id, RcNodeKind::FitBox { h_pos, v_pos });
                    node.theme_filter = current_theme_filter;
                    scopes.push(Scope::Node(node));
                }
            }

            opcode::LAYOUT_CANVAS => {
                let id = r.read_i32("canvas.id")?;
                let _anim = r.read_i32("canvas.anim")?;
                if in_ignored {
                    scopes.push(Scope::Ignored);
                } else {
                    let mut node = RcNode::new(id, RcNodeKind::Canvas);
                    node.theme_filter = current_theme_filter;
                    scopes.push(Scope::Node(node));
                }
            }

            opcode::LAYOUT_CANVAS_CONTENT => {
                let id = r.read_i32("canvas_content.id")?;
                if in_ignored {
                    scopes.push(Scope::Ignored);
                } else {
                    let mut node = RcNode::new(id, RcNodeKind::CanvasContent);
                    node.theme_filter = current_theme_filter;
                    scopes.push(Scope::Node(node));
                }
            }

            opcode::LAYOUT_TEXT => {
                let id = r.read_i32("text_layout.id")?;
                let _anim = r.read_i32("text_layout.anim")?;
                let text_id = r.read_i32("text_layout.text_id")?;
                let color_raw = r.read_u32("text_layout.color")?;
                let font_size = r.read_float_word("text_layout.font_size")?;
                let font_style = r.read_i32("text_layout.font_style")?;
                let font_weight = r.read_float_word("text_layout.font_weight")?;
                let font_family_id = r.read_i32("text_layout.font_family_id")?;
                let align_and_flags = r.read_u32("text_layout.align_and_flags")?;
                let overflow = r.read_i32("text_layout.overflow")?;
                let max_lines = r.read_i32("text_layout.max_lines")?;
                if in_ignored {
                    scopes.push(Scope::Ignored);
                } else {
                    let is_dynamic_color = (align_and_flags >> 16) & 1 != 0;
                    let text_align = (align_and_flags & 0xffff) as i32;
                    let props = RcTextProps {
                        text_id,
                        color_argb: if is_dynamic_color {
                            0xff00_0000
                        } else {
                            color_raw
                        },
                        color_id: if is_dynamic_color {
                            Some(color_raw as i32)
                        } else {
                            None
                        },
                        font_size,
                        font_style,
                        font_weight,
                        font_family_id,
                        text_align,
                        overflow,
                        max_lines: if max_lines <= 0 { i32::MAX } else { max_lines },
                        ..Default::default()
                    };
                    let mut node = RcNode::new(id, RcNodeKind::Text(props));
                    node.theme_filter = current_theme_filter;
                    scopes.push(Scope::Node(node));
                }
            }

            opcode::CORE_TEXT => {
                let text_id = r.read_i32("core_text.text_id")?;
                let own = read_text_style_properties(&mut r)?;
                if in_ignored {
                    scopes.push(Scope::Ignored);
                } else {
                    let mut merged = RawTextStyle::default();
                    if let Some(&style_id) = own.ints.get(&text_prop::TEXT_STYLE_ID)
                        && style_id != -1
                        && let Some(parent_style) = text_styles.get(&style_id)
                    {
                        merged = parent_style.clone();
                    }
                    merged.ints.extend(own.ints);
                    merged.floats.extend(own.floats);
                    merged.bools.extend(own.bools);

                    let comp_id = merged
                        .ints
                        .get(&text_prop::COMPONENT_ID)
                        .copied()
                        .unwrap_or(-1);
                    let mut props = RcTextProps {
                        text_id,
                        ..Default::default()
                    };
                    if let Some(&c) = merged.ints.get(&text_prop::COLOR) {
                        props.color_argb = c as u32;
                    }
                    if let Some(&cid) = merged.ints.get(&text_prop::COLOR_ID)
                        && cid >= 0
                    {
                        props.color_id = Some(cid);
                    }
                    if let Some(&fs) = merged.floats.get(&text_prop::FONT_SIZE) {
                        props.font_size = fs;
                    }
                    if let Some(&style) = merged.ints.get(&text_prop::FONT_STYLE) {
                        props.font_style = style;
                    }
                    if let Some(&fw) = merged.floats.get(&text_prop::FONT_WEIGHT) {
                        props.font_weight = fw;
                    }
                    if let Some(&ff) = merged.ints.get(&text_prop::FONT_FAMILY) {
                        props.font_family_id = ff;
                    }
                    if let Some(&ta) = merged.ints.get(&text_prop::TEXT_ALIGN) {
                        props.text_align = ta;
                    }
                    if let Some(&ov) = merged.ints.get(&text_prop::OVERFLOW) {
                        props.overflow = ov;
                    }
                    if let Some(&ml) = merged.ints.get(&text_prop::MAX_LINES)
                        && ml > 0
                    {
                        props.max_lines = ml;
                    }
                    props.letter_spacing = merged.floats.get(&text_prop::LETTER_SPACING).copied();
                    props.line_height_add = merged.floats.get(&text_prop::LINE_HEIGHT_ADD).copied();
                    props.line_height_mult = merged
                        .floats
                        .get(&text_prop::LINE_HEIGHT_MULTIPLIER)
                        .copied();
                    props.underline = merged
                        .bools
                        .get(&text_prop::UNDERLINE)
                        .copied()
                        .unwrap_or(false);
                    props.strikethrough = merged
                        .bools
                        .get(&text_prop::STRIKETHROUGH)
                        .copied()
                        .unwrap_or(false);

                    let mut node = RcNode::new(comp_id, RcNodeKind::Text(props));
                    node.theme_filter = current_theme_filter;
                    scopes.push(Scope::Node(node));
                }
            }

            opcode::LAYOUT_IMAGE => {
                let id = r.read_i32("image.id")?;
                let _anim = r.read_i32("image.anim")?;
                let bitmap_id = r.read_i32("image.bitmap_id")?;
                let scale_type = r.read_i32("image.scale_type")?;
                let alpha = r.read_float_word("image.alpha")?;
                if in_ignored {
                    scopes.push(Scope::Ignored);
                } else {
                    let mut node = RcNode::new(
                        id,
                        RcNodeKind::Image {
                            bitmap_id,
                            scale_type,
                            alpha,
                        },
                    );
                    node.theme_filter = current_theme_filter;
                    scopes.push(Scope::Node(node));
                }
            }

            opcode::LAYOUT_CUSTOM => {
                let id = r.read_i32("custom.id")?;
                let _anim = r.read_i32("custom.anim")?;
                let config_id = r.read_i32("custom.config_id")?;
                let prop_count = r.read_count("custom.props", 2000)?;
                for _ in 0..prop_count {
                    let _ty = r.read_i16("custom.prop.type")?;
                    let _dt = r.read_i16("custom.prop.data_type")?;
                    let _val = r.read_u32("custom.prop.val")?;
                }
                if in_ignored {
                    scopes.push(Scope::Ignored);
                } else {
                    unsupported_ops.push(RcUnsupportedOp {
                        opcode: op,
                        name: opcode::name(op),
                        offset: op_offset,
                        note: format!("custom component config_id={config_id}"),
                    });
                    let mut node = RcNode::new(id, RcNodeKind::Custom { config_id });
                    node.theme_filter = current_theme_filter;
                    scopes.push(Scope::Node(node));
                }
            }

            opcode::LAYOUT_RC_DOC => {
                let id = r.read_i32("rc_doc.id")?;
                let _anim = r.read_i32("rc_doc.anim")?;
                let _url_id = r.read_i32("rc_doc.url_id")?;
                if in_ignored {
                    scopes.push(Scope::Ignored);
                } else {
                    unsupported_ops.push(RcUnsupportedOp {
                        opcode: op,
                        name: opcode::name(op),
                        offset: op_offset,
                        note: "embedded RcDocLayout not yet supported".into(),
                    });
                    scopes.push(Scope::Node(RcNode::new(
                        id,
                        RcNodeKind::Box { h_pos: 1, v_pos: 4 },
                    )));
                }
            }

            opcode::MAP_RC_DOC_VARIABLES => {
                let _doc_id = r.read_i32("map_rc_doc.doc_id")?;
                let _mode = r.read_u8("map_rc_doc.mode")?;
                let _local_id = r.read_i32("map_rc_doc.local_id")?;
                let _remote = r.read_i32("map_rc_doc.remote")?;
            }

            // ----- Modifiers -----
            opcode::MODIFIER_WIDTH => {
                let dim_type = r.read_i32("width.type")?;
                let value = r.read_float_word("width.value")?;
                if !in_ignored && let Some(node) = find_top_node_mut(&mut scopes) {
                    node.modifiers.push(RcModifier::Width { dim_type, value });
                }
            }

            opcode::MODIFIER_HEIGHT => {
                let dim_type = r.read_i32("height.type")?;
                let value = r.read_float_word("height.value")?;
                if !in_ignored && let Some(node) = find_top_node_mut(&mut scopes) {
                    node.modifiers.push(RcModifier::Height { dim_type, value });
                }
            }

            opcode::MODIFIER_WIDTH_IN => {
                let min = r.read_float_word("width_in.min")?;
                let max = r.read_float_word("width_in.max")?;
                if !in_ignored && let Some(node) = find_top_node_mut(&mut scopes) {
                    node.modifiers.push(RcModifier::WidthIn { min, max });
                }
            }

            opcode::MODIFIER_HEIGHT_IN => {
                let min = r.read_float_word("height_in.min")?;
                let max = r.read_float_word("height_in.max")?;
                if !in_ignored && let Some(node) = find_top_node_mut(&mut scopes) {
                    node.modifiers.push(RcModifier::HeightIn { min, max });
                }
            }

            opcode::MODIFIER_DIMENSION_CONSTRAINTS => {
                let ctype = r.read_u8("dim_constraints.type")?;
                let min = r.read_float_word("dim_constraints.min")?;
                let max = r.read_float_word("dim_constraints.max")?;
                if !in_ignored && let Some(node) = find_top_node_mut(&mut scopes) {
                    match ctype {
                        0 | 2 => node.modifiers.push(RcModifier::WidthIn { min, max }),
                        _ => node.modifiers.push(RcModifier::HeightIn { min, max }),
                    }
                }
            }

            opcode::MODIFIER_PADDING => {
                let left = r.read_float_word("padding.left")?;
                let top = r.read_float_word("padding.top")?;
                let right = r.read_float_word("padding.right")?;
                let bottom = r.read_float_word("padding.bottom")?;
                if !in_ignored && let Some(node) = find_top_node_mut(&mut scopes) {
                    node.modifiers.push(RcModifier::Padding {
                        left,
                        top,
                        right,
                        bottom,
                    });
                }
            }

            opcode::MODIFIER_BACKGROUND => {
                let flags = r.read_i32("bg.flags")?;
                let color_id = r.read_i32("bg.color_id")?;
                let _r1 = r.read_i32("bg.r1")?;
                let _r2 = r.read_i32("bg.r2")?;
                let red = r.read_float_word("bg.red")?;
                let green = r.read_float_word("bg.green")?;
                let blue = r.read_float_word("bg.blue")?;
                let alpha = r.read_float_word("bg.alpha")?;
                let shape_type = r.read_i32("bg.shape_type")?;
                if !in_ignored && let Some(node) = find_top_node_mut(&mut scopes) {
                    node.modifiers.push(RcModifier::Background {
                        flags,
                        color_id,
                        red,
                        green,
                        blue,
                        alpha,
                        shape_type,
                    });
                }
            }

            opcode::MODIFIER_BORDER => {
                let flags = r.read_i32("border.flags")?;
                let color_id = r.read_i32("border.color_id")?;
                let _wire_ver = r.read_i32("border.wire_ver")?;
                let _reserved = r.read_i32("border.reserved")?;
                let width = r.read_float_word("border.width")?;
                let rounded_corner = r.read_float_word("border.rounded_corner")?;
                let red = r.read_float_word("border.red")?;
                let green = r.read_float_word("border.green")?;
                let blue = r.read_float_word("border.blue")?;
                let alpha = r.read_float_word("border.alpha")?;
                let shape_type = r.read_i32("border.shape_type")?;
                if !in_ignored && let Some(node) = find_top_node_mut(&mut scopes) {
                    node.modifiers.push(RcModifier::Border {
                        flags,
                        color_id,
                        width,
                        rounded_corner,
                        red,
                        green,
                        blue,
                        alpha,
                        shape_type,
                    });
                }
            }

            opcode::MODIFIER_CLIP_RECT => {
                if !in_ignored && let Some(node) = find_top_node_mut(&mut scopes) {
                    node.modifiers.push(RcModifier::ClipRect);
                }
            }

            opcode::MODIFIER_CLIP_PATH => {
                let _path_id = r.read_i32("clip_path_mod.id")?;
                if !in_ignored && let Some(node) = find_top_node_mut(&mut scopes) {
                    node.modifiers.push(RcModifier::ClipRect);
                }
            }

            opcode::MODIFIER_ROUNDED_CLIP_RECT => {
                let top_start = r.read_float_word("rclip.ts")?;
                let top_end = r.read_float_word("rclip.te")?;
                let bottom_start = r.read_float_word("rclip.bs")?;
                let bottom_end = r.read_float_word("rclip.be")?;
                if !in_ignored && let Some(node) = find_top_node_mut(&mut scopes) {
                    node.modifiers.push(RcModifier::RoundedClipRect {
                        top_start,
                        top_end,
                        bottom_start,
                        bottom_end,
                    });
                }
            }

            opcode::MODIFIER_OFFSET => {
                let x = r.read_float_word("offset.x")?;
                let y = r.read_float_word("offset.y")?;
                if !in_ignored && let Some(node) = find_top_node_mut(&mut scopes) {
                    node.modifiers.push(RcModifier::Offset { x, y });
                }
            }

            opcode::MODIFIER_ZINDEX => {
                let value = r.read_float_word("zindex.value")?;
                if !in_ignored && let Some(node) = find_top_node_mut(&mut scopes) {
                    node.modifiers.push(RcModifier::ZIndex { value });
                }
            }

            opcode::MODIFIER_VISIBILITY => {
                let visibility_id = r.read_i32("visibility.id")?;
                if !in_ignored && let Some(node) = find_top_node_mut(&mut scopes) {
                    node.modifiers
                        .push(RcModifier::Visibility { visibility_id });
                }
            }

            opcode::MODIFIER_GRAPHICS_LAYER => {
                let count = r.read_count("glayer.count", graphics_layer_attr::COUNT)?;
                let mut alpha = None;
                let mut scale_x = None;
                let mut scale_y = None;
                let mut rotation_z = None;
                let mut translation_x = None;
                let mut translation_y = None;
                let mut shadow_elevation = None;
                let mut shape = None;
                let mut shape_radius = None;
                for _ in 0..count {
                    let key = r.read_u32("glayer.key")?;
                    let val_type = key >> 10;
                    let attr = key & 63;
                    match val_type {
                        0 => {
                            let iv = r.read_i32("glayer.int")?;
                            if attr == graphics_layer_attr::SHAPE {
                                shape = Some(iv);
                            }
                        }
                        1 => {
                            let fw = r.read_float_word("glayer.float")?;
                            match attr {
                                graphics_layer_attr::SCALE_X => scale_x = Some(fw),
                                graphics_layer_attr::SCALE_Y => scale_y = Some(fw),
                                graphics_layer_attr::ROTATION_Z => rotation_z = Some(fw),
                                graphics_layer_attr::TRANSLATION_X => translation_x = Some(fw),
                                graphics_layer_attr::TRANSLATION_Y => translation_y = Some(fw),
                                graphics_layer_attr::SHADOW_ELEVATION => {
                                    shadow_elevation = Some(fw)
                                }
                                graphics_layer_attr::ALPHA => alpha = Some(fw),
                                graphics_layer_attr::SHAPE_RADIUS => shape_radius = Some(fw),
                                _ => {}
                            }
                        }
                        _ => {
                            let _ = r.read_u32("glayer.unknown")?;
                        }
                    }
                }
                if !in_ignored && let Some(node) = find_top_node_mut(&mut scopes) {
                    node.modifiers.push(RcModifier::GraphicsLayer {
                        alpha,
                        scale_x,
                        scale_y,
                        rotation_z,
                        translation_x,
                        translation_y,
                        shadow_elevation,
                        shape,
                        shape_radius,
                    });
                }
            }

            opcode::MODIFIER_SCROLL => {
                let direction = r.read_i32("scroll.dir")?;
                let position = r.read_float_word("scroll.pos")?;
                let max = r.read_float_word("scroll.max")?;
                let notch_max = r.read_float_word("scroll.notch_max")?;
                if !in_ignored && let Some(node) = find_top_node_mut(&mut scopes) {
                    node.modifiers.push(RcModifier::Scroll {
                        direction,
                        position,
                        max,
                        notch_max,
                    });
                }
                // `ScrollModifierOperation` is a container modifier closed by `CONTAINER_END` (214).
                scopes.push(if in_ignored {
                    Scope::Ignored
                } else {
                    Scope::Transparent
                });
            }

            opcode::MODIFIER_MARQUEE => {
                let _iter = r.read_i32("marquee.iter")?;
                let _mode = r.read_i32("marquee.mode")?;
                let _rdelay = r.read_float_word("marquee.rdelay")?;
                let _idelay = r.read_float_word("marquee.idelay")?;
                let _spacing = r.read_float_word("marquee.spacing")?;
                let _vel = r.read_float_word("marquee.vel")?;
            }

            opcode::MODIFIER_RIPPLE => {}

            opcode::MODIFIER_COLLAPSIBLE_PRIORITY => {
                let orientation = r.read_i32("cprio.orient")?;
                let priority = r.read_float_word("cprio.priority")?;
                if !in_ignored && let Some(node) = find_top_node_mut(&mut scopes) {
                    node.modifiers.push(RcModifier::CollapsiblePriority {
                        orientation,
                        priority,
                    });
                }
            }

            opcode::MODIFIER_ALIGN_BY => {
                let _line = r.read_float_word("align_by.line")?;
                let _flags = r.read_i32("align_by.flags")?;
            }

            opcode::MODIFIER_DRAW_CONTENT => {}

            opcode::ACCESSIBILITY_SEMANTICS => {
                let content_description_id = r.read_i32("sem.desc")?;
                let role = r.read_u8("sem.role")? as i8 as i32;
                let text_id = r.read_i32("sem.text")?;
                let _state_desc_id = r.read_i32("sem.state_desc")?;
                let _mode = r.read_u8("sem.mode")?;
                let enabled = r.read_bool("sem.enabled")?;
                let clickable = r.read_bool("sem.clickable")?;
                if !in_ignored && let Some(node) = find_top_node_mut(&mut scopes) {
                    node.semantics = Some(RcSemantics {
                        content_description_id,
                        role,
                        text_id,
                        clickable,
                        enabled,
                    });
                }
            }

            // ----- Action containers & Actions -----
            opcode::MODIFIER_CLICK => {
                scopes.push(Scope::ActionList {
                    target: ActionTarget::Click,
                    actions: Vec::new(),
                });
            }

            opcode::MODIFIER_MULTI_CLICK => {
                let _click_type = r.read_i32("multi_click.type")?;
                scopes.push(Scope::ActionList {
                    target: ActionTarget::Click,
                    actions: Vec::new(),
                });
            }

            opcode::MODIFIER_TOUCH_DOWN => {
                scopes.push(Scope::ActionList {
                    target: ActionTarget::TouchDown,
                    actions: Vec::new(),
                });
            }

            opcode::MODIFIER_TOUCH_UP => {
                scopes.push(Scope::ActionList {
                    target: ActionTarget::TouchUp,
                    actions: Vec::new(),
                });
            }

            opcode::MODIFIER_TOUCH_CANCEL => {
                scopes.push(Scope::ActionList {
                    target: ActionTarget::TouchCancel,
                    actions: Vec::new(),
                });
            }

            opcode::RUN_ACTION => {
                scopes.push(Scope::ActionList {
                    target: ActionTarget::RunAction,
                    actions: Vec::new(),
                });
            }

            opcode::CLICK_AREA => {
                let id = r.read_i32("click_area.id")?;
                let content_description_id = r.read_i32("click_area.desc")?;
                let left = r.read_float_word("click_area.l")?;
                let top = r.read_float_word("click_area.t")?;
                let right = r.read_float_word("click_area.r")?;
                let bottom = r.read_float_word("click_area.b")?;
                let metadata_id = r.read_i32("click_area.meta")?;
                if !in_ignored {
                    click_areas.push(RcClickArea {
                        id,
                        content_description_id,
                        left,
                        top,
                        right,
                        bottom,
                        metadata_id,
                    });
                }
            }

            opcode::HOST_ACTION => {
                let action_id = r.read_i32("host_action.id")?;
                push_action(&mut scopes, RcAction::HostAction { action_id });
            }

            opcode::HOST_NAMED_ACTION => {
                let name_text_id = r.read_i32("host_named.name")?;
                let value_type = r.read_i32("host_named.type")?;
                let value_id = r.read_i32("host_named.val")?;
                push_action(
                    &mut scopes,
                    RcAction::HostNamedAction {
                        name_text_id,
                        value_type,
                        value_id,
                    },
                );
            }

            opcode::HOST_METADATA_ACTION => {
                let action_id = r.read_i32("host_meta.id")?;
                let metadata_text_id = r.read_i32("host_meta.meta")?;
                push_action(
                    &mut scopes,
                    RcAction::HostMetadataAction {
                        action_id,
                        metadata_text_id,
                    },
                );
            }

            opcode::VALUE_INTEGER_CHANGE_ACTION => {
                let target_id = r.read_i32("val_int_chg.target")?;
                let value = r.read_i32("val_int_chg.val")?;
                push_action(&mut scopes, RcAction::ValueIntChange { target_id, value });
            }

            opcode::VALUE_INTEGER_EXPRESSION_CHANGE_ACTION => {
                let target_id = unpack_long_id(r.read_i64("val_int_expr_chg.target")?);
                let expr_id = unpack_long_id(r.read_i64("val_int_expr_chg.expr")?);
                push_action(
                    &mut scopes,
                    RcAction::ValueIntExprChange { target_id, expr_id },
                );
            }

            opcode::VALUE_FLOAT_CHANGE_ACTION => {
                let target_id = r.read_i32("val_flt_chg.target")?;
                let value = r.read_float_word("val_flt_chg.val")?;
                push_action(&mut scopes, RcAction::ValueFloatChange { target_id, value });
            }

            opcode::VALUE_FLOAT_EXPRESSION_CHANGE_ACTION => {
                let target_id = r.read_i32("val_flt_expr_chg.target")?;
                let expr_id = r.read_i32("val_flt_expr_chg.expr")?;
                push_action(
                    &mut scopes,
                    RcAction::ValueFloatExprChange { target_id, expr_id },
                );
            }

            opcode::VALUE_STRING_CHANGE_ACTION => {
                let target_id = r.read_i32("val_str_chg.target")?;
                let value_id = r.read_i32("val_str_chg.val")?;
                push_action(
                    &mut scopes,
                    RcAction::ValueStringChange {
                        target_id,
                        value_id,
                    },
                );
            }

            // ----- Structural containers -----
            opcode::CANVAS_OPERATIONS => {
                scopes.push(Scope::Transparent);
            }

            opcode::CONDITIONAL_OPERATIONS => {
                let cond_type = r.read_u8("cond.type")?;
                let left = r.read_float_word("cond.left")?;
                let right = r.read_float_word("cond.right")?;
                let l = crate::expr::resolve_float(left, &floats);
                let rv = crate::expr::resolve_float(right, &floats);
                let taken = match cond_type {
                    0 => l == rv,
                    1 => l != rv,
                    2 => l < rv,
                    3 => l <= rv,
                    4 => l > rv,
                    5 => l >= rv,
                    _ => true,
                };
                if in_ignored || !taken {
                    scopes.push(Scope::Ignored);
                } else {
                    scopes.push(Scope::Transparent);
                }
            }

            opcode::LOOP_START => {
                let _idx_id = r.read_i32("loop.idx")?;
                let _from = r.read_float_word("loop.from")?;
                let _step = r.read_float_word("loop.step")?;
                let _until = r.read_float_word("loop.until")?;
                unsupported_ops.push(RcUnsupportedOp {
                    opcode: op,
                    name: opcode::name(op),
                    offset: op_offset,
                    note: "loop body evaluated once in prototype".into(),
                });
                scopes.push(Scope::Transparent);
            }

            opcode::LAYOUT_COMPUTE => {
                let _ty = r.read_i32("layout_compute.type")?;
                let _bounds = r.read_i32("layout_compute.bounds")?;
                let _anim = r.read_bool("layout_compute.anim")?;
                scopes.push(Scope::Ignored);
            }

            opcode::IMPULSE_START => {
                let _dur = r.read_float_word("impulse.dur")?;
                let _start = r.read_float_word("impulse.start")?;
                scopes.push(Scope::Ignored);
            }

            opcode::IMPULSE_PROCESS => {
                scopes.push(Scope::Ignored);
            }

            opcode::FUNCTION_DEFINE => {
                let _id = r.read_i32("fn_def.id")?;
                let argc = r.read_count("fn_def.argc", 64)?;
                for _ in 0..argc {
                    let _ = r.read_i32("fn_def.arg")?;
                }
                scopes.push(Scope::Ignored);
            }

            opcode::FUNCTION_CALL => {
                let _id = r.read_i32("fn_call.id")?;
                let argc = r.read_count("fn_call.argc", 128)?;
                for _ in 0..argc {
                    let _ = r.read_float_word("fn_call.arg")?;
                }
            }

            opcode::REFERENCED_OPERATIONS => {
                let _id = r.read_i32("ref_ops.id")?;
                scopes.push(Scope::Ignored);
            }

            opcode::INCLUDE_REFERENCED_OPERATIONS => {
                let _id = r.read_i32("inc_ref_ops.id")?;
            }

            opcode::MACRO_DEFINE => {
                let _id = r.read_i32("macro_def.id")?;
                let pc = r.read_count("macro_def.params", MAX_COLLECTION_ENTRIES)?;
                for _ in 0..pc {
                    let _ = r.read_i32("macro_def.param")?;
                }
                let _body = r.read_byte_array("macro_def.body", MAX_BLOB_BYTES)?;
            }

            opcode::MACRO_CALL => {
                let _id = r.read_i32("macro_call.id")?;
                let ac = r.read_count("macro_call.args", MAX_COLLECTION_ENTRIES)?;
                for _ in 0..ac {
                    let _ = r.read_i32("macro_call.arg")?;
                }
            }

            opcode::MACRO_FOR_EACH => {
                let _col = r.read_i32("macro_fe.col")?;
                let _item = r.read_i32("macro_fe.item")?;
                scopes.push(Scope::Ignored);
            }

            opcode::MACRO_ARGUMENT | opcode::MACRO_BLOCK => {
                let _idx = r.read_i32("macro_arg_block.idx")?;
                if op == opcode::MACRO_BLOCK {
                    scopes.push(Scope::Ignored);
                }
            }

            // ----- Paint & Canvas drawing -----
            opcode::PAINT_VALUES => {
                let count = r.read_count("paint.count", 4096)?;
                let mut words = Vec::with_capacity(count);
                for _ in 0..count {
                    words.push(r.read_i32("paint.word")?);
                }
                if !in_ignored {
                    apply_paint_bundle(&words, &mut paint)?;
                }
            }

            opcode::MATRIX_SAVE => {
                if !in_ignored {
                    push_draw(&mut scopes, &mut implicit_canvas, RcDrawCommand::MatrixSave);
                }
            }

            opcode::MATRIX_RESTORE => {
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::MatrixRestore,
                    );
                }
            }

            opcode::MATRIX_TRANSLATE => {
                let dx = r.read_float_word("m_trans.dx")?;
                let dy = r.read_float_word("m_trans.dy")?;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::MatrixTranslate { dx, dy },
                    );
                }
            }

            opcode::MATRIX_SCALE => {
                let sx = r.read_float_word("m_scale.sx")?;
                let sy = r.read_float_word("m_scale.sy")?;
                let px = r.read_float_word("m_scale.px")?;
                let py = r.read_float_word("m_scale.py")?;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::MatrixScale { sx, sy, px, py },
                    );
                }
            }

            opcode::MATRIX_ROTATE => {
                let angle = r.read_float_word("m_rot.angle")?;
                let px = r.read_float_word("m_rot.px")?;
                let py = r.read_float_word("m_rot.py")?;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::MatrixRotate { angle, px, py },
                    );
                }
            }

            opcode::MATRIX_SKEW => {
                let kx = r.read_float_word("m_skew.kx")?;
                let ky = r.read_float_word("m_skew.ky")?;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::MatrixSkew { kx, ky },
                    );
                }
            }

            opcode::CLIP_RECT => {
                let left = r.read_float_word("clip_rect.l")?;
                let top = r.read_float_word("clip_rect.t")?;
                let right = r.read_float_word("clip_rect.r")?;
                let bottom = r.read_float_word("clip_rect.b")?;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::ClipRect {
                            left,
                            top,
                            right,
                            bottom,
                        },
                    );
                }
            }

            opcode::CLIP_PATH => {
                let raw = r.read_i32("clip_path.id")?;
                let path_id = raw & 0x000f_ffff;
                let region_op = raw >> 24;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::ClipPath { path_id, region_op },
                    );
                }
            }

            opcode::DRAW_RECT => {
                let left = r.read_float_word("rect.l")?;
                let top = r.read_float_word("rect.t")?;
                let right = r.read_float_word("rect.r")?;
                let bottom = r.read_float_word("rect.b")?;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::DrawRect {
                            left,
                            top,
                            right,
                            bottom,
                            paint: paint.clone(),
                        },
                    );
                }
            }

            opcode::DRAW_ROUND_RECT => {
                let left = r.read_float_word("rrect.l")?;
                let top = r.read_float_word("rrect.t")?;
                let right = r.read_float_word("rrect.r")?;
                let bottom = r.read_float_word("rrect.b")?;
                let rx = r.read_float_word("rrect.rx")?;
                let ry = r.read_float_word("rrect.ry")?;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::DrawRoundRect {
                            left,
                            top,
                            right,
                            bottom,
                            rx,
                            ry,
                            paint: paint.clone(),
                        },
                    );
                }
            }

            opcode::DRAW_CIRCLE => {
                let cx = r.read_float_word("circle.cx")?;
                let cy = r.read_float_word("circle.cy")?;
                let radius = r.read_float_word("circle.r")?;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::DrawCircle {
                            cx,
                            cy,
                            radius,
                            paint: paint.clone(),
                        },
                    );
                }
            }

            opcode::DRAW_OVAL => {
                let left = r.read_float_word("oval.l")?;
                let top = r.read_float_word("oval.t")?;
                let right = r.read_float_word("oval.r")?;
                let bottom = r.read_float_word("oval.b")?;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::DrawOval {
                            left,
                            top,
                            right,
                            bottom,
                            paint: paint.clone(),
                        },
                    );
                }
            }

            opcode::DRAW_LINE => {
                let x1 = r.read_float_word("line.x1")?;
                let y1 = r.read_float_word("line.y1")?;
                let x2 = r.read_float_word("line.x2")?;
                let y2 = r.read_float_word("line.y2")?;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::DrawLine {
                            x1,
                            y1,
                            x2,
                            y2,
                            paint: paint.clone(),
                        },
                    );
                }
            }

            opcode::DRAW_ARC => {
                let left = r.read_float_word("arc.l")?;
                let top = r.read_float_word("arc.t")?;
                let right = r.read_float_word("arc.r")?;
                let bottom = r.read_float_word("arc.b")?;
                let start_angle = r.read_float_word("arc.start")?;
                let sweep_angle = r.read_float_word("arc.sweep")?;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::DrawArc {
                            left,
                            top,
                            right,
                            bottom,
                            start_angle,
                            sweep_angle,
                            paint: paint.clone(),
                        },
                    );
                }
            }

            opcode::DRAW_SECTOR => {
                let left = r.read_float_word("sector.l")?;
                let top = r.read_float_word("sector.t")?;
                let right = r.read_float_word("sector.r")?;
                let bottom = r.read_float_word("sector.b")?;
                let start_angle = r.read_float_word("sector.start")?;
                let sweep_angle = r.read_float_word("sector.sweep")?;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::DrawSector {
                            left,
                            top,
                            right,
                            bottom,
                            start_angle,
                            sweep_angle,
                            paint: paint.clone(),
                        },
                    );
                }
            }

            opcode::DRAW_PATH => {
                let path_id = r.read_i32("draw_path.id")?;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::DrawPath {
                            path_id,
                            paint: paint.clone(),
                        },
                    );
                }
            }

            opcode::DRAW_TWEEN_PATH => {
                let p1 = r.read_i32("draw_tween.p1")?;
                let _p2 = r.read_i32("draw_tween.p2")?;
                let _t = r.read_float_word("draw_tween.t")?;
                let _s = r.read_float_word("draw_tween.start")?;
                let _e = r.read_float_word("draw_tween.stop")?;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::DrawPath {
                            path_id: p1,
                            paint: paint.clone(),
                        },
                    );
                }
            }

            opcode::DRAW_TEXT_RUN => {
                let text_id = r.read_i32("draw_text.id")?;
                let start = r.read_i32("draw_text.start")?;
                let end = r.read_i32("draw_text.end")?;
                let _ctx_start = r.read_i32("draw_text.ctx_start")?;
                let _ctx_end = r.read_i32("draw_text.ctx_end")?;
                let x = r.read_float_word("draw_text.x")?;
                let y = r.read_float_word("draw_text.y")?;
                let rtl = r.read_bool("draw_text.rtl")?;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::DrawText {
                            text_id,
                            start,
                            end,
                            x,
                            y,
                            rtl,
                            paint: paint.clone(),
                        },
                    );
                }
            }

            opcode::DRAW_TEXT_ANCHOR => {
                let text_id = r.read_i32("draw_text_anc.id")?;
                let x = r.read_float_word("draw_text_anc.x")?;
                let y = r.read_float_word("draw_text_anc.y")?;
                let pan_x = r.read_float_word("draw_text_anc.pan_x")?;
                let pan_y = r.read_float_word("draw_text_anc.pan_y")?;
                let flags = r.read_i32("draw_text_anc.flags")?;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::DrawTextAnchored {
                            text_id,
                            x,
                            y,
                            pan_x,
                            pan_y,
                            flags,
                            paint: paint.clone(),
                        },
                    );
                }
            }

            opcode::DRAW_TEXT_ON_PATH => {
                let _text_id = r.read_i32("dtop.text")?;
                let _path_id = r.read_i32("dtop.path")?;
                let _vo = r.read_float_word("dtop.vo")?;
                let _ho = r.read_float_word("dtop.ho")?;
                unsupported_ops.push(RcUnsupportedOp {
                    opcode: op,
                    name: opcode::name(op),
                    offset: op_offset,
                    note: "text on path not yet rendered".into(),
                });
            }

            opcode::DRAW_TEXT_ON_CIRCLE => {
                let _text_id = r.read_i32("dtoc.text")?;
                let _cx = r.read_float_word("dtoc.cx")?;
                let _cy = r.read_float_word("dtoc.cy")?;
                let _rad = r.read_float_word("dtoc.rad")?;
                let _sa = r.read_float_word("dtoc.sa")?;
                let _wo = r.read_float_word("dtoc.wo")?;
                let _align = r.read_u8("dtoc.align")?;
                let _place = r.read_u8("dtoc.place")?;
                unsupported_ops.push(RcUnsupportedOp {
                    opcode: op,
                    name: opcode::name(op),
                    offset: op_offset,
                    note: "text on circle not yet rendered".into(),
                });
            }

            opcode::DRAW_BITMAP => {
                let image_id = r.read_i32("draw_bm.id")?;
                let left = r.read_float_word("draw_bm.l")?;
                let top = r.read_float_word("draw_bm.t")?;
                let right = r.read_float_word("draw_bm.r")?;
                let bottom = r.read_float_word("draw_bm.b")?;
                let _cd = r.read_i32("draw_bm.cd")?;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::DrawBitmap {
                            image_id,
                            left,
                            top,
                            right,
                            bottom,
                            paint: paint.clone(),
                        },
                    );
                }
            }

            opcode::DRAW_BITMAP_INT => {
                let image_id = r.read_i32("draw_bmi.id")?;
                let sl = r.read_i32("draw_bmi.sl")? as f32;
                let st = r.read_i32("draw_bmi.st")? as f32;
                let sr = r.read_i32("draw_bmi.sr")? as f32;
                let sb = r.read_i32("draw_bmi.sb")? as f32;
                let dl = r.read_i32("draw_bmi.dl")? as f32;
                let dt = r.read_i32("draw_bmi.dt")? as f32;
                let dr = r.read_i32("draw_bmi.dr")? as f32;
                let db = r.read_i32("draw_bmi.db")? as f32;
                let _cd = r.read_i32("draw_bmi.cd")?;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::DrawBitmapScaled {
                            image_id,
                            src_left: FloatWord::literal(sl),
                            src_top: FloatWord::literal(st),
                            src_right: FloatWord::literal(sr),
                            src_bottom: FloatWord::literal(sb),
                            dst_left: FloatWord::literal(dl),
                            dst_top: FloatWord::literal(dt),
                            dst_right: FloatWord::literal(dr),
                            dst_bottom: FloatWord::literal(db),
                            scale_type: 6,
                            scale_factor: FloatWord::literal(1.0),
                            paint: paint.clone(),
                        },
                    );
                }
            }

            opcode::DRAW_BITMAP_SCALED => {
                let image_id = r.read_i32("draw_bms.id")?;
                let src_left = r.read_float_word("draw_bms.sl")?;
                let src_top = r.read_float_word("draw_bms.st")?;
                let src_right = r.read_float_word("draw_bms.sr")?;
                let src_bottom = r.read_float_word("draw_bms.sb")?;
                let dst_left = r.read_float_word("draw_bms.dl")?;
                let dst_top = r.read_float_word("draw_bms.dt")?;
                let dst_right = r.read_float_word("draw_bms.dr")?;
                let dst_bottom = r.read_float_word("draw_bms.db")?;
                let scale_type = r.read_i32("draw_bms.scale_type")?;
                let scale_factor = r.read_float_word("draw_bms.scale_factor")?;
                let _cd = r.read_i32("draw_bms.cd")?;
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::DrawBitmapScaled {
                            image_id,
                            src_left,
                            src_top,
                            src_right,
                            src_bottom,
                            dst_left,
                            dst_top,
                            dst_right,
                            dst_bottom,
                            scale_type,
                            scale_factor,
                            paint: paint.clone(),
                        },
                    );
                }
            }

            opcode::DRAW_CONTENT => {
                if !in_ignored {
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::DrawContent,
                    );
                }
            }

            opcode::DRAW_TO_BITMAP => {
                let _bm_id = r.read_i32("draw_to_bm.id")?;
                let _mode = r.read_i32("draw_to_bm.mode")?;
                let _color = r.read_i32("draw_to_bm.color")?;
                unsupported_ops.push(RcUnsupportedOp {
                    opcode: op,
                    name: opcode::name(op),
                    offset: op_offset,
                    note: "offscreen DrawToBitmap not yet supported".into(),
                });
            }

            opcode::DATA_SHADER => {
                let _sid = r.read_i32("shader.id")?;
                let _tid = r.read_i32("shader.tid")?;
                let sizes = r.read_u32("shader.sizes")?;
                let fc = (sizes & 0xff) as usize;
                let ic = ((sizes >> 8) & 0xff) as usize;
                let bc = ((sizes >> 16) & 0xff) as usize;
                for _ in 0..fc {
                    let _ = r.read_utf8("shader.fu.name")?;
                    let n = r.read_count("shader.fu.n", 1024)?;
                    for _ in 0..n {
                        let _ = r.read_float_word("shader.fu.v")?;
                    }
                }
                for _ in 0..ic {
                    let _ = r.read_utf8("shader.iu.name")?;
                    let n = r.read_count("shader.iu.n", 1024)?;
                    for _ in 0..n {
                        let _ = r.read_i32("shader.iu.v")?;
                    }
                }
                for _ in 0..bc {
                    let _ = r.read_utf8("shader.bu.name")?;
                    let _ = r.read_i32("shader.bu.id")?;
                }
                unsupported_ops.push(RcUnsupportedOp {
                    opcode: op,
                    name: opcode::name(op),
                    offset: op_offset,
                    note: "AGSL runtime shader not supported in GPUI prototype".into(),
                });
            }

            opcode::MATRIX_CONSTANT => {
                let _id = r.read_i32("mconst.id")?;
                let _ty = r.read_i32("mconst.ty")?;
                let n = r.read_count("mconst.n", 16)?;
                for _ in 0..n {
                    let _ = r.read_float_word("mconst.v")?;
                }
            }

            opcode::MATRIX_EXPRESSION => {
                let _id = r.read_i32("mexpr.id")?;
                let _ty = r.read_i32("mexpr.ty")?;
                let n = r.read_count("mexpr.n", 64)?;
                for _ in 0..n {
                    let _ = r.read_float_word("mexpr.v")?;
                }
            }

            opcode::MATRIX_VECTOR_MATH => {
                let _ty = r.read_u16("mvm.ty")?;
                let _mid = r.read_i32("mvm.mid")?;
                let oc = r.read_count("mvm.oc", 8)?;
                for _ in 0..oc {
                    let _ = r.read_i32("mvm.o")?;
                }
                let ic = r.read_count("mvm.ic", 8)?;
                for _ in 0..ic {
                    let _ = r.read_float_word("mvm.i")?;
                }
            }

            opcode::MATRIX_FROM_PATH => {
                let _pid = r.read_i32("mfp.pid")?;
                let _pct = r.read_float_word("mfp.pct")?;
                let _vo = r.read_float_word("mfp.vo")?;
                let _flags = r.read_i32("mfp.flags")?;
            }

            opcode::COMPONENT_START => {
                let _ty = r.read_i32("comp_start.ty")?;
                let _id = r.read_i32("comp_start.id")?;
                let _w = r.read_float_word("comp_start.w")?;
                let _h = r.read_float_word("comp_start.h")?;
            }

            opcode3d::DEFINE_MESH_3D
            | opcode3d::SET_CAMERA_3D
            | opcode3d::MATRIX_3D_OP
            | opcode3d::DRAW_MESH_3D
            | opcode3d::PAINT_3D_STATE
            | opcode3d::SET_LIGHTS_3D
            | opcode3d::VECTOR_EXPRESSION
            | opcode3d::MESH_EXPRESSION_3D
            | opcode3d::SET_TEXTURE_3D
            | opcode3d::MESH_PRIMITIVE_3D => {
                if !options.enable_3d {
                    return Err(WireError::Unsupported {
                        opcode: op,
                        name: opcode::name(op),
                        offset: op_offset,
                        reason: "draft 3D extension is disabled (DecodeOptions::enable_3d = false)"
                            .into(),
                    });
                }
                let cmd = decode_3d_command(op, &mut r, &paint, &mut uses_moving_system_vars)?;
                if !in_ignored {
                    has_3d = true;
                    match &cmd {
                        Rc3DCommand::DefineMesh { .. }
                        | Rc3DCommand::MeshPrimitive { .. }
                        | Rc3DCommand::MeshExpression { .. } => {
                            three_d_mesh_count += 1;
                        }
                        Rc3DCommand::DrawMesh { .. } => {
                            three_d_draw_count += 1;
                        }
                        Rc3DCommand::VectorExpression {
                            id,
                            dimension,
                            flags,
                            program,
                        } => {
                            // Also register top-level vector expressions so declarative layout
                            // nodes can read their outputs during snapshot evaluation.
                            if scopes.is_empty() {
                                vector_expressions.push(RcVectorExpr {
                                    id: *id,
                                    dimension: *dimension,
                                    flags: *flags,
                                    program: program.clone(),
                                });
                            }
                        }
                        _ => {}
                    }
                    push_draw(
                        &mut scopes,
                        &mut implicit_canvas,
                        RcDrawCommand::ThreeD(cmd),
                    );
                }
            }

            other => {
                return Err(WireError::Unsupported {
                    opcode: other,
                    name: opcode::name(other),
                    offset: op_offset,
                    reason: format!("no wire decoder for opcode {other}"),
                });
            }
        }
    }

    // Drain any unclosed scopes gracefully.
    while let Some(popped) = scopes.pop() {
        if let Scope::Node(node) = popped {
            if let Some(parent) = find_top_node_mut(&mut scopes) {
                parent.children.push(node);
            } else if root.is_none() {
                root = Some(node);
            }
        }
    }

    let final_root = match (root, implicit_canvas) {
        (Some(mut r_node), Some(canvas)) => {
            r_node.children.insert(0, canvas);
            r_node
        }
        (Some(r_node), None) => r_node,
        (None, Some(canvas)) => {
            let mut r_node = RcNode::new(0, RcNodeKind::Root);
            r_node.children.push(canvas);
            r_node
        }
        (None, None) => RcNode::new(0, RcNodeKind::Root),
    };

    Ok(RcDocument {
        header,
        root: final_root,
        texts,
        floats,
        integers,
        booleans,
        longs,
        colors,
        dark_colors,
        named_variables,
        float_expressions,
        int_expressions,
        color_expressions,
        color_attributes,
        text_ops,
        id_lists,
        float_lists,
        bitmaps,
        paths,
        click_areas,
        component_values,
        vector_expressions,
        operation_count,
        unsupported_ops,
        uses_moving_system_vars,
        has_3d,
        three_d_draw_count,
        three_d_mesh_count,
    })
}

const MAX_3D_INDICES: usize = 600_000;
const MAX_3D_VERT_FLOATS: usize = 3 * 200_000;
const MAX_3D_LIGHTS: usize = 32;
const MAX_3D_CHANNELS: usize = 8;
const MAX_3D_EXPRESSION: usize = 4096;
const MAX_3D_GROUP: usize = 8;
const MAX_3D_VECTOR_PROGRAM: usize = 512;

fn scan_moving_word(word: FloatWord, uses_moving: &mut bool) {
    if let Some(ref_id) = word.reference_id()
        && system_var::is_moving(ref_id)
    {
        *uses_moving = true;
    }
}

fn read_3d_words(
    r: &mut WireReader<'_>,
    field: &str,
    max: usize,
    uses_moving: &mut bool,
) -> Result<Vec<FloatWord>, WireError> {
    let count = r.read_count(field, max)?;
    let mut out = Vec::with_capacity(count);
    for _ in 0..count {
        let w = r.read_float_word(field)?;
        scan_moving_word(w, uses_moving);
        out.push(w);
    }
    Ok(out)
}

fn read_3d_literal_floats(
    r: &mut WireReader<'_>,
    field: &str,
    count: usize,
) -> Result<Vec<f32>, WireError> {
    let mut out = Vec::with_capacity(count);
    for _ in 0..count {
        out.push(f32::from_bits(r.read_u32(field)?));
    }
    Ok(out)
}

fn read_3d_group(
    r: &mut WireReader<'_>,
    field: &str,
    uses_moving: &mut bool,
) -> Result<Vec<Vec<FloatWord>>, WireError> {
    let count = r.read_count(field, MAX_3D_GROUP)?;
    let mut out = Vec::with_capacity(count);
    for _ in 0..count {
        out.push(read_3d_words(r, field, MAX_3D_EXPRESSION, uses_moving)?);
    }
    Ok(out)
}

fn decode_3d_command(
    op: u8,
    r: &mut WireReader<'_>,
    paint: &RcPaint,
    uses_moving: &mut bool,
) -> Result<Rc3DCommand, WireError> {
    match op {
        opcode3d::DEFINE_MESH_3D => {
            let id = r.read_i32("mesh3d.id")?;
            let index_count = r.read_count("mesh3d.indices", MAX_3D_INDICES)?;
            if !index_count.is_multiple_of(3) {
                return Err(r.malformed(format!(
                    "DefineMesh3D index count {index_count} is not a multiple of 3"
                )));
            }
            let mut indices = Vec::with_capacity(index_count);
            for _ in 0..index_count {
                indices.push(r.read_i32("mesh3d.index")?);
            }
            let vert_count = r.read_count("mesh3d.verts", MAX_3D_VERT_FLOATS)?;
            if !vert_count.is_multiple_of(3) {
                return Err(r.malformed(format!(
                    "DefineMesh3D vertex float count {vert_count} is not xyz triples"
                )));
            }
            let verts = read_3d_literal_floats(r, "mesh3d.verts", vert_count)?;
            let normal_count = r.read_count("mesh3d.normals", MAX_3D_VERT_FLOATS)?;
            if normal_count != 0 && normal_count != vert_count {
                return Err(r.malformed(format!(
                    "DefineMesh3D normals ({normal_count}) do not match vertices ({vert_count})"
                )));
            }
            let normals = read_3d_literal_floats(r, "mesh3d.normals", normal_count)?;
            let uv_count = r.read_count("mesh3d.uv", MAX_3D_VERT_FLOATS)?;
            let expected_uv = (vert_count / 3) * 2;
            if uv_count != 0 && uv_count != expected_uv {
                return Err(r.malformed(format!(
                    "DefineMesh3D UV ({uv_count}) does not match {} vertices",
                    vert_count / 3
                )));
            }
            let uv = read_3d_literal_floats(r, "mesh3d.uv", uv_count)?;
            let max_vertex = (vert_count / 3) as i32;
            for &idx in &indices {
                if idx < 0 || idx >= max_vertex {
                    return Err(r.malformed(format!(
                        "DefineMesh3D index {idx} out of range 0..{max_vertex}"
                    )));
                }
            }
            Ok(Rc3DCommand::DefineMesh {
                id,
                indices,
                verts,
                normals,
                uv,
            })
        }
        opcode3d::SET_CAMERA_3D => {
            let projection = r.read_i32("cam3d.projection")?;
            let proj_params = read_3d_words(r, "cam3d.proj_params", 16, uses_moving)?;
            let view_params = read_3d_words(r, "cam3d.view_params", 16, uses_moving)?;
            Ok(Rc3DCommand::SetCamera {
                projection,
                proj_params,
                view_params,
            })
        }
        opcode3d::MATRIX_3D_OP => {
            let sub = r.read_i32("mat3d.sub")?;
            let args = read_3d_words(r, "mat3d.args", 16, uses_moving)?;
            Ok(Rc3DCommand::MatrixOp { sub, args })
        }
        opcode3d::DRAW_MESH_3D => {
            let mesh_id = r.read_i32("draw3d.mesh_id")?;
            let mode = r.read_i32("draw3d.mode")?;
            Ok(Rc3DCommand::DrawMesh {
                mesh_id,
                mode,
                paint: paint.clone(),
            })
        }
        opcode3d::PAINT_3D_STATE => {
            let sub = r.read_i32("paint3d.sub")?;
            let params = read_3d_words(r, "paint3d.params", 8, uses_moving)?;
            Ok(Rc3DCommand::PaintState { sub, params })
        }
        opcode3d::SET_LIGHTS_3D => {
            let count = r.read_count("lights3d.count", MAX_3D_LIGHTS)?;
            let mut types = Vec::with_capacity(count);
            let mut colors = Vec::with_capacity(count);
            for _ in 0..count {
                types.push(r.read_i32("lights3d.type")?);
                colors.push(r.read_u32("lights3d.color")?);
            }
            let params = read_3d_words(r, "lights3d.params", MAX_3D_LIGHTS * 4, uses_moving)?;
            Ok(Rc3DCommand::SetLights {
                types,
                colors,
                params,
            })
        }
        opcode3d::VECTOR_EXPRESSION => {
            let id = r.read_i32("vec_expr.id")?;
            let dimension = r.read_u8("vec_expr.dimension")?;
            if !(1..=4).contains(&dimension) {
                return Err(r.malformed(format!(
                    "VectorExpression dimension {dimension} is not in 1..=4"
                )));
            }
            let flags = r.read_u8("vec_expr.flags")?;
            let length = r.read_u16("vec_expr.length")? as usize;
            if length > MAX_3D_VECTOR_PROGRAM {
                return Err(r.malformed(format!(
                    "VectorExpression program length {length} exceeds {MAX_3D_VECTOR_PROGRAM}"
                )));
            }
            let mut program = Vec::with_capacity(length);
            for _ in 0..length {
                let w = r.read_float_word("vec_expr.word")?;
                scan_moving_word(w, uses_moving);
                program.push(w);
            }
            Ok(Rc3DCommand::VectorExpression {
                id,
                dimension,
                flags,
                program,
            })
        }
        opcode3d::MESH_EXPRESSION_3D => {
            let id = r.read_i32("mesh_expr.id")?;
            let surface_type = r.read_i32("mesh_expr.type")?;
            let flags = r.read_i32("mesh_expr.flags")?;
            let params = read_3d_words(r, "mesh_expr.params", MAX_3D_EXPRESSION, uses_moving)?;
            let position = read_3d_group(r, "mesh_expr.position", uses_moving)?;
            let normal = read_3d_group(r, "mesh_expr.normal", uses_moving)?;
            let uv = read_3d_group(r, "mesh_expr.uv", uses_moving)?;
            let needed = match surface_type {
                three_d::SURFACE_HEIGHT_FIELD => 8,
                three_d::SURFACE_SPHERE => 3,
                three_d::SURFACE_CYLINDER => 4,
                _ => 6,
            };
            if params.len() < needed {
                return Err(r.malformed(format!(
                    "MeshExpression3D surface type {surface_type} needs {needed} params, got {}",
                    params.len()
                )));
            }
            let positions = if (1..=3).contains(&surface_type) {
                1
            } else {
                3
            };
            if position.len() < positions {
                return Err(r.malformed(format!(
                    "MeshExpression3D surface type {surface_type} needs {positions} position expressions, got {}",
                    position.len()
                )));
            }
            Ok(Rc3DCommand::MeshExpression {
                id,
                surface_type,
                flags,
                params,
                position,
                normal,
                uv,
            })
        }
        opcode3d::SET_TEXTURE_3D => {
            let bitmap_id = r.read_i32("tex3d.bitmap_id")?;
            Ok(Rc3DCommand::SetTexture { bitmap_id })
        }
        opcode3d::MESH_PRIMITIVE_3D => {
            let id = r.read_i32("prim3d.id")?;
            let prim_type = r.read_i32("prim3d.type")?;
            let segments = r.read_float_word("prim3d.segments")?;
            scan_moving_word(segments, uses_moving);
            let flags = r.read_i32("prim3d.flags")?;
            let ch_count = r.read_count("prim3d.channels", MAX_3D_CHANNELS)?;
            let mut channels = Vec::with_capacity(ch_count);
            for _ in 0..ch_count {
                channels.push(read_3d_words(
                    r,
                    "prim3d.channel",
                    MAX_3D_VERT_FLOATS,
                    uses_moving,
                )?);
            }
            Ok(Rc3DCommand::MeshPrimitive {
                id,
                prim_type,
                segments,
                flags,
                channels,
            })
        }
        _ => unreachable!(),
    }
}

fn decode_header(r: &mut WireReader<'_>) -> Result<RcHeader, WireError> {
    let encoded_major = r.read_u32("header.major")?;
    let minor = r.read_i32("header.minor")?;
    let patch = r.read_i32("header.patch")?;

    if encoded_major < 0x10000 {
        let width = r.read_i32("header.width")?;
        let height = r.read_i32("header.height")?;
        let _caps = r.read_i64("header.capabilities")?;
        Ok(RcHeader {
            major: encoded_major as i32,
            minor,
            patch,
            width: width.max(1),
            height: height.max(1),
            density_at_generation: 1.0,
            density_behavior: density_behavior::LEGACY,
            modern: false,
        })
    } else {
        if (encoded_major & 0xffff_0000) != HEADER_MAGIC {
            return Err(r.malformed(format!(
                "invalid modern header magic: 0x{:08x}",
                encoded_major & 0xffff_0000
            )));
        }
        let major = (encoded_major & 0xffff) as i32;
        let prop_count = r.read_count("header.properties", 2_000)?;
        let mut width: Option<i32> = None;
        let mut height: Option<i32> = None;
        let mut density = 1.0f32;
        let mut density_behavior = density_behavior::LEGACY;

        for _ in 0..prop_count {
            let tag = r.read_u16("header.prop.tag")?;
            let item_len = r.read_u16("header.prop.len")? as usize;
            let ty = tag >> 10;
            let key = tag & 0x03ff;
            match ty {
                0 => {
                    if item_len != 4 {
                        return Err(r.malformed("invalid int header property length"));
                    }
                    let v = r.read_i32("header.prop.int")?;
                    match key {
                        header_key::DOC_WIDTH => width = Some(v),
                        header_key::DOC_HEIGHT => height = Some(v),
                        header_key::DENSITY_BEHAVIOR => density_behavior = v,
                        _ => {}
                    }
                }
                1 => {
                    if item_len != 4 {
                        return Err(r.malformed("invalid float header property length"));
                    }
                    let v = f32::from_bits(r.read_u32("header.prop.float")?);
                    if key == header_key::DENSITY_AT_GENERATION && v.is_finite() && v > 0.0 {
                        density = v;
                    }
                }
                2 => {
                    if item_len != 8 {
                        return Err(r.malformed("invalid long header property length"));
                    }
                    let _ = r.read_i64("header.prop.long")?;
                }
                3 => {
                    if item_len < 4 {
                        return Err(r.malformed("invalid string header property length"));
                    }
                    let _ = r.read_utf8("header.prop.str")?;
                }
                _ => return Err(r.malformed(format!("unknown header property type {ty}"))),
            }
        }

        Ok(RcHeader {
            major,
            minor,
            patch,
            width: width.unwrap_or(320).max(1),
            height: height.unwrap_or(240).max(1),
            density_at_generation: density,
            density_behavior,
            modern: true,
        })
    }
}

fn read_text_style_properties(r: &mut WireReader<'_>) -> Result<RawTextStyle, WireError> {
    let count = r.read_u16("text_style.count")? as usize;
    if count > 26 {
        return Err(r.malformed(format!("invalid text property count {count}")));
    }
    let mut style = RawTextStyle::default();
    for _ in 0..count {
        let id = r.read_u8("text_style.prop.id")?;
        match id {
            1 | 2 | 3 | 4 | 6 | 8 | 9 | 10 | 11 | 15 | 16 | 17 | 23 | 24 => {
                let v = r.read_i32("text_style.prop.int")?;
                style.ints.insert(id, v);
            }
            5 | 7 | 12 | 13 | 14 | 25 | 26 => {
                let v = r.read_float_word("text_style.prop.float")?;
                style.floats.insert(id, v);
            }
            18 | 19 | 22 => {
                let v = r.read_bool("text_style.prop.bool")?;
                style.bools.insert(id, v);
            }
            20 => {
                let n = r.read_u16("text_style.axis.count")? as usize;
                for _ in 0..n {
                    let _ = r.read_i32("text_style.axis.tag")?;
                }
            }
            21 => {
                let n = r.read_u16("text_style.axis_val.count")? as usize;
                for _ in 0..n {
                    let _ = r.read_float_word("text_style.axis.val")?;
                }
            }
            _ => return Err(r.malformed(format!("unknown CoreText property id {id}"))),
        }
    }
    Ok(style)
}

fn apply_paint_bundle(words: &[i32], paint: &mut RcPaint) -> Result<(), WireError> {
    let mut i = 0;
    while i < words.len() {
        let cmd = words[i] as u32;
        i += 1;
        let ty = cmd & 0xffff;
        let hi = cmd >> 16;

        if ty == paint_cmd::GRADIENT {
            if i >= words.len() {
                break;
            }
            let meta = words[i] as u32;
            let color_count = (meta & 0xff) as usize;
            let color_register = (meta >> 16) & 0xffff;
            if i + 1 + color_count >= words.len() {
                break;
            }
            let stop_count = words[i + 1 + color_count].max(0) as usize;
            let coord_count = match hi {
                0 => 4, // linear
                1 => 3, // radial
                _ => 2, // sweep
            };
            let has_tile = hi == 0 || hi == 1;
            let arg_count = 1 + color_count + 1 + stop_count + coord_count + usize::from(has_tile);
            if i + arg_count > words.len() {
                break;
            }
            let color_words = words[i + 1..i + 1 + color_count].to_vec();
            let stop_start = i + 2 + color_count;
            let stop_words = words[stop_start..stop_start + stop_count]
                .iter()
                .map(|&w| FloatWord(w as u32))
                .collect();
            let coord_start = stop_start + stop_count;
            let coord_words = words[coord_start..coord_start + coord_count]
                .iter()
                .map(|&w| FloatWord(w as u32))
                .collect();
            let tile_mode = if has_tile {
                words[coord_start + coord_count]
            } else {
                0
            };
            paint.gradient = Some(RcGradient {
                kind: hi,
                color_words,
                color_register,
                stop_words,
                coord_words,
                tile_mode,
            });
            i += arg_count;
            continue;
        }

        let arg_count = match ty {
            paint_cmd::TEXT_SIZE
            | paint_cmd::COLOR
            | paint_cmd::STROKE_WIDTH
            | paint_cmd::SHADER
            | paint_cmd::ALPHA
            | paint_cmd::COLOR_FILTER
            | paint_cmd::TYPEFACE
            | paint_cmd::COLOR_ID
            | paint_cmd::COLOR_FILTER_ID
            | paint_cmd::SHADER_MATRIX
            | paint_cmd::STROKE_MITER
            | paint_cmd::FALLBACK_TYPEFACE => 1,
            paint_cmd::TEXTURE => 3,
            paint_cmd::STROKE_CAP
            | paint_cmd::STYLE
            | paint_cmd::IMAGE_FILTER_QUALITY
            | paint_cmd::ANTI_ALIAS
            | paint_cmd::STROKE_JOIN
            | paint_cmd::FILTER_BITMAP
            | paint_cmd::BLEND_MODE
            | paint_cmd::CLEAR_COLOR_FILTER => 0,
            paint_cmd::FONT_AXIS => (hi as usize) * 2,
            paint_cmd::PATH_EFFECT => hi as usize,
            _ => break,
        };
        if i + arg_count > words.len() {
            break;
        }
        match ty {
            paint_cmd::TEXT_SIZE => paint.text_size = FloatWord(words[i] as u32),
            paint_cmd::COLOR => {
                paint.color_argb = words[i] as u32;
                paint.color_id = None;
                paint.gradient = None;
            }
            paint_cmd::COLOR_ID => {
                paint.color_id = Some(words[i]);
                paint.gradient = None;
            }
            paint_cmd::STROKE_WIDTH => paint.stroke_width = FloatWord(words[i] as u32),
            paint_cmd::STROKE_CAP => paint.stroke_cap = hi,
            paint_cmd::STROKE_JOIN => paint.stroke_join = hi,
            paint_cmd::STYLE => paint.style = hi,
            paint_cmd::ALPHA => paint.alpha = FloatWord(words[i] as u32),
            paint_cmd::TEXTURE => {
                paint.gradient = None;
            }
            _ => {}
        }
        i += arg_count;
    }
    Ok(())
}

fn find_top_node_mut(scopes: &mut [Scope]) -> Option<&mut RcNode> {
    scopes.iter_mut().rev().find_map(|s| match s {
        Scope::Node(n) => Some(n),
        _ => None,
    })
}

fn push_action(scopes: &mut [Scope], action: RcAction) {
    if let Some(Scope::ActionList { actions, .. }) = scopes.last_mut() {
        actions.push(action);
    }
}

fn push_draw(scopes: &mut [Scope], implicit_canvas: &mut Option<RcNode>, cmd: RcDrawCommand) {
    if let Some(node) = find_top_node_mut(scopes) {
        node.draw_commands.push(cmd);
    } else {
        let canvas = implicit_canvas.get_or_insert_with(|| RcNode::new(-1, RcNodeKind::Canvas));
        canvas.draw_commands.push(cmd);
    }
}

fn unpack_long_id(v: i64) -> i32 {
    let u = v as u64;
    if (0x1_0000_0000..=0x1_003f_ffff).contains(&u) {
        (u - 0x1_0000_0000) as i32
    } else {
        v as i32
    }
}
