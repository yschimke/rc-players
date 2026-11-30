//! Remote Compose (`.rc`) wire-format primitives, opcodes, and bounds-checked big-endian reader.

use thiserror::Error;

/// Magic high half OR'd into `major_version` for modern property-map headers (`Header.MAGIC_NUMBER`).
pub const HEADER_MAGIC: u32 = 0x048c_0000;

/// Maximum wire-level string payload size (4 KiB, matching AndroidX / Swift core limits).
pub const MAX_STRING_BYTES: usize = 64 * 1024;
/// Maximum operations decoded from one document stream.
pub const MAX_OPERATIONS: usize = 100_000;
/// Maximum collection entries in a single list or map operation.
pub const MAX_COLLECTION_ENTRIES: usize = 20_000;
/// Maximum blob size in bytes (16 MiB).
pub const MAX_BLOB_BYTES: usize = 16 * 1024 * 1024;

#[derive(Debug, Error)]
pub enum WireError {
    #[error("malformed .rc stream at byte {offset}: {reason}")]
    Malformed { offset: usize, reason: String },
    #[error("unsupported opcode {opcode} ({name}) at byte {offset}: {reason}")]
    Unsupported {
        opcode: u8,
        name: &'static str,
        offset: usize,
        reason: String,
    },
}

/// Bounds-checked big-endian reader over a Remote Compose binary stream.
#[derive(Debug, Clone)]
pub struct WireReader<'a> {
    bytes: &'a [u8],
    offset: usize,
}

impl<'a> WireReader<'a> {
    pub fn new(bytes: &'a [u8]) -> Self {
        Self { bytes, offset: 0 }
    }

    pub fn offset(&self) -> usize {
        self.offset
    }

    pub fn remaining(&self) -> usize {
        self.bytes.len().saturating_sub(self.offset)
    }

    pub fn is_at_end(&self) -> bool {
        self.offset >= self.bytes.len()
    }

    pub fn malformed(&self, reason: impl Into<String>) -> WireError {
        WireError::Malformed {
            offset: self.offset,
            reason: reason.into(),
        }
    }

    pub fn read_u8(&mut self, field: &str) -> Result<u8, WireError> {
        if self.remaining() < 1 {
            return Err(self.malformed(format!("unexpected EOF reading {field}")));
        }
        let v = self.bytes[self.offset];
        self.offset += 1;
        Ok(v)
    }

    pub fn read_bool(&mut self, field: &str) -> Result<bool, WireError> {
        Ok(self.read_u8(field)? != 0)
    }

    pub fn read_u16(&mut self, field: &str) -> Result<u16, WireError> {
        if self.remaining() < 2 {
            return Err(self.malformed(format!("unexpected EOF reading {field}")));
        }
        let v = u16::from_be_bytes([self.bytes[self.offset], self.bytes[self.offset + 1]]);
        self.offset += 2;
        Ok(v)
    }

    pub fn read_i16(&mut self, field: &str) -> Result<i16, WireError> {
        Ok(self.read_u16(field)? as i16)
    }

    pub fn read_u32(&mut self, field: &str) -> Result<u32, WireError> {
        if self.remaining() < 4 {
            return Err(self.malformed(format!("unexpected EOF reading {field}")));
        }
        let v = u32::from_be_bytes([
            self.bytes[self.offset],
            self.bytes[self.offset + 1],
            self.bytes[self.offset + 2],
            self.bytes[self.offset + 3],
        ]);
        self.offset += 4;
        Ok(v)
    }

    pub fn read_i32(&mut self, field: &str) -> Result<i32, WireError> {
        Ok(self.read_u32(field)? as i32)
    }

    pub fn read_i64(&mut self, field: &str) -> Result<i64, WireError> {
        if self.remaining() < 8 {
            return Err(self.malformed(format!("unexpected EOF reading {field}")));
        }
        let hi = self.read_u32(field)? as u64;
        let lo = self.read_u32(field)? as u64;
        Ok(((hi << 32) | lo) as i64)
    }

    pub fn read_float_word(&mut self, field: &str) -> Result<FloatWord, WireError> {
        Ok(FloatWord(self.read_u32(field)?))
    }

    pub fn read_count(&mut self, field: &str, max: usize) -> Result<usize, WireError> {
        let v = self.read_i32(field)?;
        if v < 0 || (v as usize) > max {
            return Err(self.malformed(format!("{field} {v} outside 0..={max}")));
        }
        Ok(v as usize)
    }

    pub fn read_raw_bytes(&mut self, field: &str, len: usize) -> Result<&'a [u8], WireError> {
        if self.remaining() < len {
            return Err(self.malformed(format!(
                "unexpected EOF reading {field} (need {len}, have {})",
                self.remaining()
            )));
        }
        let slice = &self.bytes[self.offset..self.offset + len];
        self.offset += len;
        Ok(slice)
    }

    pub fn read_byte_array(&mut self, field: &str, max: usize) -> Result<Vec<u8>, WireError> {
        let len = self.read_count(field, max)?;
        Ok(self.read_raw_bytes(field, len)?.to_vec())
    }

    pub fn read_utf8(&mut self, field: &str) -> Result<String, WireError> {
        let len = self.read_count(field, MAX_STRING_BYTES)?;
        let raw = self.read_raw_bytes(field, len)?;
        String::from_utf8(raw.to_vec())
            .map_err(|_| self.malformed(format!("{field} is not valid UTF-8")))
    }

    pub fn skip_raw_bytes(&mut self, field: &str, len: usize) -> Result<(), WireError> {
        let _ = self.read_raw_bytes(field, len)?;
        Ok(())
    }
}

/// A 32-bit IEEE-754 float word that may carry either a literal `f32` or a NaN-boxed variable ID
/// / operator token (`0x7f80_0000` exponent with non-zero mantissa).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct FloatWord(pub u32);

