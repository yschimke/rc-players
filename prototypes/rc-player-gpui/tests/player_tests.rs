use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::Arc;

use rc_player_gpui::decoder::decode_document;
use rc_player_gpui::dump::dump_document;
use rc_player_gpui::expr::{
    apply_text_subtext, apply_text_transform, eval_color_attr, eval_color_expr, eval_float_expr,
    eval_int_expr, format_text_from_float,
};
use rc_player_gpui::model::{RcColorExpr, RcNodeKind};
use rc_player_gpui::state::RcDocumentState;
use rc_player_gpui::wire::{FloatWord, color_attr, color_expr_mode, float_op, int_op};

fn op_word(op: u32) -> FloatWord {
    FloatWord(0xff80_0000 | (FloatWord::OPERATOR_OFFSET + op))
}

fn ref_word(id: i32) -> FloatWord {
    FloatWord(0x7fc0_0000 | (id as u32 & FloatWord::REFERENCE_MASK))
}

fn collect_rc_files(dir: &Path, out: &mut Vec<PathBuf>) {
    if let Ok(entries) = std::fs::read_dir(dir) {
        for entry in entries.flatten() {
            let p = entry.path();
            if p.is_dir() {
                collect_rc_files(&p, out);
            } else if p.extension().and_then(|e| e.to_str()) == Some("rc") {
                out.push(p);
            }
        }
    }
}

#[test]
fn decodes_all_committed_render_fixtures() {
    let renders_dir = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../renders");
    let mut files = Vec::new();
    collect_rc_files(&renders_dir, &mut files);
    files.sort();
    assert!(
        files.len() >= 20,
        "expected committed .rc fixtures under renders/, found {}",
        files.len()
    );

    for path in &files {
        let bytes = std::fs::read(path).expect("read .rc fixture");
        let doc = decode_document(&bytes)
            .unwrap_or_else(|e| panic!("failed to decode {}: {e}", path.display()));
        assert!(doc.header.width > 0 && doc.header.height > 0);
        assert!(doc.operation_count > 1);

        let state = RcDocumentState::new(Arc::new(doc.clone()));
        let snap = state.evaluate_snapshot();
        assert!(snap.viewport_width > 0.0 && snap.viewport_height > 0.0);

        let dumped = dump_document(&doc);
        assert!(dumped.contains("Header v"));
    }
}

#[test]
fn card_fixture_evaluates_progress_label_and_component_values() {
    let card_path =
        Path::new(env!("CARGO_MANIFEST_DIR")).join("../../renders/swift-creation/card.rc");
    let bytes = std::fs::read(&card_path).expect("read card.rc");
    let doc = Arc::new(decode_document(&bytes).expect("decode card.rc"));

    assert_eq!(doc.header.width, 720);
    assert_eq!(doc.header.height, 336);
    assert!(!doc.component_values.is_empty());

    let state = RcDocumentState::new(doc);
    let snap = state.evaluate_snapshot();
    assert!(
        snap.texts.values().any(|t| t == "Upload 62%"),
        "expected evaluated TextMerge output 'Upload 62%', got {:?}",
        snap.texts
    );
}

#[test]
fn carousel_scroll_modifier_keeps_content_inside_row() {
    let path =
        Path::new(env!("CARGO_MANIFEST_DIR")).join("../../renders/swift-creation/carousel.rc");
    let bytes = std::fs::read(&path).expect("read carousel.rc");
    let doc = decode_document(&bytes).expect("decode carousel.rc");

    assert_eq!(
        doc.root.children.len(),
        1,
        "Root should contain only the scrolling Row (ScrollModifier must not pop the Row)"
    );
    let row = &doc.root.children[0];
    assert!(matches!(row.kind, RcNodeKind::Row { .. }));
    assert!(
        !row.children.is_empty(),
        "Scrolling Row must retain its Content child"
    );
}

#[test]
fn float_rpn_expression_evaluation() {
    let mut floats = HashMap::new();
    floats.insert(42, 10.0);
    floats.insert(43, 4.0);
    let arrays = HashMap::new();

    // (10 + 4) * 2 = 28
    let words = [
        ref_word(42),
        ref_word(43),
        op_word(float_op::ADD),
        FloatWord::literal(2.0),
        op_word(float_op::MUL),
    ];
    let res = eval_float_expr(&words, &floats, &arrays, &[]);
    assert!((res - 28.0).abs() < 1e-5);

    // lerp(10, 20, 0.25) = 12.5
    let lerp_words = [
        FloatWord::literal(10.0),
        FloatWord::literal(20.0),
        FloatWord::literal(0.25),
        op_word(float_op::LERP),
    ];
    assert!((eval_float_expr(&lerp_words, &floats, &arrays, &[]) - 12.5).abs() < 1e-5);
}

