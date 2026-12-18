import Foundation
import Testing

@testable @_spi(Conformance) @_spi(RemoteComposeController) import RcNativePlayerCore

/// Documents that name something they never define, where AndroidX 1.0.0-alpha26 loads the
/// document and the reference leaves the reference inert instead of refusing it.
@Suite struct NativeSwiftUndefinedReferenceTests {
  private typealias Op = NativeSwiftWireOpcode

  /// `CoreDocument.evaluateIntExpression` and `evaluateFloatExpression` override the target only
  /// when the document defines the expression: an action naming one it never defined changes
  /// nothing, and the document still plays (`interactivity_value_string_and_int_actions`).
  @Test func anActionNamingAnUndefinedExpressionChangesNothing() throws {
    let document = Writer()
    document.header(width: 100, height: 100)
    document.text(id: 62, "InitialText")
    document.u8(Op.dataInt).int(64).int(3)
    document.u8(Op.dataFloat).int(66).float(1.5)
    document.u8(Op.runAction)
      .u8(Op.valueStringChangeAction).int(62).int(63)
      .u8(Op.valueIntegerExpressionChangeAction).long(64).long(65)
      .u8(Op.valueFloatExpressionChangeAction).int(66).int(67)
      .u8(Op.containerEnd)
    let values = try NativeSwiftDocumentSession.open(
      data: document.data, toleratingRootlessData: true
    ).probeValues(timeSeconds: 0)
    #expect(values.texts[62] == "InitialText")
    #expect(values.integers[64] == 3)
    #expect(values.floats[66] == 1.5)
  }

  /// An integer action whose expression is declared after it reads that expression when it runs,
  /// as `evaluateIntExpression` looks the id up at run time rather than at load.
  @Test func anIntegerActionReadsAnExpressionDeclaredAfterIt() throws {
    let document = Writer()
    document.header(width: 100, height: 100)
    document.u8(Op.dataInt).int(64).int(3)
    document.u8(Op.dataInt).int(90).int(9)
    document.u8(Op.layoutRoot).int(1)
    document.u8(Op.layoutBox).int(3).int(-1).int(1).int(4)
    document.u8(Op.modifierClick)
      .u8(Op.valueIntegerExpressionChangeAction).long(64).long(65)
      .u8(Op.containerEnd)
    document.u8(Op.containerEnd).u8(Op.containerEnd)
    document.u8(Op.integerExpression).int(65).int(1).int(1).int(90)
    let session = try NativeSwiftDocumentSession.open(data: document.data)
    _ = try session.click(componentID: 3, timeSeconds: 0)
    #expect(try session.probeValues(timeSeconds: 0).integers[64] == 9)
  }

  /// A `MacroCall` is a container, and AndroidX's `nestContainers` leaves one the document never
  /// closes open at the end of the stream rather than refusing it: the call still expands, and
  /// the data before it still loads (`loom_macro_parameter_remapping`).
  @Test func aMacroCallTheDocumentNeverClosesStillLoads() throws {
    let document = Writer()
    document.header(width: 300, height: 300)
    document.u8(Op.dataFloat).int(71).float(88)
    // A definition with its body inline, closed by ContainerEnd, then a call that is not.
    document.u8(Op.macroDefine).int(1).int(1).int(71).int(0)
    document.u8(Op.drawRect).float(0).float(0).float(50).float(50)
    document.u8(Op.containerEnd)
    document.u8(Op.macroCall).int(1).int(1).int(71)
    let values = try NativeSwiftDocumentSession.open(
      data: document.data, toleratingRootlessData: true
    ).probeValues(timeSeconds: 0)
    #expect(values.floats[71] == 88)
  }
}
