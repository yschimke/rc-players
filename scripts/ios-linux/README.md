# iOS tests on Linux

Builds `RcNativePlayerCoreTests`, `RcNativePlayerUIKitTests` and `RcComposePlayerSwiftUITests` for iOS and runs them on arm64 Linux, in
[ios-lab](https://github.com/aglose/apksim-ios-lab) (`experimental/ios-linux-macho`): an open-source loader for iOS apps with its own UIKit,
Core Graphics and SwiftUI. Nothing of Apple's is used, neither to build nor to run. `scripts/check-native-swift-ios-tests.sh` runs the same
suites on Apple's simulator.

On Ubuntu 24.04, arm64:

```sh
scripts/ios-linux/install-packages.sh
scripts/ios-linux/prepare.sh build/ios-linux-kit            # once: about 20 minutes, and several GB of /tmp while it runs
scripts/ios-linux/build.py suites build/ios-linux-kit build/ios-linux
scripts/ios-linux/run.sh build/ios-linux-kit build/ios-linux
```

`build.py suites KIT OUT SUITE` builds one suite, and each leaves its log in `build/ios-linux/SUITE.log`. The tests read some fixtures by the
path of their source, so run them where they were built.

CI caches the kit under a key made of `versions.env`, `packages.txt`, `prepare.sh`, `build.py` and `patches/`.

## What a failure means

The drawing is ios-lab's, not Apple's. If a test fails here and passes on Apple's simulator, ios-lab is at fault: fix it there, and add the fix
to `patches/ios-lab.patch` until it is merged. A test that fails on both is the player's.

The compiler is the one of ios-lab's libraries, Swift 6.2.4, which is older than the one in `swift-container.sh`. It can give up on a long
expression that the newer one type-checks ("unable to type-check this expression in reasonable time"): split the expression.

## patches/

- `ios-lab.patch`: upstream pull requests [37](https://github.com/aglose/apksim-ios-lab/pull/37),
  [40](https://github.com/aglose/apksim-ios-lab/pull/40), [41](https://github.com/aglose/apksim-ios-lab/pull/41),
  [42](https://github.com/aglose/apksim-ios-lab/pull/42), [43](https://github.com/aglose/apksim-ios-lab/pull/43) and
  [44](https://github.com/aglose/apksim-ios-lab/pull/44), and headers that Swift 6 code needs: `Sendable` on `URLSession` and the locks, and
  constants declared as such. Drop a part when `IOS_LAB_COMMIT` has it.
- `swift-testing.patch`: declarations that ios-lab's SDK lacks, and its exit tests turned off.