impl FloatWord {
    pub const PAYLOAD_MASK: u32 = 0x007f_ffff;
    pub const REFERENCE_MASK: u32 = 0x003f_ffff;
    pub const OPERATOR_OFFSET: u32 = 0x0031_0000;
    pub const ARRAY_REGION_MASK: u32 = 0x0070_0000;
    pub const ARRAY_REGION: u32 = 0x0020_0000;

    pub fn literal(value: f32) -> Self {
        Self(value.to_bits())
    }

    pub fn is_nan_encoded(self) -> bool {
        (self.0 & 0x7f80_0000) == 0x7f80_0000 && (self.0 & Self::PAYLOAD_MASK) != 0
    }

    /// Returns the float-expression operator index (1..=79) if this word is an RPN operator token.
    pub fn float_operator(self) -> Option<u32> {
        if !self.is_nan_encoded() {
            return None;
        }
        let payload = self.0 & Self::PAYLOAD_MASK;
        if payload > Self::OPERATOR_OFFSET && payload <= Self::OPERATOR_OFFSET + float_op::LAST {
            Some(payload - Self::OPERATOR_OFFSET)
        } else {
            None
        }
    }

    /// Returns the 3D vector-expression operator index (100..=107) if this word is a vector opcode.
    pub fn vector_operator(self) -> Option<u32> {
        if !self.is_nan_encoded() {
            return None;
        }
        let payload = self.0 & Self::PAYLOAD_MASK;
        if (Self::OPERATOR_OFFSET + three_d::OP_VBUILD2..=Self::OPERATOR_OFFSET + three_d::OP_VNORM)
            .contains(&payload)
        {
            Some(payload - Self::OPERATOR_OFFSET)
        } else {
            None
        }
    }

    /// Returns whether this word is either a scalar float RPN operator or a vector RPN operator.
    pub fn is_any_operator(self) -> bool {
        self.float_operator().is_some() || self.vector_operator().is_some()
    }

    /// Creates the NaN-boxed word for a scalar or vector RPN operator index (`1..=107`).
    pub fn operator_word(op_index: u32) -> Self {
        Self(0xff80_0000 | (Self::OPERATOR_OFFSET + op_index))
    }

    /// Creates a NaN-boxed variable reference word for `id`.
    pub fn reference(id: i32) -> Self {
        Self(0x7fc0_0000 | ((id as u32) & Self::REFERENCE_MASK))
    }

    /// Returns the referenced variable ID if this word is a NaN-boxed reference (and not an operator).
    pub fn reference_id(self) -> Option<i32> {
        if !self.is_nan_encoded() || self.is_any_operator() {
            return None;
        }
        Some((self.0 & Self::REFERENCE_MASK) as i32)
    }

    /// Returns whether this word references a float array ID (`TYPE_ARRAY`).
    pub fn is_array_reference(self) -> bool {
        if let Some(id) = self.reference_id() {
            ((id as u32) & Self::ARRAY_REGION_MASK) == Self::ARRAY_REGION
        } else {
            false
        }
    }

    pub fn as_literal_f32(self) -> Option<f32> {
        if self.is_nan_encoded() {
            None
        } else {
            Some(f32::from_bits(self.0))
        }
    }
}

