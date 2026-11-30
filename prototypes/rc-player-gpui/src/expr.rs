//! Remote Compose expression evaluators: Float RPN, Integer RPN, ColorExpression, ColorAttribute,
//! and Text operations (`TextFromFloat`, `TextTransform`, `TextSubtext`).

use std::collections::HashMap;

use crate::model::RcColorExpr;
use crate::wire::{FloatWord, color_attr, color_expr_mode, float_op, int_op};

/// Resolves a single `FloatWord` against the current float table.
pub fn resolve_float(word: FloatWord, floats: &HashMap<i32, f32>) -> f32 {
    if let Some(id) = word.reference_id() {
        floats.get(&id).copied().unwrap_or(0.0)
    } else {
        f32::from_bits(word.0)
    }
}

/// Evaluates a Remote Compose RPN float expression.
pub fn eval_float_expr(
    words: &[FloatWord],
    floats: &HashMap<i32, f32>,
    arrays: &HashMap<i32, Vec<f32>>,
    vars: &[f32],
) -> f32 {
    let mut stack: Vec<f32> = Vec::with_capacity(words.len().min(64));
    let mut regs = [0.0f32; 4];

    for &word in words {
        if let Some(op) = word.float_operator() {
            match op {
                float_op::NOP => {}
                float_op::VAR1..=float_op::VAR3 => {
                    let idx = (op - float_op::VAR1) as usize;
                    stack.push(vars.get(idx).copied().unwrap_or(0.0));
                }
                float_op::STORE_R0..=float_op::STORE_R3 => {
                    let idx = (op - float_op::STORE_R0) as usize;
                    if let Some(v) = stack.pop() {
                        regs[idx] = v;
                    }
                }
                float_op::LOAD_R0..=float_op::LOAD_R3 => {
                    let idx = (op - float_op::LOAD_R0) as usize;
                    stack.push(regs[idx]);
                }
                float_op::DUP => {
                    if let Some(&v) = stack.last() {
                        stack.push(v);
                    }
                }
                float_op::SWAP => {
                    if stack.len() >= 2 {
                        let n = stack.len();
                        stack.swap(n - 1, n - 2);
                    }
                }
                float_op::ADD..=float_op::POW => {
                    let (b, a) = (stack.pop().unwrap_or(0.0), stack.pop().unwrap_or(0.0));
                    let res = match op {
                        float_op::ADD => a + b,
                        float_op::SUB => a - b,
                        float_op::MUL => a * b,
                        float_op::DIV => a / b,
                        float_op::MOD => a % b,
                        float_op::MIN => a.min(b),
                        float_op::MAX => a.max(b),
                        float_op::POW => a.powf(b),
                        _ => 0.0,
                    };
                    stack.push(res);
                }
                float_op::SQRT => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(v.sqrt());
                }
                float_op::ABS => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(v.abs());
                }
                float_op::SIGN => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(if v == 0.0 {
                        0.0
                    } else if v < 0.0 {
                        -1.0
                    } else {
                        1.0
                    });
                }
                float_op::COPY_SIGN => {
                    let (b, a) = (stack.pop().unwrap_or(0.0), stack.pop().unwrap_or(0.0));
                    stack.push(a.abs().copysign(b));
                }
                float_op::EXP => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(v.exp());
                }
                float_op::FLOOR => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(v.floor());
                }
                float_op::LOG => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(v.log10());
                }
                float_op::LN => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(v.ln());
                }
                float_op::ROUND => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(v.round());
                }
                float_op::SIN => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(v.sin());
                }
                float_op::COS => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(v.cos());
                }
                float_op::TAN => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(v.tan());
                }
                float_op::ASIN => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(v.asin());
                }
                float_op::ACOS => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(v.acos());
                }
                float_op::ATAN => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(v.atan());
                }
                float_op::ATAN2 => {
                    let (b, a) = (stack.pop().unwrap_or(0.0), stack.pop().unwrap_or(0.0));
                    stack.push(a.atan2(b));
                }
                float_op::MAD => {
                    let (c, b, a) = (
                        stack.pop().unwrap_or(0.0),
                        stack.pop().unwrap_or(0.0),
                        stack.pop().unwrap_or(0.0),
                    );
                    stack.push(c + b * a);
                }
                float_op::IF_ELSE => {
                    let (cond, if_true, if_false) = (
                        stack.pop().unwrap_or(0.0),
                        stack.pop().unwrap_or(0.0),
                        stack.pop().unwrap_or(0.0),
                    );
                    stack.push(if cond > 0.0 { if_true } else { if_false });
                }
                float_op::CLAMP => {
                    let (val, hi, lo) = (
                        stack.pop().unwrap_or(0.0),
                        stack.pop().unwrap_or(0.0),
                        stack.pop().unwrap_or(0.0),
                    );
                    stack.push(val.max(lo).min(hi));
                }
                float_op::CBRT => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(v.cbrt());
                }
                float_op::DEG => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(v * 57.295_78);
                }
                float_op::RAD => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(v * 0.017_453_292);
                }
                float_op::CEIL => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(v.ceil());
                }
                float_op::SQUARE => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(v * v);
                }
                float_op::SQUARE_SUM => {
                    let (b, a) = (stack.pop().unwrap_or(0.0), stack.pop().unwrap_or(0.0));
                    stack.push(a * a + b * b);
                }
                float_op::STEP => {
                    let (b, a) = (stack.pop().unwrap_or(0.0), stack.pop().unwrap_or(0.0));
                    stack.push(if a > b { 1.0 } else { 0.0 });
                }
                float_op::HYPOT => {
                    let (b, a) = (stack.pop().unwrap_or(0.0), stack.pop().unwrap_or(0.0));
                    stack.push(a.hypot(b));
                }
                float_op::LERP => {
                    let (t, b, a) = (
                        stack.pop().unwrap_or(0.0),
                        stack.pop().unwrap_or(0.0),
                        stack.pop().unwrap_or(0.0),
                    );
                    stack.push(a + (b - a) * t);
                }
                float_op::SMOOTH_STEP => {
                    let (edge0, edge1, x) = (
                        stack.pop().unwrap_or(0.0),
                        stack.pop().unwrap_or(0.0),
                        stack.pop().unwrap_or(0.0),
                    );
                    let res = if x < edge0 {
                        0.0
                    } else if x > edge1 {
                        1.0
                    } else {
                        let t = (x - edge0) / (edge1 - edge0);
                        t * t * (3.0 - 2.0 * t)
                    };
                    stack.push(res);
                }
                float_op::LOG2 => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(v.log2());
                }
                float_op::INV => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(1.0 / v);
                }
                float_op::FRACT => {
                    let v = stack.pop().unwrap_or(0.0);
                    let f = v - v.floor();
                    stack.push(if f < 0.0 { f + 1.0 } else { f });
                }
                float_op::PING_PONG => {
                    let (len, val) = (stack.pop().unwrap_or(1.0), stack.pop().unwrap_or(0.0));
                    let doubled = len * 2.0;
                    let rem = val % doubled;
                    stack.push(if rem < len { rem } else { doubled - rem });
                }
                float_op::CHANGE_SIGN => {
                    let v = stack.pop().unwrap_or(0.0);
                    stack.push(-v);
                }
                float_op::CUBIC => {
                    let x = stack.pop().unwrap_or(0.0);
                    let y2 = stack.pop().unwrap_or(0.0);
                    let x2 = stack.pop().unwrap_or(0.0);
                    let y1 = stack.pop().unwrap_or(0.0);
                    let x1 = stack.pop().unwrap_or(0.0);
                    stack.push(cubic_easing(x1, y1, x2, y2, x));
                }
                float_op::ARRAY_DEREF => {
                    let idx_f = stack.pop().unwrap_or(0.0);
                    let arr_f = stack.pop().unwrap_or(0.0);
                    let val = array_ref_id(arr_f)
                        .and_then(|id| arrays.get(&id))
                        .and_then(|list| {
                            let idx = idx_f.max(0.0) as usize;
                            list.get(idx).copied()
                        })
                        .unwrap_or(0.0);
                    stack.push(val);
                }
                float_op::ARRAY_MAX..=float_op::ARRAY_LEN => {
                    let arr_f = stack.pop().unwrap_or(0.0);
                    let list = array_ref_id(arr_f)
                        .and_then(|id| arrays.get(&id))
                        .map(|v| v.as_slice())
                        .unwrap_or(&[]);
                    let res = match op {
                        float_op::ARRAY_MAX => {
                            list.iter().copied().fold(f32::NEG_INFINITY, f32::max)
                        }
                        float_op::ARRAY_MIN => list.iter().copied().fold(f32::INFINITY, f32::min),
                        float_op::ARRAY_SUM => list.iter().copied().sum(),
                        float_op::ARRAY_AVG => {
                            if list.is_empty() {
                                0.0
                            } else {
                                list.iter().copied().sum::<f32>() / list.len() as f32
                            }
                        }
                        float_op::ARRAY_LEN => list.len() as f32,
                        _ => 0.0,
                    };
                    stack.push(
                        if list.is_empty()
                            && matches!(op, float_op::ARRAY_MAX | float_op::ARRAY_MIN)
                        {
                            0.0
                        } else {
                            res
                        },
                    );
                }
                _ => {
                    // Unsupported operator: keep stack non-panicking with 0.0.
                    stack.push(0.0);
                }
            }
        } else if word.is_array_reference() {
            stack.push(f32::from_bits(word.0));
        } else {
            stack.push(resolve_float(word, floats));
        }
    }

    stack.last().copied().unwrap_or(0.0)
}

