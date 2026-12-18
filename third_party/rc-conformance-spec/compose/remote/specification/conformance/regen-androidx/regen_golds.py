#!/usr/bin/env python3
"""Write the regenerated golds into a conformance corpus.

usage: regen_golds.py <conformance dir> <section1.json from RegenSection1> <census.jsonl from RegenHarness>

* §1 golds: document_base64 and checks come from RegenSection1's output (AndroidX writer +
  remote-core alpha26). The timeline keeps the TS one (one `paint` step, 2 frames) and turns
  `measure` on only where the rebuilt document is a layout document.
* §2: every `ops:*` name a gold asserts is checked against remote-core alpha26's census of that
  gold's own document (class simple names, see RegenHarness.census). A name remote-core does not
  use is replaced by the class remote-core decodes that opcode into. The only such names left
  outside §1 are `AccessibilitySemantics` (opcode 250, class `CoreSemantics`).
"""
import json
import os
import sys

conf, s1_path, census_path = sys.argv[1:4]

# §2: names the corpus asserts that are not remote-core class names, mapped to the class
# remote-core alpha26 decodes the same opcode into. Every entry was confirmed against the census
# of the documents that assert it.
ANDROIDX_NAME = {
    "AccessibilitySemantics": "CoreSemantics",  # opcode 250 ACCESSIBILITY_SEMANTICS
}


def num(v):
    if isinstance(v, float) and v.is_integer():
        return int(v)
    return v


def dump(obj, path):
    with open(path, "w", encoding="utf-8") as f:
        f.write(json.dumps(obj, indent=2, ensure_ascii=False) + "\n")


def find(kind, name):
    for cat in sorted(os.listdir(os.path.join(conf, kind))):
        suffix = ".gold.json" if kind == "gold" else ".json"
        p = os.path.join(conf, kind, cat, name + suffix)
        if os.path.exists(p):
            return p
    raise SystemExit("no %s for %s" % (kind, name))


CHECK_IDS = {
    "expr_rpn_comprehensive_float_operators": ["expr_partial", "expr_val"],
    "interactivity_value_string_and_int_actions": ["txt_check", "int_check"],
    "wire_id_lookup_table": ["txt_check", "val_check"],
    "wire_component_value_and_custom_layout": ["val_check", "component_width"],
}

section1 = json.load(open(s1_path))
census = {}
for line in open(census_path):
    r = json.loads(line)
    census[r["name"]] = r

changed = []
for r in section1:
    name = r["name"]
    if "error" in r:
        raise SystemExit("%s did not play on AndroidX: %s" % (name, r["error"]))
    gp = find("gold", name)
    g = json.load(open(gp))
    old_checks = g["checks"]
    g["document_base64"] = r["document_base64"]
    g["timeline"] = [{"id": "initial", "kind": "paint", "frames": 2, "measure": bool(r["measure"])}]
    checks = []
    if r["ops"]:
        missing = [o for o in r["ops"] if o not in r["census"]]
        if missing:
            raise SystemExit("%s: %s not in AndroidX census" % (name, missing))
        checks.append({"id": "ops_present", "at": "initial", "probe": "ops", "channel": "present",
                       "expect": r["ops"]})
    ids = CHECK_IDS.get(name)
    old_value_ids = [c["id"] for c in old_checks if c.get("probe") != "ops"]
    for i, v in enumerate(r["values"]):
        if not v.get("written"):
            raise SystemExit("%s: %s %s never written" % (name, v["probe"], v["target"]))
        cid = ids[i] if ids else (old_value_ids[i] if i < len(old_value_ids) else "val_check_%d" % i)
        c = {"id": cid, "at": "initial", "probe": v["probe"], "target": v["target"],
             "expect": num(v["expect"])}
        if "tolerance" in v:
            c["tolerance"] = num(v["tolerance"])
        checks.append(c)
    g["checks"] = checks
    dump(g, gp)
    # The authoring JSON beside it lists the operations the gold is about.
    tp = find("tests", name)
    t = json.load(open(tp))
    if "operations" in t:
        t["operations"] = r["ops"] or ["Header"]
        dump(t, tp)
    changed.append(name)

# §2 across the whole corpus.
renamed = []
for cat in sorted(os.listdir(os.path.join(conf, "gold"))):
    for fn in sorted(os.listdir(os.path.join(conf, "gold", cat))):
        gp = os.path.join(conf, "gold", cat, fn)
        g = json.load(open(gp))
        name = g["name"]
        if name in changed:
            continue
        cen = census.get(name, {}).get("census", {})
        dirty = False
        for c in g["checks"]:
            if c.get("probe") != "ops" or c.get("channel") not in ("present", "absent", "counts"):
                continue
            e = c["expect"]
            if isinstance(e, list):
                new = [ANDROIDX_NAME.get(n, n) for n in e]
            else:
                new = {ANDROIDX_NAME.get(k, k): v for k, v in e.items()}
            if new != e:
                for old in (e if isinstance(e, list) else e.keys()):
                    if old in ANDROIDX_NAME:
                        if ANDROIDX_NAME[old] not in cen:
                            raise SystemExit("%s: %s not in AndroidX census" % (name, ANDROIDX_NAME[old]))
                        renamed.append((name, old, ANDROIDX_NAME[old]))
                c["expect"] = new
                dirty = True
        if dirty:
            dump(g, gp)
            tp = find("tests", name)
            t = json.load(open(tp))
            if "operations" in t:
                t["operations"] = [ANDROIDX_NAME.get(n, n) for n in t["operations"]]
                dump(t, tp)

print("section 1 rebuilt:", len(changed))
print("section 2 renamed:", len(renamed))
for n in renamed:
    print("  %s: %s -> %s" % n)