/// Wire opcodes from AndroidX `Operations` / `rc-player-protocol`.
pub mod opcode {
    pub const HEADER: u8 = 0;
    pub const COMPONENT_START: u8 = 2;
    pub const ANIMATION_SPEC: u8 = 14;
    pub const MODIFIER_WIDTH: u8 = 16;
    pub const CLIP_PATH: u8 = 38;
    pub const CLIP_RECT: u8 = 39;
    pub const PAINT_VALUES: u8 = 40;
    pub const BINARY_DATA: u8 = 41;
    pub const DRAW_RECT: u8 = 42;
    pub const DRAW_TEXT_RUN: u8 = 43;
    pub const DRAW_BITMAP: u8 = 44;
    pub const DATA_SHADER: u8 = 45;
    pub const DRAW_CIRCLE: u8 = 46;
    pub const DRAW_LINE: u8 = 47;
    pub const DRAW_BITMAP_FONT_TEXT: u8 = 48;
    pub const DRAW_BITMAP_FONT_TEXT_ON_PATH: u8 = 49;
    pub const DRAW_ROUND_RECT: u8 = 51;
    pub const DRAW_SECTOR: u8 = 52;
    pub const DRAW_TEXT_ON_PATH: u8 = 53;
    pub const MODIFIER_ROUNDED_CLIP_RECT: u8 = 54;
    pub const MODIFIER_BACKGROUND: u8 = 55;
    pub const DRAW_OVAL: u8 = 56;
    pub const DRAW_TEXT_ON_CIRCLE: u8 = 57;
    pub const MODIFIER_PADDING: u8 = 58;
    pub const MODIFIER_CLICK: u8 = 59;
    pub const LAYOUT_TEXT_INPUT: u8 = 60;
    pub const THEME: u8 = 63;
    pub const CLICK_AREA: u8 = 64;
    pub const ROOT_CONTENT_BEHAVIOR: u8 = 65;
    pub const DRAW_BITMAP_INT: u8 = 66;
    pub const MODIFIER_HEIGHT: u8 = 67;
    pub const DATA_FLOAT: u8 = 80;
    pub const ANIMATED_FLOAT: u8 = 81;
    pub const MODIFIER_MULTI_CLICK: u8 = 83;
    pub const LAYOUT_CUSTOM: u8 = 93;
    pub const MODIFIER_EVENT_HANDLER: u8 = 100;
    pub const DATA_BITMAP: u8 = 101;
    pub const DATA_TEXT: u8 = 102;
    pub const ROOT_CONTENT_DESCRIPTION: u8 = 103;
    pub const MODIFIER_BORDER: u8 = 107;
    pub const MODIFIER_CLIP_RECT: u8 = 108;
    pub const MODIFIER_CLIP_PATH: u8 = 109;
    pub const LAYOUT_RC_DOC: u8 = 121;
    pub const MAP_RC_DOC_VARIABLES: u8 = 122;
    pub const DATA_PATH: u8 = 123;
    pub const DRAW_PATH: u8 = 124;
    pub const DRAW_TWEEN_PATH: u8 = 125;
    pub const MATRIX_SCALE: u8 = 126;
    pub const MATRIX_TRANSLATE: u8 = 127;
    pub const MATRIX_SKEW: u8 = 128;
    pub const MATRIX_ROTATE: u8 = 129;
    pub const MATRIX_SAVE: u8 = 130;
    pub const MATRIX_RESTORE: u8 = 131;
    pub const DRAW_TEXT_ANCHOR: u8 = 133;
    pub const COLOR_EXPRESSIONS: u8 = 134;
    pub const TEXT_FROM_FLOAT: u8 = 135;
    pub const TEXT_MERGE: u8 = 136;
    pub const NAMED_VARIABLE: u8 = 137;
    pub const COLOR_CONSTANT: u8 = 138;
    pub const DRAW_CONTENT: u8 = 139;
    pub const DATA_INT: u8 = 140;
    pub const PLAY_SOUND: u8 = 141;
    pub const REFERENCED_OPERATIONS: u8 = 142;
    pub const DATA_BOOLEAN: u8 = 143;
    pub const INTEGER_EXPRESSION: u8 = 144;
    pub const ID_MAP: u8 = 145;
    pub const ID_LIST: u8 = 146;
    pub const FLOAT_LIST: u8 = 147;
    pub const DATA_LONG: u8 = 148;
    pub const DRAW_BITMAP_SCALED: u8 = 149;
    pub const COMPONENT_VALUE: u8 = 150;
    pub const TEXT_LOOKUP: u8 = 151;
    pub const DRAW_ARC: u8 = 152;
    pub const TEXT_LOOKUP_INT: u8 = 153;
    pub const DATA_MAP_LOOKUP: u8 = 154;
    pub const TEXT_MEASURE: u8 = 155;
    pub const TEXT_LENGTH: u8 = 156;
    pub const TOUCH_EXPRESSION: u8 = 157;
    pub const PATH_TWEEN: u8 = 158;
    pub const PATH_CREATE: u8 = 159;
    pub const PATH_ADD: u8 = 160;
    pub const IMPULSE_START: u8 = 164;
    pub const IMPULSE_PROCESS: u8 = 165;
    pub const FUNCTION_CALL: u8 = 166;
    pub const FUNCTION_DEFINE: u8 = 168;
    pub const ATTRIBUTE_TEXT: u8 = 170;
    pub const ATTRIBUTE_IMAGE: u8 = 171;
    pub const ATTRIBUTE_TIME: u8 = 172;
    pub const CANVAS_OPERATIONS: u8 = 173;
    pub const MODIFIER_DRAW_CONTENT: u8 = 174;
    pub const PATH_COMBINE: u8 = 175;
    pub const LAYOUT_FIT_BOX: u8 = 176;
    pub const HAPTIC_FEEDBACK: u8 = 177;
    pub const CONDITIONAL_OPERATIONS: u8 = 178;
    pub const DEBUG_MESSAGE: u8 = 179;
    pub const ATTRIBUTE_COLOR: u8 = 180;
    pub const MATRIX_FROM_PATH: u8 = 181;
    pub const TEXT_SUBTEXT: u8 = 182;
    pub const REM: u8 = 185;
    pub const MATRIX_CONSTANT: u8 = 186;
    pub const MATRIX_EXPRESSION: u8 = 187;
    pub const MATRIX_VECTOR_MATH: u8 = 188;
    pub const DATA_FONT: u8 = 189;
    pub const DRAW_TO_BITMAP: u8 = 190;
    pub const WAKE_IN: u8 = 191;
    pub const ID_LOOKUP: u8 = 192;
    pub const PATH_EXPRESSION: u8 = 193;
    pub const COLOR_THEME: u8 = 196;
    pub const DYNAMIC_FLOAT_LIST: u8 = 197;
    pub const UPDATE_DYNAMIC_FLOAT_LIST: u8 = 198;
    pub const TEXT_TRANSFORM: u8 = 199;
    pub const LAYOUT_ROOT: u8 = 200;
    pub const LAYOUT_CONTENT: u8 = 201;
    pub const LAYOUT_BOX: u8 = 202;
    pub const LAYOUT_ROW: u8 = 203;
    pub const LAYOUT_COLUMN: u8 = 204;
    pub const LAYOUT_CANVAS: u8 = 205;
    pub const LAYOUT_CANVAS_CONTENT: u8 = 207;
    pub const LAYOUT_TEXT: u8 = 208;
    pub const HOST_ACTION: u8 = 209;
    pub const HOST_NAMED_ACTION: u8 = 210;
    pub const MODIFIER_VISIBILITY: u8 = 211;
    pub const VALUE_INTEGER_CHANGE_ACTION: u8 = 212;
    pub const VALUE_STRING_CHANGE_ACTION: u8 = 213;
    pub const CONTAINER_END: u8 = 214;
    pub const LOOP_START: u8 = 215;
    pub const HOST_METADATA_ACTION: u8 = 216;
    pub const LAYOUT_STATE: u8 = 217;
    pub const VALUE_INTEGER_EXPRESSION_CHANGE_ACTION: u8 = 218;
    pub const MODIFIER_TOUCH_DOWN: u8 = 219;
    pub const MODIFIER_TOUCH_UP: u8 = 220;
    pub const MODIFIER_OFFSET: u8 = 221;
    pub const VALUE_FLOAT_CHANGE_ACTION: u8 = 222;
    pub const MODIFIER_ZINDEX: u8 = 223;
    pub const MODIFIER_GRAPHICS_LAYER: u8 = 224;
    pub const MODIFIER_TOUCH_CANCEL: u8 = 225;
    pub const MODIFIER_SCROLL: u8 = 226;
    pub const VALUE_FLOAT_EXPRESSION_CHANGE_ACTION: u8 = 227;
    pub const MODIFIER_MARQUEE: u8 = 228;
    pub const MODIFIER_RIPPLE: u8 = 229;
    pub const LAYOUT_COLLAPSIBLE_ROW: u8 = 230;
    pub const MODIFIER_WIDTH_IN: u8 = 231;
    pub const MODIFIER_HEIGHT_IN: u8 = 232;
    pub const LAYOUT_COLLAPSIBLE_COLUMN: u8 = 233;
    pub const LAYOUT_IMAGE: u8 = 234;
    pub const MODIFIER_COLLAPSIBLE_PRIORITY: u8 = 235;
    pub const RUN_ACTION: u8 = 236;
    pub const MODIFIER_ALIGN_BY: u8 = 237;
    pub const LAYOUT_COMPUTE: u8 = 238;
    pub const CORE_TEXT: u8 = 239;
    pub const LAYOUT_FLOW: u8 = 240;
    pub const SKIP: u8 = 241;
    pub const TEXT_STYLE: u8 = 242;
    pub const MODIFIER_DIMENSION_CONSTRAINTS: u8 = 243;
    pub const MACRO_FOR_EACH: u8 = 244;
    pub const INCLUDE_REFERENCED_OPERATIONS: u8 = 245;
    pub const MACRO_DEFINE: u8 = 246;
    pub const MACRO_CALL: u8 = 247;
    pub const MACRO_ARGUMENT: u8 = 248;
    pub const MACRO_BLOCK: u8 = 249;
    pub const ACCESSIBILITY_SEMANTICS: u8 = 250;