fn array_ref_id(val: f32) -> Option<i32> {
    let w = FloatWord(val.to_bits());
    if w.is_array_reference() {
        w.reference_id()
    } else {
        None
    }
}

fn cubic_easing(x1: f32, y1: f32, x2: f32, y2: f32, x: f32) -> f32 {
    if x <= 0.0 {
        return 0.0;
    }
    if x >= 1.0 {
        return 1.0;
    }
    let coord = |t: f32, a: f32, b: f32| {
        let inv = 1.0 - t;
        a * 3.0 * inv * inv * t + b * 3.0 * inv * t * t + t * t * t
    };
    let mut t = 0.5f32;
    let mut range = 0.5f32;
    while range > 0.01 {
        let cur = coord(t, x1, x2);
        range *= 0.5;
        if cur < x {
            t += range;
        } else {
            t -= range;
        }
    }
    let lx = coord(t - range, x1, x2);
    let ux = coord(t + range, x1, x2);
    let ly = coord(t - range, y1, y2);
    let uy = coord(t + range, y1, y2);
    if (ux - lx).abs() < f32::EPSILON {
        ly
    } else {
        (uy - ly) * (x - lx) / (ux - lx) + ly
    }
}

/// Evaluates a Remote Compose RPN integer expression.
pub fn eval_int_expr(mask: i32, tokens: &[i32], ints: &HashMap<i32, i32>) -> i32 {
    let mut stack: Vec<i32> = Vec::with_capacity(tokens.len());
    let mask_u = mask as u32;

    for (idx, &token) in tokens.iter().enumerate() {
        let marked = (mask_u & (1u32 << ((idx as u32) & 31))) != 0;
        if !marked || token < int_op::OFFSET {
            let v = if marked {
                ints.get(&token).copied().unwrap_or(0)
            } else {
                token
            };
            stack.push(v);
            continue;
        }
        let op = token - int_op::OFFSET;
        match op {
            int_op::ADD..=int_op::MAX => {
                let b = stack.pop().unwrap_or(0);
                let a = stack.pop().unwrap_or(0);
                let r = match op {
                    int_op::ADD => a.wrapping_add(b),
                    int_op::SUB => a.wrapping_sub(b),
                    int_op::MUL => a.wrapping_mul(b),
                    int_op::DIV => {
                        if b == 0 || (a == i32::MIN && b == -1) {
                            0
                        } else {
                            a / b
                        }
                    }
                    int_op::MOD => {
                        if b == 0 || (a == i32::MIN && b == -1) {
                            0
                        } else {
                            a % b
                        }
                    }
                    int_op::SHL => a.wrapping_shl((b & 31) as u32),
                    int_op::SHR => a.wrapping_shr((b & 31) as u32),
                    int_op::USHR => ((a as u32).wrapping_shr((b & 31) as u32)) as i32,
                    int_op::OR => a | b,
                    int_op::AND => a & b,
                    int_op::XOR => a ^ b,
                    int_op::COPY_SIGN => (a ^ (b >> 31)).wrapping_sub(b >> 31),
                    int_op::MIN => a.min(b),
                    int_op::MAX => a.max(b),
                    _ => 0,
                };
                stack.push(r);
            }
            int_op::NEG..=int_op::SIGN => {
                let v = stack.pop().unwrap_or(0);
                let r = match op {
                    int_op::NEG => 0i32.wrapping_sub(v),
                    int_op::ABS => v.wrapping_abs(),
                    int_op::INCR => v.wrapping_add(1),
                    int_op::DECR => v.wrapping_sub(1),
                    int_op::NOT => !v,
                    int_op::SIGN => (v >> 31) | ((0i32.wrapping_sub(v) as u32) >> 31) as i32,
                    _ => 0,
                };
                stack.push(r);
            }
            int_op::CLAMP => {
                let val = stack.pop().unwrap_or(0);
                let hi = stack.pop().unwrap_or(0);
                let lo = stack.pop().unwrap_or(0);
                stack.push(val.max(lo).min(hi));
            }
            int_op::IF_ELSE => {
                let cond = stack.pop().unwrap_or(0);
                let if_true = stack.pop().unwrap_or(0);
                let if_false = stack.pop().unwrap_or(0);
                stack.push(if cond > 0 { if_true } else { if_false });
            }
            int_op::MAD => {
                let c = stack.pop().unwrap_or(0);
                let b = stack.pop().unwrap_or(0);
                let a = stack.pop().unwrap_or(0);
                stack.push(c.wrapping_add(b.wrapping_mul(a)));
            }
            _ => stack.push(0),
        }
    }

    stack.last().copied().unwrap_or(0)
}

