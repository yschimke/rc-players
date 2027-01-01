#!/usr/bin/env bash
# Builds what scripts/check-native-swift-ios-tests-linux.sh needs into a folder that CI caches: ios-lab's runner, SDK and Swift
# libraries, and the compiler.
#
#   scripts/ios-linux/prepare.sh DESTINATION
#
# Needs an arm64 Linux machine with packages.txt installed.
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
destination=$1
. "$here/versions.env"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

git init -q "$work/lab"
git -C "$work/lab" fetch -q --depth 1 "$IOS_LAB_REPOSITORY" "$IOS_LAB_COMMIT"
git -C "$work/lab" checkout -q FETCH_HEAD
git -C "$work/lab" apply "$here/patches/ios-lab.patch"
lab="$work/lab/experimental/ios-linux-macho"
# The frameworks need nothing of Swift's, which keeps little more than one core busy.
python3 "$lab/build.py" cxx
python3 "$lab/build.py" host frameworks javascriptcore &
frameworks=$!
python3 "$lab/swift/build.py"
wait "$frameworks"

curl -fsSL --retry 3 -o "$work/testing.tar.gz" \
  "https://codeload.github.com/swiftlang/swift-testing/tar.gz/refs/tags/$SWIFT_TESTING_TAG"
echo "$SWIFT_TESTING_SHA256  $work/testing.tar.gz" | sha256sum --check --quiet
mkdir "$work/testing"
tar -xzf "$work/testing.tar.gz" -C "$work/testing" --strip-components 1
patch -s -d "$work/testing" -p1 < "$here/patches/swift-testing.patch"

rm -rf "$destination"
mkdir -p "$destination"/{runner/swift,swift,swift/resource,toolchain/bin,toolchain/lib/swift/linux}
build="$lab/build"
from="$build/swift/from"
cp "$build"/apksim-ios-linux "$build"/*.dylib "$build"/*.tbd "$destination/runner/"
cp -r "$build/javascriptcore" "$destination/runner/"
cp -r "$build/swift/lib" "$destination/runner/swift/"
cp -r "$lab/sdk" "$destination/sdk"
cp -r "$build"/swift/{modules,client,frameworks} "$destination/swift/"
cp -r "$from/swift-src/stdlib/public/SwiftShims" "$destination/swift/shims"
cp -r "$build/swift/resource/apinotes" "$destination/swift/resource/"
ln -s ../shims/swift/shims "$destination/swift/resource/shims"
ln -s ../../toolchain/lib/swift/clang "$destination/swift/resource/clang"
usr="$from/toolchain/usr"
cp "$usr/bin/swift-frontend" "$destination/toolchain/bin/"
cp -L "$usr/bin/clang" "$destination/toolchain/bin/"
cp -r "$usr/lib/clang" "$destination/toolchain/lib/"
cp -r "$usr"/lib/swift/{clang,host} "$destination/toolchain/lib/swift/"
cp "$usr"/lib/swift/linux/*.so "$destination/toolchain/lib/swift/linux/"
python3 "$here/build.py" testing "$destination" "$work/testing" "$build"
# What is kept of ios-lab, Swift and Swift Testing is under these.
mkdir "$destination/licenses"
cp "$work/lab/LICENSE" "$destination/licenses/ios-lab.txt"
cp "$work/testing/LICENSE.txt" "$destination/licenses/swift-testing.txt"
du -sh "$destination"
