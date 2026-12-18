import Foundation
import Testing

@testable @_spi(Conformance) import RcNativePlayerCore

/// Operations as AndroidX 1.0.0-alpha26's own writer (`RemoteComposeBuffer`) lays them out, from
/// the conformance golds rebuilt with it (`loom_macro_parameter_remapping`,
/// `canvas_draw_bitmap_and_offscreen`, `interactivity_value_string_and_int_actions`).
@Suite struct NativeSwiftAndroidXWriterTests {
  private typealias Op = NativeSwiftWireOpcode

  /// `endPatternDefine` writes the body's length into the `PatternDefine` header and then a
  /// ContainerEnd the length leaves out, closing the definition as a container: that end is the
  /// definition's, not an unmatched one.
  @Test func aPatternDefinitionWithItsLengthIsClosedByAContainerEnd() throws {
    let document = Writer()
    document.header(width: 300, height: 300)
    document.u8(Op.dataFloat).int(42).float(88)
    let size = Writer.nanReference(43)
    document.u8(Op.macroDefine).int(44).int(1).int(43).int(17)
    document.u8(Op.drawRect).float(0).float(0).int(size).int(size)
    document.u8(Op.containerEnd)
    document.u8(Op.macroCall).int(44).int(1).int(42).u8(Op.containerEnd)
    let session = try NativeSwiftDocumentSession.open(
      data: document.data, toleratingRootlessData: true)
    let snapshot = try session.snapshot()
    #expect(try session.probeValues(timeSeconds: 0).floats[42] == 88)
    let rect = snapshot.root.commands.first { $0.kind == NativeSwiftDrawKind.rect }
    #expect(rect?.values == [0, 0, 88, 88])
  }

  /// `DrawBitmapInt`: an integer source rectangle stretched into an integer destination, as
  /// `PaintContext.drawBitmap(int, int...)` draws it.
  @Test func anIntegerBitmapDrawStretchesItsSourceIntoItsDestination() throws {
    let document = Writer()
    document.header(width: 100, height: 100)
    document.u8(Op.dataBitmap).int(7).int(8).int(4).int(4)
    for byte in [0x89, 0x50, 0x4e, 0x47] { document.u8(byte) }
    document.u8(Op.drawBitmapInt).int(7)
    for word in [0, 0, 4, 2, 10, 20, 30, 40, 0] { document.int(word) }
    let snapshot = try NativeSwiftDocumentSession.open(
      data: document.data, toleratingRootlessData: true
    ).snapshot()
    let image = try #require(snapshot.root.commands.first?.image)
    #expect(image.imageID == 7)
    #expect(
      [image.sourceLeft, image.sourceTop, image.sourceRight, image.sourceBottom] == [0, 0, 4, 2])
    #expect(
      [
        image.destinationLeft, image.destinationTop, image.destinationRight,
        image.destinationBottom,
      ] == [10, 20, 30, 40])
    #expect(image.scaleType == NativeSwiftImageScaleType.fillBounds)
  }

  /// `RunActionOperation` is a paint operation and runs on every paint: a host painting one
  /// instant twice runs an accumulating action twice, as the reference harness's two frames do.
  @Test func aRepaintRunsTheRunActionsAgain() throws {
    let document = Writer()
    document.header(width: 100, height: 100)
    document.u8(Op.dataInt).int(44).int(1)
    // IntegerExpression 45 = int 44 + 41.
    document.u8(Op.integerExpression).int(45).int(0b101).int(3).int(44).int(41)
      .int(Writer.integerOperator(NativeSwiftIntegerOperator.add))
    document.u8(Op.layoutRoot).int(1)
    document.u8(Op.layoutCanvas).int(2).int(-1)
    document.u8(Op.drawRect).float(0).float(0).float(1).float(1)
    document.u8(Op.runAction)
      .u8(Op.valueIntegerExpressionChangeAction).long(44).long(45)
      .u8(Op.containerEnd)
    document.u8(Op.containerEnd).u8(Op.containerEnd)
    let session = try NativeSwiftDocumentSession.open(data: document.data)
    _ = try session.snapshot(timeSeconds: 0)
    #expect(session.currentValues().integers[44] == 42)
    // The same instant again without a repaint is the same paint.
    _ = try session.snapshot(timeSeconds: 0)
    #expect(session.currentValues().integers[44] == 42)
    try session.repaint(timeSeconds: 0)
    #expect(try session.probeValues(timeSeconds: 0).integers[44] == 83)
  }
}