/// Evaluates a `ColorExpression` into an ARGB `u32`.
pub fn eval_color_expr(
    expr: &RcColorExpr,
    colors: &HashMap<i32, u32>,
    floats: &HashMap<i32, f32>,
) -> u32 {
    let mode_u = expr.mode_and_alpha as u32;
    let mode = mode_u & 0xff;
    let alpha_field = (mode_u >> 16) & 0xffff;

    match mode {
        color_expr_mode::COLOR_COLOR..=color_expr_mode::ID_ID => {
            let first = if (mode & 1) != 0 {
                colors.get(&expr.first).copied().unwrap_or(0)
            } else {
                expr.first as u32
            };
            let second = if (mode & 2) != 0 {
                colors.get(&expr.second).copied().unwrap_or(0)
            } else {
                expr.second as u32
            };
            let tween = resolve_float(FloatWord(expr.third as u32), floats);
            interpolate_argb(first, second, tween)
        }
        color_expr_mode::HSV..=color_expr_mode::ID_ARGB => {
            let alpha = match mode {
                color_expr_mode::HSV => alpha_field as f32 / 255.0,
                color_expr_mode::ARGB => alpha_field as f32 / 1024.0,
                _ => resolve_float(FloatWord(0x7fc0_0000 | alpha_field), floats),
            };
            let c1 = resolve_float(FloatWord(expr.first as u32), floats);
            let c2 = resolve_float(FloatWord(expr.second as u32), floats);
            let c3 = resolve_float(FloatWord(expr.third as u32), floats);
            if mode == color_expr_mode::HSV {
                hsv_to_argb(alpha, c1, c2, c3)
            } else {
                pack_argb(alpha, c1, c2, c3)
            }
        }
        _ => 0,
    }
}

