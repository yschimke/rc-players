#!/usr/bin/env bash
# Compile and formally verify a single Rattle crate using a local Rattle toolchain
# and checked AnTT logic cache.
#
# Usage:
#   scripts/prove-crate.sh <crate_name> <crate_dir> [--dep <dep_name>...]
#
# Environment variables (with defaults matching the local setup):
#   RATTLE_TOOLCHAIN  (default: /tmp/rattle-toolchain/rattle)
#   RATTLE_UPSTREAM   (default: /tmp/rattle-upstream)
#   RATTLE_PROOF_CACHE (default: /tmp/rattle-proof-cache)
#   RATTLE_BUILD_DIR  (default: /tmp/rattle-build)
#   RATTLE_THREADS    (default: 2)
#   RATTLE_ONLY       (optional: pass --only PREFIX --trial for fast iteration)

set -euo pipefail

if [ "$#" -lt 2 ]; then
  echo "Usage: $0 <crate_name> <crate_dir> [dep_crate...]" >&2
  exit 2
fi

CRATE_NAME=$1
CRATE_DIR=$2
shift 2
DEPS=("$@")

RATTLE_TOOLCHAIN="${RATTLE_TOOLCHAIN:-/tmp/rattle-toolchain/rattle}"
RATTLE_UPSTREAM="${RATTLE_UPSTREAM:-/tmp/rattle-upstream}"
RATTLE_PROOF_CACHE="${RATTLE_PROOF_CACHE:-/tmp/rattle-proof-cache}"
RATTLE_BUILD_DIR="${RATTLE_BUILD_DIR:-/tmp/rattle-build}"
RATTLE_THREADS="${RATTLE_THREADS:-2}"

RATTLE="$RATTLE_TOOLCHAIN/bin/rattle"
STDLIB="$RATTLE_TOOLCHAIN/lib"
OUT="$RATTLE_BUILD_DIR/$CRATE_NAME"
mkdir -p "$OUT" /tmp/rattle-home

run_rattle() {
  env -i PATH=/usr/bin:/bin HOME=/tmp/rattle-home "$RATTLE" "$@"
}

SRC="$CRATE_DIR/src/lib.rt"
if [ ! -f "$SRC" ]; then
  SRC="$CRATE_DIR/src/main.rt"
fi

LOGIC_ARGS=(
  --checked-logic "$RATTLE_PROOF_CACHE/checked_logic"
  --logic-hashes "$RATTLE_PROOF_CACHE/logic.hashes"
)

