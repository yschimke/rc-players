import Foundation

/// Where `DrawTextAnchored` puts its baseline, as AndroidX `DrawTextAnchored.paint` computes it.
///
/// The text's ink bounds (`getTextBounds` with no measuring flags) are panned against a zero-height
/// box at the anchor: `panY` -1 sets the ink's bottom on the anchor, 0 centres the ink on it and 1
/// sets the ink's top there. Under `BASELINE_RELATIVE` the baseline moves half the ink's height
/// instead of to its top. A NaN `panY` is the reference's "no vertical pan": the anchor is the
/// baseline, which is also how a plain `DrawText` places its text.
public enum NativeSwiftAnchoredText {
  /// The baseline's y.
  ///
  /// - Parameters:
  ///   - anchorY: The operation's `y`.
  ///   - panY: The operation's `panY`, NaN for no vertical pan.
  ///   - inkTop: The top of the text's ink relative to its baseline, negative above it (y-down).
  ///   - inkBottom: The bottom of the text's ink relative to its baseline (y-down).
  ///   - flags: The operation's `NativeSwiftDrawTextAnchoredFlag` bits.
  public static func baseline(
    anchorY: Float, panY: Float, inkTop: Float, inkBottom: Float, flags: Int
  ) -> Float {
    guard !panY.isNaN else { return anchorY }
    let height = inkBottom - inkTop
    let relative =
      flags & NativeSwiftDrawTextAnchoredFlag.baselineRelative != 0 ? height / 2 : -inkTop
    return anchorY - height * (1 - panY) / 2 + relative
  }
}
