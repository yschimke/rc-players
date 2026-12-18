#!/usr/bin/env bash
# Rebuilds the golds listed in REGENERATED.md with AndroidX's own code.
#
#   regen.sh [work dir]
#
# Needs a JDK (17+), curl and python3. Downloads remote-core / remote-creation-core
# 1.0.0-alpha26 from maven.google.com and the test-harness dependencies from Maven Central,
# compiles ConformanceGoldGeneratorTest (vendored alongside this corpus) with its nested harness
# classes made package-visible, and rewrites the affected gold files in place.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
conf="$(cd "$here/.." && pwd)"
remote="$(cd "$conf/../.." && pwd)"
work="${1:-$(mktemp -d)}"
mkdir -p "$work/lib" "$work/src/androidx/compose/remote/creation/json" "$work/out"

fetch() { [ -s "$work/lib/$2" ] || curl -sSfL -o "$work/lib/$2" "$1/$2"; }
G=https://maven.google.com/androidx/compose/remote
C=https://repo1.maven.org/maven2
fetch $G/remote-core/1.0.0-alpha26 remote-core-1.0.0-alpha26.jar
fetch $G/remote-creation-core/1.0.0-alpha26 remote-creation-core-1.0.0-alpha26.jar
fetch $C/org/json/json/20250517 json-20250517.jar
fetch $C/org/jspecify/jspecify/1.0.0 jspecify-1.0.0.jar
fetch $C/junit/junit/4.13.2 junit-4.13.2.jar
fetch $C/org/hamcrest/hamcrest-core/1.3 hamcrest-core-1.3.jar
fetch $C/org/jetbrains/kotlin/kotlin-stdlib/2.3.20 kotlin-stdlib-2.3.20.jar
fetch https://dl.google.com/android/maven2/androidx/annotation/annotation-jvm/1.9.1 annotation-jvm-1.9.1.jar

# The generator's harness classes are private nested classes; the only change is their visibility.
gen="$remote/remote-creation-core/src/test/java/androidx/compose/remote/creation/json/ConformanceGoldGeneratorTest.java"
sed -e 's/^    private static class /    static class /' -e 's/^    private static \([A-Za-z]\)/    static \1/' \
  "$gen" > "$work/src/androidx/compose/remote/creation/json/ConformanceGoldGeneratorTest.java"
cp "$here"/src/*.java "$work/src/androidx/compose/remote/creation/json/"
javac -encoding UTF-8 -nowarn -d "$work/out" -cp "$work/lib/*" "$work"/src/androidx/compose/remote/creation/json/*.java

cp="$work/lib/*:$work/out"
# 1. Census of every gold's document as remote-core reads it (before anything is rewritten).
java -cp "$cp" androidx.compose.remote.creation.json.RegenHarness "$conf"/gold/*/*.gold.json 2>/dev/null \
  | grep '^@@J ' | cut -c5- > "$work/census.jsonl"
# 2. Rebuild the §1 documents with RemoteComposeWriter and play them through CoreDocument.
java -cp "$cp" androidx.compose.remote.creation.json.RegenSection1 "$work/section1.json" > "$work/section1.log" 2>&1
# 3. Write the golds.
python3 "$here/regen_golds.py" "$conf" "$work/section1.json" "$work/census.jsonl"