pub fn eval_color_attr(attr_type: i32, argb: u32) -> f32 {
    let a = ((argb >> 24) & 0xff) as f32 / 255.0;
    let r = ((argb >> 16) & 0xff) as f32 / 255.0;
    let g = ((argb >> 8) & 0xff) as f32 / 255.0;
    let b = (argb & 0xff) as f32 / 255.0;
    let max_c = r.max(g).max(b);
    let min_c = r.min(g).min(b);
    let delta = max_c - min_c;
    match attr_type {
        color_attr::HUE => {
            let sector = if delta == 0.0 {
                0.0
            } else if max_c == r {
                (g - b) / delta
            } else if max_c == g {
                (b - r) / delta + 2.0
            } else {
                (r - g) / delta + 4.0
            };
            let mut h = (sector * 60.0) % 360.0;
            if h < 0.0 {
                h += 360.0;
            }
            h / 360.0
        }
        color_attr::SATURATION => {
            if max_c == 0.0 {
                0.0
            } else {
                delta / max_c
            }
        }
        color_attr::BRIGHTNESS => max_c,
        color_attr::RED => r,
        color_attr::GREEN => g,
        color_attr::BLUE => b,
        _ => a,
    }
}

pub fn pack_argb(a: f32, r: f32, g: f32, b: f32) -> u32 {
    let byte = |v: f32| -> u32 {
        if !v.is_finite() {
            if v > 0.0 { 255 } else { 0 }
        } else {
            (v.clamp(0.0, 1.0) * 255.0).round() as u32
        }
    };
    (byte(a) << 24) | (byte(r) << 16) | (byte(g) << 8) | byte(b)
}

