import Foundation
import Testing

@testable import RcNativePlayerCore

/// A snapshot resolves the component tree recursively, one `resolve` per level. A secondary thread
/// has 512 KiB of stack on Apple platforms, and Swift concurrency's threads (where swift-testing
/// runs every test, and where a host may well take a snapshot) are no bigger, so a document a few
/// dozen levels deep has to resolve within that even in an unoptimized build. When `resolve`
/// built the snapshot inline, each level took about 24 KiB there, and a 22-level list of Apple
/// controls (`RemoteAppleUITests.disabledControlsTakeNoTaps`) overflowed it on macOS.
struct NativeSwiftDeepTreeSnapshotTests {
  private typealias Op = NativeSwiftWireOpcode

  /// The stack a secondary thread gets on Apple platforms.
  private static let secondaryThreadStackBytes = 512 << 10

  /// Nested boxes; each is a box and its content node, so two levels of the tree.
  private static let boxCount = 20

  /// A root holding `boxCount` boxes, each inside the last.
  private static func deeplyNestedDocument() -> Data {
    let writer = Writer()
    writer.header(width: 400, height: 400)
    writer.u8(Op.layoutRoot).int(1)
    for index in 0..<boxCount {
      writer.u8(Op.layoutBox).int(10 + index).int(-1).int(1).int(1)
      writer.u8(Op.modifierPadding).float(1).float(1).float(1).float(1)
      writer.u8(Op.layoutContent).int(-1)
    }
    for _ in 0..<boxCount {
      writer.u8(Op.containerEnd).u8(Op.containerEnd)
    }
    writer.u8(Op.containerEnd)
    return writer.data
  }

  private static func depth(of node: NativeSwiftNodeSnapshot) -> Int {
    1 + (node.children.map(depth(of:)).max() ?? 0)
  }

  /// The node with `componentID`, visiting each node once. (`node(withComponentID:)` evaluates
  /// its lazy search twice a level, which is exponential in a tree this deep.)
  private static func node(
    withComponentID componentID: Int, in root: NativeSwiftNodeSnapshot
  ) -> NativeSwiftNodeSnapshot? {
    var pending = [root]
    while let node = pending.popLast() {
      if node.componentID == componentID { return node }
      pending.append(contentsOf: node.children)
    }
    return nil
  }

  /// How long the resolving thread may take before the test fails rather than waits on.
  private static let timeout: DispatchTimeInterval = .seconds(60)

  @Test func aDeepTreeResolvesOnASecondaryThreadsStack() throws {
    let data = Self.deeplyNestedDocument()
    #if canImport(Darwin)
      // Apple platforms give a secondary thread, and Swift concurrency's threads, 512 KiB; resolve
      // on exactly that. An overflow crashes the test process, which is the failure.
      final class Outcome: @unchecked Sendable {
        var depth: Int?
        var error: (any Error)?
        let done = DispatchSemaphore(value: 0)
      }
      let outcome = Outcome()
      let thread = Thread {
        do {
          let snapshot = try NativeSwiftDocumentSession.open(data: data).snapshot()
          outcome.depth = Self.depth(of: snapshot.root)
        } catch {
          outcome.error = error
        }
        outcome.done.signal()
      }
      thread.stackSize = Self.secondaryThreadStackBytes
      thread.start()
      // Timed, so a thread that never finishes fails the test instead of hanging the run.
      let finished = outcome.done.wait(timeout: .now() + Self.timeout) == .success
      try #require(finished, "the snapshot did not finish within \(Self.timeout)")
      #expect(outcome.error == nil, "\(String(describing: outcome.error))")
      let depth = outcome.depth
    #else
      // Elsewhere the threads' stacks are larger and a sized Foundation thread is not a faithful
      // stand-in, so this checks only that the tree resolves whole.
      let depth: Int? = Self.depth(
        of: try NativeSwiftDocumentSession.open(data: data).snapshot().root)
    #endif

    let innermost = try #require(
      Self.node(
        withComponentID: 10 + Self.boxCount - 1,
        in: try NativeSwiftDocumentSession.open(data: data).snapshot().root))
    #expect(innermost.kind == .box)
    #expect((depth ?? 0) >= 2 * Self.boxCount)
  }
}