    pub fn name(op: u8) -> &'static str {
        match op {
            HEADER => "Header",
            COMPONENT_START => "ComponentStart",
            ANIMATION_SPEC => "AnimationSpec",
            MODIFIER_WIDTH => "WidthModifier",
            CLIP_PATH => "ClipPath",
            CLIP_RECT => "ClipRect",
            PAINT_VALUES => "PaintData",
            BINARY_DATA => "BinaryData",
            DRAW_RECT => "DrawRect",
            DRAW_TEXT_RUN => "DrawText",
            DRAW_BITMAP => "DrawBitmap",
            DATA_SHADER => "ShaderData",
            DRAW_CIRCLE => "DrawCircle",
            DRAW_LINE => "DrawLine",
            DRAW_ROUND_RECT => "DrawRoundRect",
            DRAW_SECTOR => "DrawSector",
            DRAW_TEXT_ON_PATH => "DrawTextOnPath",
            MODIFIER_ROUNDED_CLIP_RECT => "RoundedClipRectModifier",
            MODIFIER_BACKGROUND => "BackgroundModifier",
            DRAW_OVAL => "DrawOval",
            DRAW_TEXT_ON_CIRCLE => "DrawTextOnCircle",
            MODIFIER_PADDING => "PaddingModifier",
            MODIFIER_CLICK => "ClickModifier",
            LAYOUT_TEXT_INPUT => "TextInputLayout",
            THEME => "Theme",
            CLICK_AREA => "ClickArea",
            ROOT_CONTENT_BEHAVIOR => "RootContentBehavior",
            DRAW_BITMAP_INT => "DrawBitmapInt",
            MODIFIER_HEIGHT => "HeightModifier",
            DATA_FLOAT => "FloatConstant",
            ANIMATED_FLOAT => "FloatExpression",
            MODIFIER_MULTI_CLICK => "MultiClickModifier",
            LAYOUT_CUSTOM => "CustomLayout",
            MODIFIER_EVENT_HANDLER => "EventHandlerModifier",
            DATA_BITMAP => "BitmapData",
            DATA_TEXT => "TextData",
            ROOT_CONTENT_DESCRIPTION => "RootContentDescription",
            MODIFIER_BORDER => "BorderModifier",
            MODIFIER_CLIP_RECT => "ClipRectModifier",
            MODIFIER_CLIP_PATH => "ClipPathModifier",
            super::opcode3d::DEFINE_MESH_3D => "DefineMesh3D",
            super::opcode3d::SET_CAMERA_3D => "SetCamera3D",
            super::opcode3d::MATRIX_3D_OP => "Matrix3DOp",
            super::opcode3d::DRAW_MESH_3D => "DrawMesh3D",
            super::opcode3d::PAINT_3D_STATE => "Paint3DState",
            super::opcode3d::SET_LIGHTS_3D => "SetLights3D",
            super::opcode3d::VECTOR_EXPRESSION => "VectorExpression",
            super::opcode3d::MESH_EXPRESSION_3D => "MeshExpression3D",
            super::opcode3d::SET_TEXTURE_3D => "SetTexture3D",
            super::opcode3d::MESH_PRIMITIVE_3D => "MeshPrimitive3D",
            DATA_PATH => "PathData",
            DRAW_PATH => "DrawPath",
            DRAW_TWEEN_PATH => "DrawTweenPath",
            MATRIX_SCALE => "MatrixScale",
            MATRIX_TRANSLATE => "MatrixTranslate",
            MATRIX_SKEW => "MatrixSkew",
            MATRIX_ROTATE => "MatrixRotate",
            MATRIX_SAVE => "MatrixSave",
            MATRIX_RESTORE => "MatrixRestore",
            DRAW_TEXT_ANCHOR => "DrawTextAnchored",
            COLOR_EXPRESSIONS => "ColorExpression",
            TEXT_FROM_FLOAT => "TextFromFloat",
            TEXT_MERGE => "TextMerge",
            NAMED_VARIABLE => "NamedVariable",
            COLOR_CONSTANT => "ColorConstant",
            DRAW_CONTENT => "DrawContent",
            DATA_INT => "IntegerConstant",
            REFERENCED_OPERATIONS => "ReferencedOperations",
            DATA_BOOLEAN => "BooleanConstant",
            INTEGER_EXPRESSION => "IntegerExpression",
            ID_MAP => "DataMapIds",
            ID_LIST => "DataListIds",
            FLOAT_LIST => "DataListFloat",
            DATA_LONG => "LongConstant",
            DRAW_BITMAP_SCALED => "DrawBitmapScaled",
            COMPONENT_VALUE => "ComponentValue",
            TEXT_LOOKUP => "TextLookup",
            DRAW_ARC => "DrawArc",
            TEXT_LOOKUP_INT => "TextLookupInt",
            DATA_MAP_LOOKUP => "DataMapLookup",
            TEXT_MEASURE => "TextMeasure",
            TEXT_LENGTH => "TextLength",
            TOUCH_EXPRESSION => "TouchExpression",
            PATH_TWEEN => "PathTween",
            PATH_CREATE => "PathCreate",
            PATH_ADD => "PathAppend",
            IMPULSE_START => "ImpulseStart",
            IMPULSE_PROCESS => "ImpulseProcess",
            FUNCTION_CALL => "FunctionCall",
            FUNCTION_DEFINE => "FunctionDefine",
            ATTRIBUTE_TEXT => "TextAttribute",
            ATTRIBUTE_IMAGE => "ImageAttribute",
            ATTRIBUTE_TIME => "TimeAttribute",
            CANVAS_OPERATIONS => "CanvasOperations",
            MODIFIER_DRAW_CONTENT => "ModifierDrawContent",
            PATH_COMBINE => "PathCombine",
            LAYOUT_FIT_BOX => "FitBoxLayout",
            HAPTIC_FEEDBACK => "HapticFeedback",
            CONDITIONAL_OPERATIONS => "ConditionalOperations",
            DEBUG_MESSAGE => "DebugMessage",
            ATTRIBUTE_COLOR => "ColorAttribute",
            MATRIX_FROM_PATH => "MatrixFromPath",
            TEXT_SUBTEXT => "TextSubtext",
            REM => "Rem",
            MATRIX_CONSTANT => "MatrixConstant",
            MATRIX_EXPRESSION => "MatrixExpression",
            MATRIX_VECTOR_MATH => "MatrixVectorMath",
            DATA_FONT => "FontData",
            DRAW_TO_BITMAP => "DrawToBitmap",
            WAKE_IN => "WakeIn",
            ID_LOOKUP => "IdLookup",
            PATH_EXPRESSION => "PathExpression",
            COLOR_THEME => "ColorTheme",
            DYNAMIC_FLOAT_LIST => "DynamicFloatList",
            UPDATE_DYNAMIC_FLOAT_LIST => "UpdateDynamicFloatList",
            TEXT_TRANSFORM => "TextTransform",
            LAYOUT_ROOT => "RootLayout",
            LAYOUT_CONTENT => "LayoutContent",
            LAYOUT_BOX => "BoxLayout",
            LAYOUT_ROW => "RowLayout",
            LAYOUT_COLUMN => "ColumnLayout",
            LAYOUT_CANVAS => "CanvasLayout",
            LAYOUT_CANVAS_CONTENT => "CanvasContent",
            LAYOUT_TEXT => "TextLayout",
            HOST_ACTION => "HostAction",
            HOST_NAMED_ACTION => "HostNamedAction",
            MODIFIER_VISIBILITY => "VisibilityModifier",
            VALUE_INTEGER_CHANGE_ACTION => "ValueIntegerChangeAction",
            VALUE_STRING_CHANGE_ACTION => "ValueStringChangeAction",
            CONTAINER_END => "ContainerEnd",
            LOOP_START => "Loop",
            HOST_METADATA_ACTION => "HostMetadataAction",
            LAYOUT_STATE => "StateLayout",
            VALUE_INTEGER_EXPRESSION_CHANGE_ACTION => "ValueIntegerExpressionChangeAction",
            MODIFIER_TOUCH_DOWN => "TouchDownModifier",
            MODIFIER_TOUCH_UP => "TouchUpModifier",
            MODIFIER_OFFSET => "OffsetModifier",
            VALUE_FLOAT_CHANGE_ACTION => "ValueFloatChangeAction",
            MODIFIER_ZINDEX => "ZIndexModifier",
            MODIFIER_GRAPHICS_LAYER => "GraphicsLayerModifier",
            MODIFIER_TOUCH_CANCEL => "TouchCancelModifier",
            MODIFIER_SCROLL => "ScrollModifier",
            VALUE_FLOAT_EXPRESSION_CHANGE_ACTION => "ValueFloatExpressionChangeAction",
            MODIFIER_MARQUEE => "MarqueeModifier",
            MODIFIER_RIPPLE => "RippleModifier",
            LAYOUT_COLLAPSIBLE_ROW => "CollapsibleRowLayout",
            MODIFIER_WIDTH_IN => "WidthInModifier",
            MODIFIER_HEIGHT_IN => "HeightInModifier",
            LAYOUT_COLLAPSIBLE_COLUMN => "CollapsibleColumnLayout",
            LAYOUT_IMAGE => "ImageLayout",
            MODIFIER_COLLAPSIBLE_PRIORITY => "CollapsiblePriorityModifier",
            RUN_ACTION => "RunAction",
            MODIFIER_ALIGN_BY => "AlignByModifier",
            LAYOUT_COMPUTE => "LayoutCompute",
            CORE_TEXT => "CoreText",
            LAYOUT_FLOW => "FlowLayout",
            SKIP => "Skip",
            TEXT_STYLE => "TextStyle",
            MODIFIER_DIMENSION_CONSTRAINTS => "DimensionConstraintsModifier",
            MACRO_FOR_EACH => "MacroForEach",
            INCLUDE_REFERENCED_OPERATIONS => "IncludeReferencedOperations",
            MACRO_DEFINE => "MacroDefine",
            MACRO_CALL => "MacroCall",
            MACRO_ARGUMENT => "MacroArgument",
            MACRO_BLOCK => "MacroBlock",
            ACCESSIBILITY_SEMANTICS => "CoreSemantics",
            _ => "Unknown",
        }
    }
}