#[test]
fn int_rpn_expression_evaluation() {
    let mut ints = HashMap::new();
    ints.insert(50, 7);
    // (var[50] + 5) * 3 = 36
    let tokens = [
        50,
        5,
        int_op::OFFSET + int_op::ADD,
        3,
        int_op::OFFSET + int_op::MUL,
    ];
    let mask = 0b00101 | 0b10000; // indices 0, 2, 4 marked
    assert_eq!(eval_int_expr(mask, &tokens, &ints), 36);
}

#[test]
fn color_expression_and_attributes() {
    let colors = HashMap::new();
    let floats = HashMap::new();
    // Interpolate 50% between black (0xff000000) and white (0xffffffff)
    let expr = RcColorExpr {
        out_id: 100,
        mode_and_alpha: color_expr_mode::COLOR_COLOR as i32,
        first: 0xff00_0000u32 as i32,
        second: 0xffff_ffffu32 as i32,
        third: FloatWord::literal(0.5).0 as i32,
    };
    let mid = eval_color_expr(&expr, &colors, &floats);
    let r = eval_color_attr(color_attr::RED, mid);
    assert!(r > 0.65 && r < 0.80, "gamma-corrected 50% gray red={r}");
}

#[test]
fn text_formatting_and_transforms() {
    assert_eq!(format_text_from_float(62.0, 2, 0, 0), "62");
    assert_eq!(format_text_from_float(3.5, 1, 2, 0), "3.50");
    assert_eq!(format_text_from_float(3.5, 1, 2, 1), "3.5");
    assert_eq!(apply_text_transform("hello world", 0, -1, 4), "Hello World");
    assert_eq!(apply_text_subtext("remote compose", 7, 7), "compose");
}

#[test]
fn sequential_actions_observe_earlier_mutations() {
    use rc_player_gpui::model::{RcAction, RcDocument, RcHeader, RcIntExpr, RcNode};
    use rc_player_gpui::state::RcHostEvent;

    let mut texts = HashMap::new();
    texts.insert(10, "count_changed".to_string());
    let mut integers = HashMap::new();
    integers.insert(50, 1);

    // expr 60 = int[50] + 10
    let int_expressions = vec![RcIntExpr {
        out_id: 60,
        mask: 0b101,
        values: vec![50, 10, int_op::OFFSET + int_op::ADD],
    }];

    let doc = Arc::new(RcDocument {
        header: RcHeader {
            major: 1,
            minor: 1,
            patch: 0,
            width: 100,
            height: 100,
            density_at_generation: 1.0,
            density_behavior: 0,
            modern: true,
        },
        root: RcNode::new(-1, RcNodeKind::Root),
        texts,
        floats: HashMap::new(),
        integers,
        booleans: HashMap::new(),
        longs: HashMap::new(),
        colors: HashMap::new(),
        dark_colors: HashMap::new(),
        named_variables: Vec::new(),
        float_expressions: Vec::new(),
        int_expressions,
        color_expressions: Vec::new(),
        color_attributes: Vec::new(),
        text_ops: Vec::new(),
        id_lists: HashMap::new(),
        float_lists: HashMap::new(),
        bitmaps: HashMap::new(),
        paths: HashMap::new(),
        click_areas: Vec::new(),
        component_values: Vec::new(),
        operation_count: 1,
        unsupported_ops: Vec::new(),
        uses_moving_system_vars: false,
    });

    let mut state = RcDocumentState::new(doc);
    let events = state.apply_actions(&[
        // 1) Set int[50] = 5
        RcAction::ValueIntChange {
            target_id: 50,
            value: 5,
        },
        // 2) Evaluate expr[60] (= int[50] + 10 = 15) and write to int[50]
        RcAction::ValueIntExprChange {
            target_id: 50,
            expr_id: 60,
        },
        // 3) Emit HostNamedAction reading int[50] -> must observe 15, not 1 or 5
        RcAction::HostNamedAction {
            name_text_id: 10,
            value_type: 1,
            value_id: 50,
        },
    ]);

    assert_eq!(state.evaluate_snapshot().int_value(50), 15);
    match events.last() {
        Some(RcHostEvent::HostNamedAction { name, value }) => {
            assert_eq!(name, "count_changed");
            assert_eq!(value.as_deref(), Some("15"));
        }
        other => panic!("expected HostNamedAction with updated value 15, got {other:?}"),
    }
}