fn interpolate_argb(first: u32, second: u32, tween: f32) -> u32 {
    if !tween.is_finite() || tween <= 0.0 {
        return first;
    }
    if tween >= 1.0 {
        return second;
    }
    let lin = |c: u32, shift: u32| (((c >> shift) & 0xff) as f32 / 255.0).powf(2.2);
    let enc = |v: f32| -> u32 {
        let e = v.max(0.0).powf(1.0 / 2.2);
        if !e.is_finite() {
            if v > 0.0 { 255 } else { 0 }
        } else {
            (e.clamp(0.0, 1.0) * 255.0).round() as u32
        }
    };
    let a1 = ((first >> 24) & 0xff) as f32;
    let a2 = ((second >> 24) & 0xff) as f32;
    let a = (a1 + tween * (a2 - a1)).clamp(0.0, 255.0).round() as u32;
    let r = lin(first, 16) + tween * (lin(second, 16) - lin(first, 16));
    let g = lin(first, 8) + tween * (lin(second, 8) - lin(first, 8));
    let b = lin(first, 0) + tween * (lin(second, 0) - lin(first, 0));
    (a << 24) | (enc(r) << 16) | (enc(g) << 8) | enc(b)
}

fn hsv_to_argb(alpha: f32, hue: f32, sat: f32, val: f32) -> u32 {
    if !hue.is_finite() || !sat.is_finite() || !val.is_finite() {
        return pack_argb(alpha, 0.0, 0.0, 0.0);
    }
    let h = ((hue % 1.0) + 1.0) % 1.0 * 6.0;
    let s = sat.clamp(0.0, 1.0);
    let v = val.clamp(0.0, 1.0);
    let i = h.floor() as i32;
    let f = h - i as f32;
    let p = v * (1.0 - s);
    let q = v * (1.0 - s * f);
    let t = v * (1.0 - s * (1.0 - f));
    let (r, g, b) = match i % 6 {
        0 => (v, t, p),
        1 => (q, v, p),
        2 => (p, v, t),
        3 => (p, q, v),
        4 => (t, p, v),
        _ => (v, p, q),
    };
    pack_argb(alpha, r, g, b)
}

