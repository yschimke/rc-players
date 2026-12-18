#if canImport(AppKit) && !targetEnvironment(macCatalyst)
  import AppKit
  import CoreGraphics
  import Foundation
  import ImageIO
  import RcNativePlayerTestDocuments
  import Testing

  @testable import RcNativePlayerCore
  @testable import RcNativePlayerUIKit

  /// `createBitmap(width, height)` declares a bitmap with `ENCODING_EMPTY` and no bytes: a blank
  /// target a `DrawToBitmap` draws into and a `DrawBitmap` then shows
  /// (`canvas_draw_bitmap_and_offscreen` as AndroidX's writer rebuilt it).
  @MainActor @Suite struct NativeBlankBitmapRenderTests {
    private typealias Op = NativeSwiftWireOpcode
    private static let size = 64
    private static let bitmapID = 42
    private static let bitmapSide = 16
    private static let green = Int(Int32(bitPattern: 0xFF00_FF00))

    private static func document() -> Data {
      let wire = NativeTestWire()
      wire.header(width: size, height: size)
      wire.u8(Op.dataBitmap).int(bitmapID).int(bitmapSide)
        .int(NativeSwiftBitmapEncoding.empty << 16 | bitmapSide).int(0)
      wire.u8(Op.layoutRoot).int(1)
      wire.u8(Op.layoutContent).int(2)
      wire.u8(Op.layoutCanvas).int(3).int(-1)
      for opcode in [Op.modifierWidth, Op.modifierHeight] {
        wire.u8(opcode).int(NativeSwiftDimensionType.exact).float(Float(size))
      }
      wire.u8(Op.canvasOperations)
      // Erased to green on the redirect, then back to the canvas.
      wire.u8(Op.drawToBitmap).int(bitmapID).int(0).int(green)
      wire.u8(Op.drawToBitmap).int(0).int(0).int(0)
      wire.u8(Op.drawBitmapInt).int(bitmapID)
      for word in [0, 0, bitmapSide, bitmapSide, 0, 0, 32, 32, 0] { wire.int(word) }
      wire.u8(Op.containerEnd).u8(Op.containerEnd).u8(Op.containerEnd).u8(Op.containerEnd)
      return wire.data
    }

    @Test func aBlankBitmapIsDrawnIntoAndShown() throws {
      let png = try NativeAppKitWindowController.renderPNG(
        data: Self.document(), pixelWidth: Self.size, pixelHeight: Self.size, density: 1)
      let source = try #require(CGImageSourceCreateWithData(png as CFData, nil))
      let image = try #require(CGImageSourceCreateImageAtIndex(source, 0, nil))
      var pixels = [UInt8](repeating: 0, count: Self.size * Self.size * 4)
      let context = try #require(
        CGContext(
          data: &pixels, width: Self.size, height: Self.size, bitsPerComponent: 8,
          bytesPerRow: Self.size * 4, space: CGColorSpaceCreateDeviceRGB(),
          bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
      context.draw(image, in: CGRect(x: 0, y: 0, width: Self.size, height: Self.size))
      // Rows run top-down in memory; (16, 16) is inside the 32-point destination.
      func pixel(_ x: Int, _ y: Int) -> [UInt8] {
        let offset = (y * Self.size + x) * 4
        return Array(pixels[offset..<offset + 4])
      }
      let inside = pixel(16, 16)
      #expect(inside[0] < 32 && inside[1] > 223 && inside[2] < 32)
      let outside = pixel(48, 48)
      #expect(!(outside[0] < 32 && outside[1] > 223 && outside[2] < 32))
    }
  }
#endif