LIBS=(
  "std:$RATTLE_UPSTREAM/antt/lib/src"
  "native:$RATTLE_UPSTREAM/antt/lib/native/src"
  "collections:$RATTLE_UPSTREAM/antt/port/collections/src"
  "seplogic:$RATTLE_UPSTREAM/antt/port/seplogic/src"
  "RattleIntegers:$RATTLE_UPSTREAM/rattle/logic/semantics/integers/src"
  "RattleTrees:$RATTLE_UPSTREAM/rattle/logic/semantics/trees/src"
  "RattleIeee:$RATTLE_UPSTREAM/rattle/logic/semantics/ieee/src"
  "RattleLanguage:$RATTLE_UPSTREAM/rattle/logic/semantics/language/src"
  "RattleTypeCheck:$RATTLE_UPSTREAM/rattle/logic/guarantees/typecheck/src"
  "RattleMemory:$RATTLE_UPSTREAM/rattle/logic/semantics/memory/src"
  "RattleDenotation:$RATTLE_UPSTREAM/rattle/logic/semantics/denotation/src"
  "RattleMachine:$RATTLE_UPSTREAM/rattle/logic/semantics/machine/src"
  "RattleGuarantees:$RATTLE_UPSTREAM/rattle/logic/guarantees/src"
  "RattleLinuxInputs:$RATTLE_UPSTREAM/rattle/logic/linux/inputs/src"
  "RattleAssembly:$RATTLE_UPSTREAM/rattle/logic/assembly/src"
  "RattleRoutines:$RATTLE_UPSTREAM/rattle/logic/routines/src"
  "RattleCallTable:$RATTLE_PROOF_CACHE/call-table/src"
  "RattleLinux:$RATTLE_UPSTREAM/rattle/logic/linux/calls/src"
  "RattleAssertions:$RATTLE_UPSTREAM/rattle/logic/assertions/src"
  "RattleTriples:$RATTLE_UPSTREAM/rattle/logic/triples/src"
  "RattleOwnership:$RATTLE_UPSTREAM/rattle/logic/ownership/src"
  "RattleSpecs:$RATTLE_UPSTREAM/rattle/logic/specs/src"
  "RattleLinuxSignatures:$RATTLE_UPSTREAM/rattle/logic/linux/signatures/src"
  "RattleDescriptions:$RATTLE_UPSTREAM/rattle/logic/descriptions/src"
  "RattleGenerated:$RATTLE_UPSTREAM/rattle/logic/generated/src"
  "RattleSep:$RATTLE_UPSTREAM/rattle/logic/sep/src"
  "RattleTypes:$RATTLE_UPSTREAM/rattle/logic/types/src"
  "RattleContracts:$RATTLE_UPSTREAM/rattle/logic/contracts/src"
  "RattleStatements:$RATTLE_UPSTREAM/rattle/logic/statements/src"
  "RattleCoroutines:$RATTLE_UPSTREAM/rattle/logic/coroutines/src"
  "RattleTyping:$RATTLE_UPSTREAM/rattle/logic/typing/src"
  "RattleFutures:$RATTLE_UPSTREAM/rattle/logic/futures/src"
  "RattleGlue:$RATTLE_UPSTREAM/rattle/logic/glue/src"
  "reals:$RATTLE_UPSTREAM/antt/lib/reals/src"
  "RattleFloats:$RATTLE_UPSTREAM/rattle/logic/floats/src"
  "RattleForeign:$RATTLE_UPSTREAM/rattle/logic/foreign/src"
  "RattleSwapping:$RATTLE_UPSTREAM/rattle/logic/swapping/src"
  "text:$RATTLE_UPSTREAM/antt/lib/native-text/src"
  "RattleChecker:$RATTLE_UPSTREAM/rattle/logic/checker/src"
  "RattleLinuxDescriptors:$RATTLE_UPSTREAM/rattle/logic/linux/descriptors/src"
  "RattleReordering:$RATTLE_UPSTREAM/rattle/logic/reordering/src"
)
for item in "${LIBS[@]}"; do
  LOGIC_ARGS+=(--logic "${item%%:*}=${item#*:}")
done

IFACE_DEP_ARGS=()
CONTRACTS_DEP_ARGS=()
LIB_CRATES=()

for d in "${DEPS[@]}"; do
  case "$d" in
    core|os|access|heap|global|alloc|std)
      IFACE_DEP_ARGS+=(--interface "$STDLIB/$d.rti" --codegen-interface "$STDLIB/$d.rtc")
      CONTRACTS_DEP_ARGS+=(--contracts "$RATTLE_PROOF_CACHE/contracts/$d.contracts")
      LIB_CRATES+=("$d")
      ;;
    *)
      IFACE_DEP_ARGS+=(--interface "$RATTLE_BUILD_DIR/$d/$d.rti" --codegen-interface "$RATTLE_BUILD_DIR/$d/$d.rtc")
      CONTRACTS_DEP_ARGS+=(--contracts "$RATTLE_BUILD_DIR/$d/$d.contracts")
      ;;
  esac
done

LIB_CRATES_CSV=$(IFS=,; echo "${LIB_CRATES[*]}")

SPEC_ANTT_ARGS=()
if [ -d "$CRATE_DIR/specs" ]; then
  while IFS= read -r f; do
    rel="${f#$CRATE_DIR/specs/}"
    SPEC_ANTT_ARGS+=(--antt "$rel=$f")
  done < <(find -L "$CRATE_DIR/specs" -name '*.antt' | sort)
