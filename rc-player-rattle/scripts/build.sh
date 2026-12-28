#!/usr/bin/env bash
# Compiles and links the native x86-64 Linux ELF binary for rc-player-rattle.
#
# Usage:
#   rc-player-rattle/scripts/build.sh [output_binary]
#
# Environment:
#   RATTLE_HOME  Path to unpacked Rattle toolchain (default: /tmp/rattle-toolchain/rattle)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

RATTLE_HOME="${RATTLE_HOME:-/tmp/rattle-toolchain/rattle}"
RATTLE_BIN="$RATTLE_HOME/bin/rattle"
STDLIB="$RATTLE_HOME/lib"
OUT_BIN="${1:-/tmp/rattle-build/rc-player-rattle}"

if [[ ! -x "$RATTLE_BIN" ]]; then
  echo "error: Rattle binary not found at $RATTLE_BIN" >&2
  exit 1
fi

mkdir -p "$(dirname "$OUT_BIN")" /tmp/rattle-home

env -i PATH=/usr/bin:/bin HOME=/tmp/rattle-home \
  "$RATTLE_BIN" build --unproved \
  --crate-name rc_player \
  --output "$OUT_BIN" \
  "core=$STDLIB/core.rti" \
  "os=$STDLIB/os.rti,core" \
  "access=$STDLIB/access.rti,core,os" \
  "heap=$STDLIB/heap.rti,core,os" \
  "global=$STDLIB/global.rti,core,os,heap" \
  "alloc=$STDLIB/alloc.rti,core,os,heap,global" \
  "std=$STDLIB/std.rti,core,os,access,heap,global,alloc" \
  "rc_wire=$ROOT_DIR/crates/rc_wire/src/lib.rt,core" \
  "rc_eval=$ROOT_DIR/crates/rc_eval/src/lib.rt,core,rc_wire" \
  "rc_raster=$ROOT_DIR/crates/rc_raster/src/lib.rt,core,os,access,heap,global,alloc,std,rc_wire,rc_eval" \
  "rc_player=$ROOT_DIR/crates/rc_player/src/main.rt,core,os,access,heap,global,alloc,std,rc_wire,rc_eval,rc_raster"

chmod +x "$OUT_BIN"
echo "Built native binary: $OUT_BIN"
