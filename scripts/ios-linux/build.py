#!/usr/bin/env python3
"""Builds the Swift test suites into iOS apps on Linux, with the folder that prepare.sh makes ("the kit") and nothing of Apple's.

  build.py testing KIT SWIFT_TESTING LIBCXX     Swift Testing itself, into KIT/testing; prepare.sh runs it. SWIFT_TESTING: its sources;
                                                LIBCXX: ios-lab's build folder, for the C++ headers
  build.py suites KIT OUT [SUITE...]            OUT/apps/SUITE.app
"""
import importlib.util
import pathlib
import plistlib
import shutil
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor

ROOT = pathlib.Path(__file__).resolve().parents[2]
KIT, OUT = pathlib.Path(sys.argv[2]).resolve(), None
RUNNER, SDK, SWIFT, TOOLS, TESTING = KIT / "runner", KIT / "sdk", KIT / "swift", KIT / "toolchain", KIT / "testing"
LLVM = pathlib.Path("/usr/lib/llvm-18/bin")
# A device's, not a simulator's: ios-lab's modules are built for it.
TARGET = "arm64-apple-ios18.0"


def compiler(out):
    return [TOOLS / "bin/swift-frontend", "-frontend", "-c", "-target", TARGET, "-wmo", "-enable-objc-interop", "-enable-cross-import-overlays",
            "-sdk", SDK, "-Isystem", SDK / "include", "-resource-dir", SWIFT / "resource", "-plugin-path", TOOLS / "lib/swift/host/plugins",
            "-module-cache-path", out / "cache", "-I", SWIFT / "modules", "-I", SWIFT / "client", "-I", out, "-I", TESTING, "-I", SWIFT / "shims",
            "-runtime-compatibility-version", "none", "-disable-autolinking-runtime-compatibility-dynamic-replacements",
            "-disable-autolinking-runtime-compatibility-concurrency", "-parse-as-library", "-suppress-warnings", "-g",
            "-Xcc", "-I", "-Xcc", TESTING / "internals", "-I", TESTING / "internals"]


