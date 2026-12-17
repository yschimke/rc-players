import Foundation
import Testing

@testable import RcNativePlayerCore

struct DiagStackProbeTests {
  private typealias Op = NativeSwiftWireOpcode

  private static func document(boxes: Int) -> Data {
    let writer = Writer()
    writer.header(width: 400, height: 400)
    writer.u8(Op.layoutRoot).int(1)
    for index in 0..<boxes {
      writer.u8(Op.layoutBox).int(10 + index).int(-1).int(1).int(1)
      writer.u8(Op.modifierPadding).float(1).float(1).float(1).float(1)
      writer.u8(Op.layoutContent).int(-1)
    }
    for _ in 0..<boxes { writer.u8(Op.containerEnd).u8(Op.containerEnd) }
    writer.u8(Op.containerEnd)
    return writer.data
  }

  @Test func probe() throws {
    for boxes in [1, 5, 10, 20, 40] {
      let data = Self.document(boxes: boxes)
      final class Outcome: @unchecked Sendable {
        var text = "never finished"
        let done = DispatchSemaphore(value: 0)
      }
      let outcome = Outcome()
      let thread = Thread {
        var top = 0
        let start = withUnsafeMutablePointer(to: &top) { UInt(bitPattern: $0) }
        diagLowestStack = .max
        let began = Date()
        do {
          _ = try NativeSwiftDocumentSession.open(data: data).snapshot()
          outcome.text = "boxes \(boxes): \(start &- diagLowestStack) bytes in \(Date().timeIntervalSince(began))s"
        } catch {
          outcome.text = "boxes \(boxes): error \(error)"
        }
        outcome.done.signal()
      }
      thread.stackSize = 16 << 20
      thread.start()
      _ = outcome.done.wait(timeout: .now() + 60)
      print("DIAG", outcome.text)
    }
  }
}