/// System variable IDs reserved by AndroidX `RemoteContext`.
pub mod system_var {
    pub const CONTINUOUS_SEC: i32 = 1;
    pub const TIME_IN_SEC: i32 = 2;
    pub const TIME_IN_MIN: i32 = 3;
    pub const TIME_IN_HR: i32 = 4;
    pub const WINDOW_WIDTH: i32 = 5;
    pub const WINDOW_HEIGHT: i32 = 6;
    pub const CALENDAR_MONTH: i32 = 9;
    pub const OFFSET_TO_UTC: i32 = 10;
    pub const WEEK_DAY: i32 = 11;
    pub const DAY_OF_MONTH: i32 = 12;
    pub const DENSITY: i32 = 27;
    pub const ANIMATION_TIME: i32 = 30;
    pub const ANIMATION_DELTA_TIME: i32 = 31;
    pub const EPOCH_SECOND: i32 = 32;
    pub const FONT_SIZE: i32 = 33;
    pub const DAY_OF_YEAR: i32 = 34;
    pub const YEAR: i32 = 35;

    pub fn is_moving(id: i32) -> bool {
        matches!(
            id,
            CONTINUOUS_SEC
                | TIME_IN_SEC
                | TIME_IN_MIN
                | TIME_IN_HR
                | ANIMATION_TIME
                | ANIMATION_DELTA_TIME
                | EPOCH_SECOND
        )
    }
}