def run(command, what):
    result = subprocess.run([str(x) for x in command], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    if result.returncode:
        errors = [line for line in result.stdout.splitlines() if "error:" in line]
        raise SystemExit(f"{what} failed\n" + "\n".join(errors[:40] or result.stdout.splitlines()[-30:]))


def swift(out, module, sources, flags):
    run([*compiler(out), "-module-name", module, *flags, "-emit-module-path", out / f"{module}.swiftmodule", "-o", out / f"{module}.o", *sorted(sources)], module)
    print("compiled", module, flush=True)
    return out / f"{module}.o"


def swift_files(folder):
    return [p for p in folder.rglob("*.swift") if ".docc" not in str(p) and p.name not in SKIP]


def symbols(path, *flags):
    text = subprocess.run([LLVM / "llvm-nm", *flags, path], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True).stdout
    return {line.split()[-1] for line in text.splitlines() if line.strip()}


def clang(target, *args):
    return [TOOLS / "bin/clang", "-target", target, "-O1", "-isysroot", SDK, *args]


def testing(sources, libcxx):
    """Swift Testing as its CMake files build it for iOS, less what the SDK or the runner has nothing for."""
    shutil.rmtree(TESTING, ignore_errors=True)
    TESTING.mkdir()
    internals = sources / "Sources/_TestingInternals"
    shutil.copytree(internals / "include", TESTING / "internals")
    spec = importlib.util.spec_from_file_location("ios_lab", libcxx.parent / "build.py")
    lab = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(lab)
    version = ['-DSWT_TESTING_LIBRARY_VERSION="6.2.4"', f'-DSWT_TARGET_TRIPLE="{TARGET}"']
    for p in sorted(internals.glob("*.cpp")):
        run(clang(TARGET, *lab.cxx_flags("c++20"), "-fno-exceptions", "-fno-rtti", "-fblocks", "-isystem", SDK / "include",
                  "-I", internals / "include", *version, "-c", p, "-o", TESTING / f"{p.stem}.o"), p.name)
    flags = ["-swift-version", "6", "-O", "-package-name", "swift-testing", *[x for d in version for x in ("-Xcc", d)]]
    for name in ("SWT_TARGET_OS_APPLE", "SWT_NO_EXIT_TESTS", "SWT_NO_PROCESS_SPAWNING", "SWT_NO_LIBRARY_MACRO_PLUGINS", "SWT_NO_FOUNDATION_FILE_COORDINATION",
                 "SWT_NO_MACH_PORTS", "SWT_NO_FILE_CLONING"):
        flags += ["-D", name]
    for name, first in {"_mangledTypeNameAPI": "14.0", "_uttypesAPI": "14.0", "_backtraceAsyncAPI": "15.0", "_clockAPI": "16.0", "_regexAPI": "16.0",
                        "_swiftVersionAPI": "16.0", "_typedThrowsAPI": "18.0", "_distantFuture": "99.0"}.items():
        flags += ["-define-availability", f"{name}:iOS {first}"]
    for name in ("ExistentialAny", "InternalImportsByDefault", "MemberImportVisibility", "InferIsolatedConformances"):
        flags += ["-enable-upcoming-feature", name]
    for name in ("AccessLevelOnImport", "AllowUnsafeAttribute"):
        flags += ["-enable-experimental-feature", name]
    for name, folder in (("_TestDiscovery", "_TestDiscovery"), ("Testing", "Testing"), ("_Testing_Foundation", "Overlays/_Testing_Foundation")):
        if name == "_Testing_Foundation":
            shutil.copytree(sources / "Sources/Testing/Testing.swiftcrossimport", TESTING / "Testing.swiftcrossimport")
        swift(TESTING, name, swift_files(sources / "Sources" / folder), flags)
    shutil.rmtree(TESTING / "cache")


# It measures speed, and only when asked to.
SKIP = {"NativeSwiftBenchmark.swift"}
# As Package.swift has them, each after those that it imports.
LIBRARIES = {"RcNumerics": (), "RcPlayerAppleFonts": (), "RcWireOperations": (), "RcNativePlayerCore": ("RcNumerics",),
             "RcNativePlayerUIKit": ("RcNativePlayerCore", "RcPlayerAppleFonts"), "RcCreation": ("RcWireOperations", "RcNumerics"),
             "RcComposePlayerSwiftUI": ("RcNativePlayerUIKit",), "RcNativePlayerTestDocuments": ("RcNativePlayerCore",)}
SUITES = {"RcNativePlayerCoreTests": ["RcNumerics", "RcNativePlayerCore"],
          "RcComposePlayerSwiftUITests": ["RcNumerics", "RcPlayerAppleFonts", "RcNativePlayerCore", "RcNativePlayerUIKit", "RcComposePlayerSwiftUI",
                                          "RcNativePlayerTestDocuments"],
          "RcNativePlayerUIKitTests": ["RcNumerics", "RcPlayerAppleFonts", "RcWireOperations", "RcNativePlayerCore", "RcNativePlayerUIKit", "RcCreation",
                                       "RcNativePlayerTestDocuments"]}
# The tests have no app of their own: this one runs them and ends with their result.
LAUNCHER = """import Testing
import UIKit

@main final class Launcher: UIResponder, UIApplicationDelegate {
  func application(_ application: UIApplication, didFinishLaunchingWithOptions options: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
    Task.detached { await Testing.__swiftPMEntryPoint() as Never }
    return true
  }
}
"""
BUNDLE = """import Foundation

extension Foundation.Bundle { static var module: Bundle { .main } }
"""
# What ios-lab's SDK lacks in Swift, by the module that needs it.
MISSING = {"RcNativePlayerUIKit": """import CoreGraphics
import QuartzCore
import UIKit

extension CGColorSpace: @unchecked @retroactive Sendable {}
extension CGImage: @unchecked @retroactive Sendable {}
extension CGPath {
  func normalized(using rule: CGPathFillRule = .winding) -> CGPath {
    CGPathCreateCopyByNormalizing(self, rule == .evenOdd)
  }
}
extension CAFrameRateRange {
  static var `default`: CAFrameRateRange { CAFrameRateRange(minimum: 0, maximum: 0, preferred: 0) }
}
extension UIAccessibilityTraits {
  static var toggleButton: UIAccessibilityTraits { UIAccessibilityTraits(rawValue: 1 << 53) }
}
"""}


def flags():
    return ["-swift-version", "6", "-Onone", "-enable-testing", "-D", "DEBUG", "-D", "SWIFT_PACKAGE", "-D", "RemoteState", "-package-name", "rc",
            "-Xcc", "-I", "-Xcc", OUT / "c", "-I", OUT / "c"]


def generated(name, text):
    path = OUT / "generated" / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text)
    return path