/// Formats a float according to AndroidX `TextFromFloat` (`StringUtils.floatToString`).
pub fn format_text_from_float(
    value: f32,
    digits_before: i16,
    digits_after: i16,
    flags: i32,
) -> String {
    if !value.is_finite() {
        return format!("{value}");
    }
    let neg = value < 0.0;
    let abs_v = value.abs();
    let after = digits_after.max(0) as usize;
    let before = digits_before.max(0) as usize;

    let pad_after_none = (flags & 0b0011) == 0b0001;
    let pad_after_space = (flags & 0b0011) == 0b0010;
    let pad_pre_zero = ((flags >> 2) & 0b0011) == 0b0000;
    let pad_pre_space = ((flags >> 2) & 0b0011) == 0b0010;

    let formatted = format!("{abs_v:.prec$}", prec = after);
    let (int_part, frac_part) = match formatted.split_once('.') {
        Some((i, f)) => (i.to_string(), Some(f.to_string())),
        None => (formatted, None),
    };

    let padded_int = if before > 0 && int_part.len() < before {
        if pad_pre_zero && ((flags >> 2) & 0b0011) != 0b0001 {
            format!("{}{}", "0".repeat(before - int_part.len()), int_part)
        } else if pad_pre_space {
            format!("{}{}", " ".repeat(before - int_part.len()), int_part)
        } else {
            int_part
        }
    } else {
        int_part
    };

    let mut out = String::new();
    if neg {
        out.push('-');
    }
    out.push_str(&padded_int);

    if let Some(frac) = frac_part {
        if pad_after_none {
            let trimmed = frac.trim_end_matches('0');
            if !trimmed.is_empty() {
                out.push('.');
                out.push_str(trimmed);
            }
        } else if pad_after_space {
            let trimmed = frac.trim_end_matches('0');
            let spaces = frac.len() - trimmed.len();
            if !trimmed.is_empty() {
                out.push('.');
                out.push_str(trimmed);
                out.push_str(&" ".repeat(spaces));
            }
        } else if after > 0 {
            out.push('.');
            out.push_str(&frac);
        }
    }
    out
}

pub fn apply_text_transform(text: &str, start: i32, length: i32, op: i32) -> String {
    let chars: Vec<char> = text.chars().collect();
    let s = start.max(0) as usize;
    let slice: String = if s >= chars.len() {
        String::new()
    } else if length < 0 {
        chars[s..].iter().collect()
    } else {
        let e = (s + length as usize).min(chars.len());
        chars[s..e].iter().collect()
    };
    match op {
        1 => slice.to_lowercase(),
        2 => slice.to_uppercase(),
        3 => slice.trim().to_string(),
        4 => slice
            .split_whitespace()
            .map(|w| {
                let mut cs = w.chars();
                match cs.next() {
                    Some(c) => format!("{}{}", c.to_uppercase(), cs.as_str()),
                    None => String::new(),
                }
            })
            .collect::<Vec<_>>()
            .join(" "),
        5 => {
            let mut cs = slice.chars();
            match cs.next() {
                Some(c) => format!("{}{}", c.to_uppercase(), cs.as_str()),
                None => String::new(),
            }
        }
        _ => slice,
    }
}

pub fn apply_text_subtext(text: &str, start: i32, length: i32) -> String {
    let chars: Vec<char> = text.chars().collect();
    let s = start.max(0) as usize;
    if s >= chars.len() {
        return String::new();
    }
    if length < 0 {
        chars[s..].iter().collect()
    } else {
        let e = (s + length as usize).min(chars.len());
        chars[s..e].iter().collect()
    }
}