pub mod header_key {
    pub const DOC_WIDTH: u16 = 5;
    pub const DOC_HEIGHT: u16 = 6;
    pub const DENSITY_AT_GENERATION: u16 = 7;
    pub const DESIRED_FPS: u16 = 8;
    pub const PROFILES: u16 = 14;
    pub const DENSITY_BEHAVIOR: u16 = 27;
}

pub mod density_behavior {
    pub const LEGACY: i32 = 0;
    pub const PIXELS: i32 = 1;
    pub const DP: i32 = 2;
}

pub mod dim_type {
    pub const EXACT: i32 = 0;
    pub const FILL: i32 = 1;
    pub const WRAP: i32 = 2;
    pub const WEIGHT: i32 = 3;
    pub const INTRINSIC_MIN: i32 = 4;
    pub const INTRINSIC_MAX: i32 = 5;
    pub const EXACT_DP: i32 = 6;
    pub const FILL_PARENT_MAX_WIDTH: i32 = 7;
    pub const FILL_PARENT_MAX_HEIGHT: i32 = 8;
}

pub mod positioning {
    pub const START: i32 = 1;
    pub const CENTER: i32 = 2;
    pub const END: i32 = 3;
    pub const TOP: i32 = 4;
    pub const BOTTOM: i32 = 5;
    pub const SPACE_BETWEEN: i32 = 6;
    pub const SPACE_EVENLY: i32 = 7;
    pub const SPACE_AROUND: i32 = 8;
}

pub mod visibility {
    pub const GONE: i32 = 0;
    pub const VISIBLE: i32 = 1;
    pub const INVISIBLE: i32 = 2;
}

pub mod text_prop {
    pub const COMPONENT_ID: u8 = 1;
    pub const ANIMATION_ID: u8 = 2;
    pub const COLOR: u8 = 3;
    pub const COLOR_ID: u8 = 4;
    pub const FONT_SIZE: u8 = 5;
    pub const FONT_STYLE: u8 = 6;
    pub const FONT_WEIGHT: u8 = 7;
    pub const FONT_FAMILY: u8 = 8;
    pub const TEXT_ALIGN: u8 = 9;
    pub const OVERFLOW: u8 = 10;
    pub const MAX_LINES: u8 = 11;
    pub const LETTER_SPACING: u8 = 12;
    pub const LINE_HEIGHT_ADD: u8 = 13;
    pub const LINE_HEIGHT_MULTIPLIER: u8 = 14;
    pub const BREAK_STRATEGY: u8 = 15;
    pub const HYPHENATION_FREQUENCY: u8 = 16;
    pub const JUSTIFICATION_MODE: u8 = 17;
    pub const UNDERLINE: u8 = 18;
    pub const STRIKETHROUGH: u8 = 19;
    pub const FONT_AXIS: u8 = 20;
    pub const FONT_AXIS_VALUES: u8 = 21;
    pub const AUTOSIZE: u8 = 22;
    pub const FLAGS: u8 = 23;
    pub const TEXT_STYLE_ID: u8 = 24;
    pub const MIN_FONT_SIZE: u8 = 25;
    pub const MAX_FONT_SIZE: u8 = 26;
}

pub mod paint_cmd {
    pub const TEXT_SIZE: u32 = 1;
    pub const COLOR: u32 = 4;
    pub const STROKE_WIDTH: u32 = 5;
    pub const STROKE_MITER: u32 = 6;
    pub const STROKE_CAP: u32 = 7;
    pub const STYLE: u32 = 8;
    pub const SHADER: u32 = 9;
    pub const IMAGE_FILTER_QUALITY: u32 = 10;
    pub const GRADIENT: u32 = 11;
    pub const ALPHA: u32 = 12;
    pub const COLOR_FILTER: u32 = 13;
    pub const ANTI_ALIAS: u32 = 14;
    pub const STROKE_JOIN: u32 = 15;
    pub const TYPEFACE: u32 = 16;
    pub const FILTER_BITMAP: u32 = 17;
    pub const BLEND_MODE: u32 = 18;
    pub const COLOR_ID: u32 = 19;
    pub const COLOR_FILTER_ID: u32 = 20;
    pub const CLEAR_COLOR_FILTER: u32 = 21;
    pub const SHADER_MATRIX: u32 = 22;
    pub const FONT_AXIS: u32 = 23;
    pub const TEXTURE: u32 = 24;
    pub const PATH_EFFECT: u32 = 25;
    pub const FALLBACK_TYPEFACE: u32 = 26;
}

