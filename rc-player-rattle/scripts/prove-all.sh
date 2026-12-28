#!/usr/bin/env bash
# Formally verifies all proved Rattle crates (`rc_wire`, `rc_eval`, `rc_raster`)
# through the full Rattle verification pipeline (`interface` -> `contracts` ->
# `theorem` -> `typing`), and then runs a negative proof test confirming that
# `rattle theorem` rejects a deliberately injected off-by-one bug.
#
# Usage:
#   rc-player-rattle/scripts/prove-all.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

echo ">>> Verifying rc_wire (contracts + theorem + typing)..."
bash "$SCRIPT_DIR/prove-crate.sh" rc_wire "$ROOT_DIR/crates/rc_wire" core

echo ">>> Verifying rc_eval (contracts + theorem + typing)..."
bash "$SCRIPT_DIR/prove-crate.sh" rc_eval "$ROOT_DIR/crates/rc_eval" core rc_wire

echo ">>> Verifying rc_raster (contracts + theorem + typing)..."
bash "$SCRIPT_DIR/prove-crate.sh" rc_raster "$ROOT_DIR/crates/rc_raster" \
  core os access heap global alloc std rc_wire rc_eval

echo ">>> Running negative proof test (mutating WireCursor::read_u32_be offset +4 -> +3)..."
NEG_DIR="/tmp/rattle-neg-test"
NEG_BUILD="/tmp/rattle-neg-build"
rm -rf "$NEG_DIR" "$NEG_BUILD"
cp -R "$ROOT_DIR/crates/rc_wire" "$NEG_DIR"
sed -i 's/self.offset = self.offset + 4;/self.offset = self.offset + 3;/' "$NEG_DIR/src/lib.rt"

set +e
RATTLE_BUILD_DIR="$NEG_BUILD" RATTLE_ONLY="WireCursor::read_u32_be" \
  bash "$SCRIPT_DIR/prove-crate.sh" rc_wire "$NEG_DIR" core >/tmp/rattle-neg-test.log 2>&1
NEG_EXIT=$?
set -e

rm -rf "$NEG_DIR" "$NEG_BUILD"
if [ "$NEG_EXIT" -eq 0 ]; then
  echo "ERROR: negative proof test unexpectedly succeeded! Proof checker did not reject bug." >&2
  exit 1
fi
echo "=== [negative test] PASS: rattle theorem rejected injected off-by-one bug (exit $NEG_EXIT) ==="
echo "=== ALL FORMAL VERIFICATION CHECKS PASSED ==="
