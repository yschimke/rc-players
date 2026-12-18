import Foundation
import Testing

@testable import RcNativePlayerCore

/// `DrawTextOnPath` glyph placement against `text_on_path_glyph_placement`'s two paths, where the
/// reference draws "ABC" at 24 points along y = 100 and "XYZ" down x = 200.
@Suite struct NativeSwiftTextOnPathTests {
  private static let advance: Float = 24
  private static let lineOffsets: [Float] = [0, advance, 2 * advance]

  private static func line(_ x0: Float, _ y0: Float, _ x1: Float, _ y1: Float)
    -> [NativeSwiftPathElementSnapshot]
  {
    [
      NativeSwiftPathElementSnapshot(kind: NativeSwiftPathCommand.move, values: [x0, y0]),
      NativeSwiftPathElementSnapshot(kind: NativeSwiftPathCommand.line, values: [x1, y1]),
    ]
  }

  /// Along a horizontal path the origins start `hOffset` in and the baseline sits `vOffset` below
  /// it: a negative offset lifts the text above the line.
  @Test func glyphsFollowAHorizontalPath() {
    let layout = NativeSwiftTextOnPath(
      path: Self.line(20, 100, 380, 100), horizontalOffset: 12, verticalOffset: -4)
    let glyphs = layout.glyphs(lineOffsets: Self.lineOffsets)
    #expect(glyphs.map(\.x) == [32, 56, 80])
    #expect(glyphs.allSatisfy { $0.y == 96 && $0.rotationRadians == 0 })
  }

  /// Down a vertical path the baseline turns a quarter clockwise, and a positive `vOffset` moves it
  /// to the path's right in the direction of travel, which is towards smaller x.
  @Test func glyphsTurnOntoAVerticalPath() throws {
    let layout = NativeSwiftTextOnPath(
      path: Self.line(200, 20, 200, 380), horizontalOffset: 10, verticalOffset: 6)
    let glyphs = layout.glyphs(lineOffsets: Self.lineOffsets)
    #expect(glyphs.map(\.y) == [30, 54, 78])
    for glyph in glyphs {
      #expect(abs(glyph.x - 194) < 1e-4)
      #expect(abs(glyph.rotationRadians - .pi / 2) < 1e-6)
    }
  }

  /// A glyph past the end of the path stays at the end, as the reference's measure clamps it, and a
  /// path with no length places nothing.
  @Test func glyphsPastTheEndStayAtTheEnd() {
    let layout = NativeSwiftTextOnPath(
      path: Self.line(0, 0, 30, 0), horizontalOffset: 0, verticalOffset: 0)
    #expect(layout.glyphs(lineOffsets: Self.lineOffsets).map(\.x) == [0, 24, 30])
    let empty = NativeSwiftTextOnPath(
      path: Self.line(5, 5, 5, 5), horizontalOffset: 0, verticalOffset: 0)
    #expect(empty.glyphs(lineOffsets: Self.lineOffsets).isEmpty)
  }
}
