#!/usr/bin/env python3
# Copyright 2026 The Android Open Source Project
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#      http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""Generates RcTestBlock.ttf, a deterministic 1em-square TrueType test font.

Metrics (1000 units/em, ascent 800, descent -200, lineGap 0, advance 1000) and
simple rectangular glyph geometry make text placement arithmetic rather than
dependent on platform glyph hinting or kerning.

Run from any directory to regenerate specification/conformance/fonts/RcTestBlock.ttf:
    python3 specification/conformance/fonts/generate_rc_test_block_font.py
"""

import pathlib
import struct

UNITS_PER_EM = 1000
ASCENT = 800
DESCENT = -200


def _table_checksum(data: bytes) -> int:
    padded = data + b"\x00" * ((4 - len(data) % 4) % 4)
    total = 0
    for i in range(0, len(padded), 4):
        (word,) = struct.unpack(">I", padded[i : i + 4])
        total = (total + word) & 0xFFFFFFFF
    return total


def _encode_simple_glyph(contours: list[list[tuple[int, int]]]) -> bytes:
    """Encodes a TrueType simple glyph with all on-curve points."""
    if not contours:
        return b""

    all_pts = [pt for c in contours for pt in c]
    xs = [p[0] for p in all_pts]
    ys = [p[1] for p in all_pts]
    header = struct.pack(">hhhhh", len(contours), min(xs), min(ys), max(xs), max(ys))

    end_pts = []
    idx = -1
    for c in contours:
        idx += len(c)
        end_pts.append(idx)
    end_pts_bytes = struct.pack(f">{len(end_pts)}H", *end_pts)
    instr_len = struct.pack(">H", 0)

    # All points on-curve (bit 0 = 1), 16-bit signed deltas (bits 1,2,4,5 = 0).
    flags = bytes([0x01] * len(all_pts))

    dx_bytes = bytearray()
    dy_bytes = bytearray()
    prev_x = 0
    prev_y = 0
    for x, y in all_pts:
        dx_bytes.extend(struct.pack(">h", x - prev_x))
        dy_bytes.extend(struct.pack(">h", y - prev_y))
        prev_x = x
        prev_y = y

    raw = header + end_pts_bytes + instr_len + flags + bytes(dx_bytes) + bytes(dy_bytes)
    # Pad each glyph entry to a 4-byte boundary.
    pad = (4 - (len(raw) % 4)) % 4
    return raw + b"\x00" * pad


def _build_cmap_format4(mapping: dict[int, int]) -> bytes:
    """Builds a TrueType cmap format 4 subtable for BMP codepoints."""
    # Group consecutive codepoints that map to consecutive glyph IDs or share a single
    # constant glyph ID. For simplicity and compactness, emit a segment per contiguous
    # codepoint range with constant glyph ID (using idRangeOffset = 0 when len == 1 or
    # idRangeOffset into glyphIdArray when multiple codepoints share one glyph ID).
    sorted_cps = sorted(cp for cp in mapping if 0 <= cp <= 0xFFFE)
    segments: list[tuple[int, int, list[int]]] = []
    for cp in sorted_cps:
        gid = mapping[cp]
        if segments and cp == segments[-1][1] + 1:
            s_start, _, gids = segments[-1]
            segments[-1] = (s_start, cp, gids + [gid])
        else:
            segments.append((cp, cp, [gid]))

    # Add mandatory sentinel segment 0xFFFF.
    seg_count = len(segments) + 1
    seg_count_x2 = seg_count * 2
    entry_selector = 0
    search_range = 1
    while search_range * 2 <= seg_count:
        search_range *= 2
        entry_selector += 1
    search_range *= 2
    range_shift = seg_count_x2 - search_range

    end_codes: list[int] = []
    start_codes: list[int] = []
    id_deltas: list[int] = []
    id_range_offsets: list[int] = []
    glyph_id_array: list[int] = []

    for i, (start_cp, end_cp, gids) in enumerate(segments):
        end_codes.append(end_cp)
        start_codes.append(start_cp)
        # Check if delta encoding works (gid == (cp + delta) mod 65536 for all cp).
        first_delta = (gids[0] - start_cp) & 0xFFFF
        if all(((start_cp + k + first_delta) & 0xFFFF) == gids[k] for k in range(len(gids))):
            signed_delta = first_delta - 0x10000 if first_delta >= 0x8000 else first_delta
            id_deltas.append(signed_delta)
            id_range_offsets.append(0)
        else:
            # Point into glyph_id_array from current slot in idRangeOffset table.
            remaining_slots = seg_count - i
            byte_offset = (remaining_slots + len(glyph_id_array)) * 2
            id_deltas.append(0)
            id_range_offsets.append(byte_offset)
            glyph_id_array.extend(gids)

    # Sentinel segment
    end_codes.append(0xFFFF)
    start_codes.append(0xFFFF)
    id_deltas.append(1)
    id_range_offsets.append(0)

    body = bytearray()
    body.extend(struct.pack(f">{seg_count}H", *end_codes))
    body.extend(struct.pack(">H", 0))  # reservedPad
    body.extend(struct.pack(f">{seg_count}H", *start_codes))
    body.extend(struct.pack(f">{seg_count}h", *id_deltas))
    body.extend(struct.pack(f">{seg_count}H", *id_range_offsets))
    if glyph_id_array:
        body.extend(struct.pack(f">{len(glyph_id_array)}H", *glyph_id_array))

    subtable_len = 14 + len(body)
    subtable_header = struct.pack(
        ">HHHHHHH",
        4,  # format
        subtable_len,
        0,  # language
        seg_count_x2,
        search_range,
        entry_selector,
        range_shift,
    )
    subtable = subtable_header + bytes(body)

    # Emit two encoding records pointing to the same format 4 subtable:
    # (platformID=0, encodingID=3 Unicode BMP) and (platformID=3, encodingID=1 Windows Unicode BMP).
    cmap_header = struct.pack(">HH", 0, 2)
    subtable_offset = 4 + 2 * 8
    rec_unicode = struct.pack(">HHI", 0, 3, subtable_offset)
    rec_windows = struct.pack(">HHI", 3, 1, subtable_offset)
    return cmap_header + rec_unicode + rec_windows + subtable


def _build_name_table() -> bytes:
    records_spec = [
        (0, "Copyright 2026 The Android Open Source Project"),
        (1, "RcTestBlock"),
        (2, "Regular"),
        (3, "AOSP:RcTestBlock:1.000"),
        (4, "RcTestBlock"),
        (5, "Version 1.000"),
        (6, "RcTestBlock-Regular"),
        (14, "https://www.apache.org/licenses/LICENSE-2.0"),
    ]

    entries: list[tuple[int, int, int, int, bytes]] = []
    # Platform 1 (Macintosh Roman, language 0)
    for name_id, text in records_spec:
        entries.append((1, 0, 0, name_id, text.encode("ascii")))
    # Platform 3 (Windows Unicode BMP, English US 0x0409)
    for name_id, text in records_spec:
        entries.append((3, 1, 0x0409, name_id, text.encode("utf-16-be")))

    entries.sort(key=lambda e: (e[0], e[1], e[2], e[3]))

    string_storage = bytearray()
    name_records = bytearray()
    for pid, eid, lid, nid, encoded in entries:
        offset = len(string_storage)
        string_storage.extend(encoded)
        name_records.extend(struct.pack(">HHHHHH", pid, eid, lid, nid, len(encoded), offset))

    storage_offset = 6 + len(name_records)
    header = struct.pack(">HHH", 0, len(entries), storage_offset)
    return header + bytes(name_records) + bytes(string_storage)


def build_font() -> bytes:
    # Contours use clockwise winding for outer boundary, counter-clockwise for hole.
    rect_full = [[(0, DESCENT), (0, ASCENT), (UNITS_PER_EM, ASCENT), (UNITS_PER_EM, DESCENT)]]
    rect_descent = [[(0, DESCENT), (0, 0), (UNITS_PER_EM, 0), (UNITS_PER_EM, DESCENT)]]
    rect_ascent = [[(0, 0), (0, ASCENT), (UNITS_PER_EM, ASCENT), (UNITS_PER_EM, 0)]]
    notdef_frame = [
        [(0, DESCENT), (0, ASCENT), (UNITS_PER_EM, ASCENT), (UNITS_PER_EM, DESCENT)],
        [(125, -75), (875, -75), (875, 675), (125, 675)],
    ]

    # Give each mapped character its own distinct glyph ID so FreeType's script auto-hinter
    # classifies Latin glyphs unambiguously as LATN_DFLT (matching standard Latin blue zones).
    glyphs: list[tuple[list[list[tuple[int, int]]], int, int]] = [
        (notdef_frame, 1000, 0),  # 0: .notdef
    ]
    cmap_map: dict[int, int] = {}

    def add_char(cp: int, contours: list[list[tuple[int, int]]], advance: int) -> None:
        gid = len(glyphs)
        glyphs.append((contours, advance, 0))
        cmap_map[cp] = gid

    # Printable ASCII (0x20..0x7E)
    add_char(0x0020, [], 1000)
    for cp in range(0x0021, 0x007F):
        add_char(cp, rect_descent if cp == 0x0070 else rect_full, 1000)
    # Latin-1 Supplement printable range (0xA0..0xFF)
    add_char(0x00A0, [], 1000)
    for cp in range(0x00A1, 0x0100):
        add_char(cp, rect_ascent if cp == 0x00C9 else rect_full, 1000)
    # Common typographic spaces and punctuation used in layout/text tests
    add_char(0x2002, [], 500)
    add_char(0x2003, [], 1000)
    add_char(0x2009, [], 200)
    for cp in (0x200B, 0x200C, 0x200D, 0xFEFF):
        add_char(cp, [], 0)
    add_char(0x3000, [], 1000)
    for cp in (0x2013, 0x2014, 0x2018, 0x2019, 0x201C, 0x201D, 0x2022, 0x2026, 0x2212):
        add_char(cp, rect_full, 1000)

    # Build glyf + long loca (indexToLocFormat = 1)
    glyf = bytearray()
    loca_offsets: list[int] = []
    for contours, _, _ in glyphs:
        loca_offsets.append(len(glyf))
        glyf.extend(_encode_simple_glyph(contours))
    loca_offsets.append(len(glyf))
    loca = struct.pack(f">{len(loca_offsets)}I", *loca_offsets)

    # hmtx
    hmtx = b"".join(struct.pack(">Hh", adv, lsb) for _, adv, lsb in glyphs)

    # maxp v1.0
    maxp = struct.pack(
        ">IHHHHHHHHHHHHHH",
        0x00010000,   # version 1.0
        len(glyphs),  # numGlyphs
        8,            # maxPoints (.notdef has 8 points)
        2,            # maxContours (.notdef has 2 contours)
        0, 0,         # maxCompositePoints, maxCompositeContours
        1,            # maxZones
        0, 0, 0, 0, 0, 0, 0, 0,
    )

    # hhea v1.0 (36 bytes)
    hhea = struct.pack(
        ">IhhhHhhhhhhhhhhhH",
        0x00010000,   # version 1.0
        ASCENT,       # ascent
        DESCENT,      # descent
        0,            # lineGap
        UNITS_PER_EM, # advanceWidthMax
        0,            # minLeftSideBearing
        0,            # minRightSideBearing
        UNITS_PER_EM, # xMaxExtent
        1, 0, 0,      # caretSlopeRise, caretSlopeRun, caretOffset
        0, 0, 0, 0,   # reserved
        0,            # metricDataFormat
        len(glyphs),  # numberOfHMetrics
    )
    assert len(hhea) == 36, len(hhea)
    assert len(maxp) == 32, len(maxp)

    # OS/2 v3 (96 bytes)
    os2 = struct.pack(
        ">HhHHHhhhhhhhhhhh10sIIII4sHHHhhhHHIIhhHHH",
        3,                     # version
        UNITS_PER_EM,          # xAvgCharWidth
        400,                   # usWeightClass (Regular)
        5,                     # usWidthClass (Medium)
        0,                     # fsType (installable)
        650, 600, 0, 75,       # ySubscript*
        650, 600, 0, 350,      # ySuperscript*
        50, 300,               # yStrikeoutSize, yStrikeoutPosition
        0,                     # sFamilyClass
        bytes([0, 0, 5, 9, 0, 0, 0, 0, 0, 0]),  # panose (monospaced)
        0x00000003, 0, 0, 0,   # ulUnicodeRange1..4
        b"AOSP",               # achVendID
        0x0040,                # fsSelection (REGULAR)
        0x0020,                # usFirstCharIndex
        0xFEFF,                # usLastCharIndex
        ASCENT,                # sTypoAscender
        DESCENT,               # sTypoDescender
        0,                     # sTypoLineGap
        ASCENT,                # usWinAscent
        abs(DESCENT),          # usWinDescent
        0x00000001, 0,         # ulCodePageRange1..2 (Latin 1)
        ASCENT,                # sxHeight
        ASCENT,                # sCapHeight
        0,                     # usDefaultChar
        0x0020,                # usBreakChar
        0,                     # usMaxContext
    )

    # post v3.0 (32 bytes, no glyph name strings)
    assert len(os2) == 96, len(os2)
    post = struct.pack(
        ">IIhhIIIII",
        0x00030000,  # version 3.0
        0,           # italicAngle
        -100,        # underlinePosition
        50,          # underlineThickness
        0,           # isFixedPitch (0 because en/thin/zero-width spaces exist)
        0, 0, 0, 0,  # min/max mem
    )
    assert len(post) == 32, len(post)

    # gasp v0 (matching crisp grayscale/gridfit ranges)
    gasp = struct.pack(">HHHHHHHH", 0, 3, 8, 2, 16, 1, 0xFFFF, 3)

    # head (checksumAdjustment patched after assembling full sfnt)
    head = bytearray(
        struct.pack(
            ">IIIIHHqqhhhhHHhhh",
            0x00010000,    # version 1.0
            0x00010000,    # fontRevision 1.0
            0,             # checkSumAdjustment (patched below)
            0x5F0F3CF5,    # magicNumber
            0x000B,        # flags
            UNITS_PER_EM,  # unitsPerEm
            0,             # created (deterministic)
            0,             # modified (deterministic)
            0,             # xMin
            DESCENT,       # yMin
            UNITS_PER_EM,  # xMax
            ASCENT,        # yMax
            0,             # macStyle
            8,             # lowestRecPPEM
            2,             # fontDirectionHint
            1,             # indexToLocFormat (32-bit offsets)
            0,             # glyphDataFormat
        )
    )
    assert len(head) == 54, len(head)

    tables: dict[bytes, bytes] = {
        b"OS/2": os2,
        b"cmap": _build_cmap_format4(cmap_map),
        b"gasp": gasp,
        b"glyf": bytes(glyf),
        b"head": bytes(head),
        b"hhea": hhea,
        b"hmtx": hmtx,
        b"loca": loca,
        b"maxp": maxp,
        b"name": _build_name_table(),
        b"post": post,
    }

    sorted_tags = sorted(tables.keys())
    num_tables = len(sorted_tags)
    entry_selector = 0
    search_range = 1
    while search_range * 2 <= num_tables:
        search_range *= 2
        entry_selector += 1
    search_range *= 16
    range_shift = num_tables * 16 - search_range

    sfnt_header = struct.pack(">IHHHH", 0x00010000, num_tables, search_range, entry_selector, range_shift)

    offset = 12 + num_tables * 16
    directory = bytearray()
    table_blobs = bytearray()
    head_offset = 0
    for tag in sorted_tags:
        blob = tables[tag]
        if tag == b"head":
            head_offset = offset
        checksum = _table_checksum(blob)
        directory.extend(struct.pack(">4sIII", tag, checksum, offset, len(blob)))
        padded = blob + b"\x00" * ((4 - (len(blob) % 4)) % 4)
        table_blobs.extend(padded)
        offset += len(padded)

    full = bytearray(sfnt_header + directory + table_blobs)
    whole_checksum = _table_checksum(bytes(full))
    adjustment = (0xB1B0AFBA - whole_checksum) & 0xFFFFFFFF
    struct.pack_into(">I", full, head_offset + 8, adjustment)
    return bytes(full)


def main() -> None:
    out_path = pathlib.Path(__file__).resolve().parent / "RcTestBlock.ttf"
    data = build_font()
    out_path.write_bytes(data)
    print(f"Wrote {out_path} ({len(data)} bytes)")


if __name__ == "__main__":
    main()