def library(name):
    folder = ROOT / ("Tests" if name == "RcNativePlayerTestDocuments" else "Sources") / name
    more = [generated(f"{name}/Missing.swift", MISSING[name])] if name in MISSING else []
    return swift(OUT, name, [*swift_files(folder), *more], flags())


def app(suite):
    folder = ROOT / "Tests" / suite
    own = [generated(f"{suite}/Launcher.swift", LAUNCHER), generated(f"{suite}/Bundle.swift", BUNDLE)]
    objects = [swift(OUT, suite, [*swift_files(folder), *own], flags()), *(OUT / f"{n}.o" for n in SUITES[suite]), *sorted(TESTING.glob("*.o"))]
    if "RcCreation" in SUITES[suite]:
        objects.append(OUT / "RcSwiftRuntime.o")
    stage = OUT / "apps" / f"{suite}.app"
    stage.mkdir(parents=True)
    wanted = set().union(*(symbols(o, "--undefined-only") for o in objects))
    parts = [p.with_suffix(".tbd") for p in sorted(RUNNER.glob("ApksimKit-*.dylib")) if symbols(p, "--defined-only", "--extern-only") & wanted]
    run([LLVM / "ld64.lld", "-arch", "arm64", "-platform_version", "ios", "15.0", "17.0", "-ObjC", "-fixup_chains", "-F", RUNNER / "javascriptcore",
         "-o", stage / suite, "-e", "_main", "-rpath", "@executable_path/Frameworks", *objects, *parts, RUNNER / "libc++.1.dylib",
         "-L", RUNNER / "swift/lib", "-F", SWIFT / "frameworks", RUNNER / "sdk.tbd"], f"linking {suite}")
    with (stage / "Info.plist").open("wb") as f:
        plistlib.dump({"CFBundleExecutable": suite, "CFBundleName": suite, "CFBundleIdentifier": f"ee.schimke.{suite}", "CFBundlePackageType": "APPL",
                       "MinimumOSVersion": "15.0", "CFBundleShortVersionString": "1.0", "CFBundleVersion": "1", "UILaunchScreen": {}}, f)
    if (folder / "Fixtures").is_dir():
        shutil.copytree(folder / "Fixtures", stage / "Fixtures")
    print("built", stage, flush=True)


def suites(wanted):
    shutil.rmtree(OUT, ignore_errors=True)
    (OUT / "c").mkdir(parents=True)
    runtime = ROOT / "Sources/RcSwiftRuntime"
    shutil.copy(runtime / "include/RcSwiftRuntime.h", OUT / "c")
    (OUT / "c/module.modulemap").write_text('module RcSwiftRuntime { header "RcSwiftRuntime.h" export * }\n')
    run(clang(TARGET, "-isystem", SDK / "include", "-I", OUT / "c", "-c", runtime / "RcSwiftRuntime.c", "-o", OUT / "RcSwiftRuntime.o"), "RcSwiftRuntime")
    needed, pending = {n for s in wanted for n in SUITES[s]}, {}
    with ThreadPoolExecutor(4) as pool:
        for name, imports in LIBRARIES.items():
            if name in needed:
                pending[name] = pool.submit(lambda name=name, after=[pending[x] for x in imports]: ([f.result() for f in after], library(name)))
        for f in pending.values():
            f.result()
        list(pool.map(app, wanted))


if sys.argv[1] == "testing":
    testing(pathlib.Path(sys.argv[3]).resolve(), pathlib.Path(sys.argv[4]).resolve())
else:
    OUT = pathlib.Path(sys.argv[3]).resolve()
    suites(sys.argv[4:] or list(SUITES))