pub mod path_cmd {
    pub const MOVE: i32 = 10;
    pub const LINE: i32 = 11;
    pub const QUADRATIC: i32 = 12;
    pub const CONIC: i32 = 13;
    pub const CUBIC: i32 = 14;
    pub const CLOSE: i32 = 15;
    pub const DONE: i32 = 16;
}

pub mod float_op {
    pub const ADD: u32 = 1;
    pub const SUB: u32 = 2;
    pub const MUL: u32 = 3;
    pub const DIV: u32 = 4;
    pub const MOD: u32 = 5;
    pub const MIN: u32 = 6;
    pub const MAX: u32 = 7;
    pub const POW: u32 = 8;
    pub const SQRT: u32 = 9;
    pub const ABS: u32 = 10;
    pub const SIGN: u32 = 11;
    pub const COPY_SIGN: u32 = 12;
    pub const EXP: u32 = 13;
    pub const FLOOR: u32 = 14;
    pub const LOG: u32 = 15;
    pub const LN: u32 = 16;
    pub const ROUND: u32 = 17;
    pub const SIN: u32 = 18;
    pub const COS: u32 = 19;
    pub const TAN: u32 = 20;
    pub const ASIN: u32 = 21;
    pub const ACOS: u32 = 22;
    pub const ATAN: u32 = 23;
    pub const ATAN2: u32 = 24;
    pub const MAD: u32 = 25;
    pub const IF_ELSE: u32 = 26;
    pub const CLAMP: u32 = 27;
    pub const CBRT: u32 = 28;
    pub const DEG: u32 = 29;
    pub const RAD: u32 = 30;
    pub const CEIL: u32 = 31;
    pub const ARRAY_DEREF: u32 = 32;
    pub const ARRAY_MAX: u32 = 33;
    pub const ARRAY_MIN: u32 = 34;
    pub const ARRAY_SUM: u32 = 35;
    pub const ARRAY_AVG: u32 = 36;
    pub const ARRAY_LEN: u32 = 37;
    pub const SQUARE_SUM: u32 = 43;
    pub const STEP: u32 = 44;
    pub const SQUARE: u32 = 45;
    pub const DUP: u32 = 46;
    pub const HYPOT: u32 = 47;
    pub const SWAP: u32 = 48;
    pub const LERP: u32 = 49;
    pub const SMOOTH_STEP: u32 = 50;
    pub const LOG2: u32 = 51;
    pub const INV: u32 = 52;
    pub const FRACT: u32 = 53;
    pub const PING_PONG: u32 = 54;
    pub const NOP: u32 = 55;
    pub const STORE_R0: u32 = 56;
    pub const STORE_R1: u32 = 57;
    pub const STORE_R2: u32 = 58;
    pub const STORE_R3: u32 = 59;
    pub const LOAD_R0: u32 = 60;
    pub const LOAD_R1: u32 = 61;
    pub const LOAD_R2: u32 = 62;
    pub const LOAD_R3: u32 = 63;
    pub const VAR1: u32 = 70;
    pub const VAR2: u32 = 71;
    pub const VAR3: u32 = 72;
    pub const CHANGE_SIGN: u32 = 73;
    pub const CUBIC: u32 = 74;
    pub const LAST: u32 = 79;
}

pub mod int_op {
    pub const OFFSET: i32 = 65_536;
    pub const ADD: i32 = 1;
    pub const SUB: i32 = 2;
    pub const MUL: i32 = 3;
    pub const DIV: i32 = 4;
    pub const MOD: i32 = 5;
    pub const SHL: i32 = 6;
    pub const SHR: i32 = 7;
    pub const USHR: i32 = 8;
    pub const OR: i32 = 9;
    pub const AND: i32 = 10;
    pub const XOR: i32 = 11;
    pub const COPY_SIGN: i32 = 12;
    pub const MIN: i32 = 13;
    pub const MAX: i32 = 14;
    pub const NEG: i32 = 15;
    pub const ABS: i32 = 16;
    pub const INCR: i32 = 17;
    pub const DECR: i32 = 18;
    pub const NOT: i32 = 19;
    pub const SIGN: i32 = 20;
    pub const CLAMP: i32 = 21;
    pub const IF_ELSE: i32 = 22;
    pub const MAD: i32 = 23;
}

pub mod color_expr_mode {
    pub const COLOR_COLOR: u32 = 0;
    pub const ID_COLOR: u32 = 1;
    pub const COLOR_ID: u32 = 2;
    pub const ID_ID: u32 = 3;
    pub const HSV: u32 = 4;
    pub const ARGB: u32 = 5;
    pub const ID_ARGB: u32 = 6;
}

pub mod color_attr {
    pub const HUE: i32 = 0;
    pub const SATURATION: i32 = 1;
    pub const BRIGHTNESS: i32 = 2;
    pub const RED: i32 = 3;
    pub const GREEN: i32 = 4;
    pub const BLUE: i32 = 5;
    pub const ALPHA: i32 = 6;
}

pub mod graphics_layer_attr {
    pub const SCALE_X: u32 = 0;
    pub const SCALE_Y: u32 = 1;
    pub const ROTATION_Z: u32 = 4;
    pub const TRANSLATION_X: u32 = 7;
    pub const TRANSLATION_Y: u32 = 8;
    pub const SHADOW_ELEVATION: u32 = 10;
    pub const ALPHA: u32 = 11;
    pub const SHAPE: u32 = 20;
    pub const SHAPE_RADIUS: u32 = 21;
    pub const COUNT: usize = 22;
}

