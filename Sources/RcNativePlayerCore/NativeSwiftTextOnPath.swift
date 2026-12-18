import Foundation

/// One glyph `DrawTextOnPath` places: where its origin goes and which way its baseline runs.
public struct NativeSwiftPathGlyph: Sendable, Equatable {
  /// The x the glyph's origin, the left end of its baseline, moves to.
  public let x: Float
  /// The y the glyph's origin moves to.
  public let y: Float
  /// The baseline's direction, the path's tangent at the glyph: radians clockwise from the x axis
  /// in y-down coordinates, as `CGContext.rotate(by:)` takes it.
  public let rotationRadians: Float
}

/// The layout of one `DrawTextOnPath`'s string along its path.
///
/// AndroidX `DrawTextOnPath.paint` calls `Canvas.drawTextOnPath(text, path, hOffset, vOffset)`.
/// Android's renderer (`SkiaCanvas::drawLayoutOnPath`) measures the path's first contour and moves
/// each glyph rigidly: its origin to the point `hOffset` plus the glyph's own x along the contour,
/// rotated onto the tangent there, then `vOffset` along the normal. Hosts typeset and draw; the
/// places are decided here.
public struct NativeSwiftTextOnPath: Sendable {
  private let measure: NativeSwiftPathMeasure
  /// The distance along the path the string starts at.
  public let horizontalOffset: Float
  /// The distance from the path the baseline sits at, positive below a left-to-right path.
  public let verticalOffset: Float

  /// The layout of a `NativeSwiftDrawKind.textOnPath` command, whose values are the horizontal
  /// then the vertical offset. Nil for any other command.
  public init?(drawing command: NativeSwiftDrawCommandSnapshot) {
    guard command.kind == NativeSwiftDrawKind.textOnPath else { return nil }
    self.init(
      path: command.path, horizontalOffset: command.values.first ?? 0,
      verticalOffset: command.values.dropFirst().first ?? 0)
  }

  init(path: [NativeSwiftPathElementSnapshot], horizontalOffset: Float, verticalOffset: Float) {
    measure = NativeSwiftPathMeasure(path)
    self.horizontalOffset = horizontalOffset
    self.verticalOffset = verticalOffset
  }

  /// Places glyphs whose origins sit at `lineOffsets` along their typeset line. A glyph past
  /// either end of the path stays at that end, as `SkPathMeasure::getPosTan` clamps the distance;
  /// a path with no length places nothing, and the reference draws nothing on it.
  ///
  /// - Parameter lineOffsets: Each glyph's x on its line, in visual order.
  public func glyphs(lineOffsets: [Float]) -> [NativeSwiftPathGlyph] {
    guard measure.length > 0 else { return [] }
    return lineOffsets.compactMap { offset in
      guard
        let place = measure.positionAndTangent(atDistance: horizontalOffset + offset)
      else { return nil }
      // The tangent's normal, a quarter turn clockwise in y-down coordinates, carries vOffset.
      return NativeSwiftPathGlyph(
        x: place.x - place.sine * verticalOffset,
        y: place.y + place.cosine * verticalOffset,
        rotationRadians: atan2(place.sine, place.cosine))
    }
  }
}