fi
if [ -f "$CRATE_DIR/proofs/Impls.antt" ]; then
  SPEC_ANTT_ARGS+=(--antt "../proofs/Impls.antt=$CRATE_DIR/proofs/Impls.antt")
fi

PROOF_ANTT_ARGS=()
if [ -d "$CRATE_DIR/proofs" ]; then
  while IFS= read -r f; do
    rel="${f#$CRATE_DIR/proofs/}"
    PROOF_ANTT_ARGS+=(--antt "$rel=$f")
  done < <(find -L "$CRATE_DIR/proofs" -name '*.antt' | sort)
fi

echo "=== [$CRATE_NAME] 1/4 interface ==="
run_rattle interface \
  --crate-name "$CRATE_NAME" \
  --library-crates "$LIB_CRATES_CSV" \
  --output "$OUT/$CRATE_NAME.rti" \
  --codegen-output "$OUT/$CRATE_NAME.rtc" \
  "${IFACE_DEP_ARGS[@]}" \
  "$SRC"

echo "=== [$CRATE_NAME] 2/4 contracts ==="
rm -rf "$OUT/$CRATE_NAME.contracts.cache"
run_rattle contracts \
  --crate-name "$CRATE_NAME" \
  --library-crates "$LIB_CRATES_CSV" \
  --output "$OUT/$CRATE_NAME.contracts" \
  --threads "$RATTLE_THREADS" \
  --untracked \
  "${LOGIC_ARGS[@]}" \
  "${IFACE_DEP_ARGS[@]}" \
  "${CONTRACTS_DEP_ARGS[@]}" \
  "${SPEC_ANTT_ARGS[@]}" \
  "$SRC"

if [ -n "${RATTLE_ONLY:-}" ]; then
  echo "=== [$CRATE_NAME] 3/4 theorem (trial: --only $RATTLE_ONLY) ==="
  run_rattle theorem \
    --crate-name "$CRATE_NAME" \
    --library-crates "$LIB_CRATES_CSV" \
    --output "$OUT/$CRATE_NAME.theorem" \
    --threads "$RATTLE_THREADS" \
    --untracked \
    --trial \
    --only "$RATTLE_ONLY" \
    "${LOGIC_ARGS[@]}" \
    "${IFACE_DEP_ARGS[@]}" \
    "${CONTRACTS_DEP_ARGS[@]}" \
    --contracts "$OUT/$CRATE_NAME.contracts" \
    "${PROOF_ANTT_ARGS[@]}" \
    "$SRC"
  exit 0
fi

echo "=== [$CRATE_NAME] 3/4 theorem ==="
rm -rf "$OUT/$CRATE_NAME.theorem.cache"
run_rattle theorem \
  --crate-name "$CRATE_NAME" \
  --library-crates "$LIB_CRATES_CSV" \
  --output "$OUT/$CRATE_NAME.theorem" \
  --threads "$RATTLE_THREADS" \
  --untracked \
  "${LOGIC_ARGS[@]}" \
  "${IFACE_DEP_ARGS[@]}" \
  "${CONTRACTS_DEP_ARGS[@]}" \
  --contracts "$OUT/$CRATE_NAME.contracts" \
  "${PROOF_ANTT_ARGS[@]}" \
  "$SRC"

echo "=== [$CRATE_NAME] 4/4 typing ==="
run_rattle typing \
  --crate-name "$CRATE_NAME" \
  --library-crates "$LIB_CRATES_CSV" \
  --output "$OUT/$CRATE_NAME.typed" \
  --threads "$RATTLE_THREADS" \
  --untracked \
  "${LOGIC_ARGS[@]}" \
  "${IFACE_DEP_ARGS[@]}" \
  "${CONTRACTS_DEP_ARGS[@]}" \
  --contracts "$OUT/$CRATE_NAME.contracts" \
  "$OUT/$CRATE_NAME.theorem"

echo "=== [$CRATE_NAME] FORMALLY VERIFIED (contracts + theorem + typing) ==="