/// Draft 3D extension opcodes (`androidx.remote.draft-3d`, AndroidX `ag/4108133`).
/// Opcode 119 is unassigned in the draft.
pub mod opcode3d {
    pub const DEFINE_MESH_3D: u8 = 110;
    pub const SET_CAMERA_3D: u8 = 111;
    pub const MATRIX_3D_OP: u8 = 112;
    pub const DRAW_MESH_3D: u8 = 113;
    pub const PAINT_3D_STATE: u8 = 114;
    pub const SET_LIGHTS_3D: u8 = 115;
    pub const VECTOR_EXPRESSION: u8 = 116;
    pub const MESH_EXPRESSION_3D: u8 = 117;
    pub const SET_TEXTURE_3D: u8 = 118;
    pub const MESH_PRIMITIVE_3D: u8 = 120;
}

/// Named payload constants for the draft 3D extension (`Rc3D`, `RcPrimitive3D`, `RcVectorRpn`).
pub mod three_d {
    // Camera projections
    pub const PROJECTION_PERSPECTIVE: i32 = 0;
    pub const PROJECTION_ORTHO: i32 = 1;

    // Model matrix operations
    pub const M3_IDENTITY: i32 = 0;
    pub const M3_TRANSLATE: i32 = 1;
    pub const M3_SCALE: i32 = 2;
    pub const M3_ROTATE_AXIS: i32 = 3;
    pub const M3_MULTIPLY: i32 = 4;

    // Light types
    pub const LIGHT_DIRECTIONAL: i32 = 0;
    pub const LIGHT_POINT: i32 = 1;

    // Paint 3D state sub-ops
    pub const P3_CLEAR_DEPTH: i32 = 0;
    pub const P3_MATERIAL: i32 = 1;
    pub const P3_DEPTH_BIAS: i32 = 2;

    // Render modes and wireframe flags
    pub const MODE_SOFTWARE_FLAT: i32 = 0;
    pub const MODE_SOFTWARE_SMOOTH: i32 = 1;
    pub const MODE_CANVAS_FLAT: i32 = 2;
    pub const MODE_CANVAS_SMOOTH: i32 = 3;
    pub const MODE_DRAWMESH_FLAT: i32 = 4;
    pub const MODE_DRAWMESH_SMOOTH: i32 = 5;
    pub const MODE_GL_FLAT: i32 = 6;
    pub const MODE_GL_SMOOTH: i32 = 7;
    pub const MODE_DRAWMESH_ZBUF_FLAT: i32 = 8;
    pub const MODE_DRAWMESH_ZBUF_SMOOTH: i32 = 9;
    pub const MODE_CANVAS_ZBUF_FLAT: i32 = 10;
    pub const MODE_CANVAS_ZBUF_SMOOTH: i32 = 11;

    pub const MODE_SMOOTH_MASK: i32 = 0x1;
    pub const MODE_WIREFRAME: i32 = 0x100;
    pub const WIRE_EDGE0: i32 = 0x200;
    pub const WIRE_EDGE1: i32 = 0x400;
    pub const WIRE_EDGE2: i32 = 0x800;
    pub const WIRE_EDGE_MASK: i32 = WIRE_EDGE0 | WIRE_EDGE1 | WIRE_EDGE2;

    // Mesh expression surface families
    pub const SURFACE_GENERAL: i32 = 0;
    pub const SURFACE_HEIGHT_FIELD: i32 = 1;
    pub const SURFACE_SPHERE: i32 = 2;
    pub const SURFACE_CYLINDER: i32 = 3;
    pub const SURFACE_FLAG_FLIP_WINDING: i32 = 0x1;

    // Parametric primitive types (0..=22)
    pub const PRIM_SPHERE: i32 = 0;
    pub const PRIM_CYLINDER: i32 = 1;
    pub const PRIM_CONE: i32 = 2;
    pub const PRIM_CUBE: i32 = 3;
    pub const PRIM_ROUNDED_CUBE: i32 = 4;
    pub const PRIM_SPHERICAL_SECTOR: i32 = 5;
    pub const PRIM_SPHERICAL_DOME: i32 = 6;
    pub const PRIM_TUBE: i32 = 7;
    pub const PRIM_CAP_TUBE: i32 = 8;
    pub const PRIM_PROFILE_TUBE: i32 = 9;
    pub const PRIM_TORUS: i32 = 10;
    pub const PRIM_PLANE: i32 = 11;
    pub const PRIM_EXTRUDE_CIRCLE: i32 = 12;
    pub const PRIM_EXTRUDE_SECTOR: i32 = 13;
    pub const PRIM_EXTRUDE_SEGMENT: i32 = 14;
    pub const PRIM_EXTRUDE_ARC: i32 = 15;
    pub const PRIM_EXTRUDE_ROUNDED_RECT: i32 = 16;
    pub const PRIM_EXTRUDE_SQUIRCLE: i32 = 17;
    pub const PRIM_EXTRUDE_PATH: i32 = 18;
    pub const PRIM_LATHE: i32 = 19;
    pub const PRIM_SWEEP: i32 = 20;
    pub const PRIM_HELIX: i32 = 21;
    pub const PRIM_ICOSPHERE: i32 = 22;

    // Primitive flags
    pub const FLAG_SPLINE: i32 = 0x1;
    pub const FLAG_TUBE_LEGACY: i32 = 0x2;
    pub const FLAG_TUBE_PATH_DENSITY: i32 = 0x4;
    pub const FLAG_TUBE_CAP: i32 = 0x8;
    pub const FLAG_UV_SHIFT: i32 = 4;
    pub const FLAG_UV_MASK: i32 = 0x3 << 4;

    // Vector RPN operator offsets (relative to FloatWord::OPERATOR_OFFSET)
    pub const OP_VBUILD2: u32 = 100;
    pub const OP_VBUILD3: u32 = 101;
    pub const OP_VBUILD4: u32 = 102;
    pub const OP_VDOT: u32 = 103;
    pub const OP_VCROSS: u32 = 104;
    pub const OP_VLEN: u32 = 105;
    pub const OP_VLENSQ: u32 = 106;
    pub const OP_VNORM: u32 = 107;
}
