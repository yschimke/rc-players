import CoreGraphics
import Foundation
import RcNativePlayerTestDocuments
import Testing

@testable import RcNativePlayerCore
@testable import RcNativePlayerUIKit

#if canImport(UIKit)
  import UIKit
#elseif canImport(AppKit)
  import AppKit
#endif

/// A tap on a clickable inside a clickable card runs only the inner one's actions: the innermost
/// handler consumes the click, as Compose's `clickable` and remote-core's `Component.onClick` do.
@MainActor @Suite struct NativeNestedClickTests {
  private static let side = 200
  private static let cardID = 10
  private static let buttonID = 20
  /// The button is the card's top left corner.
  private static let buttonSide = 80
  private static let onButton = CGPoint(x: 40, y: 40)
  private static let onCardOnly = CGPoint(x: 150, y: 150)

  /// A clickable card filling the document around a smaller clickable button. Each click runs a
  /// host action whose id is its component's.
  private static func document() -> Data {
    let wire = NativeTestWire()
    wire.header(width: side, height: side)
    wire.beginRoot()
    beginClickableBox(wire, id: cardID, side: side)
    beginClickableBox(wire, id: buttonID, side: buttonSide)
    // The button's content and box, the card's, and the root.
    wire.end(5)
    return wire.data
  }

  private static func beginClickableBox(_ wire: NativeTestWire, id: Int, side: Int) {
    typealias Op = NativeSwiftWireOpcode
    wire.u8(Op.layoutBox).int(id).int(NativeTestWire.noAnimationID)
      .int(NativeSwiftPositioning.start).int(NativeSwiftPositioning.top)
    for opcode in [Op.modifierWidth, Op.modifierHeight] {
      wire.u8(opcode).int(NativeSwiftDimensionType.exact).float(Float(side))
    }
    wire.u8(Op.modifierClick).u8(Op.hostAction).int(id)
    wire.end()
    wire.u8(Op.layoutContent).int(id + NativeTestWire.contentIDOffset)
  }

  #if canImport(UIKit)
    /// A touch whose hit view is given, as UIKit delivers one to every recognizer up the hierarchy.
    private final class Touch: UITouch {
      private let hit: UIView
      init(on hit: UIView) {
        self.hit = hit
        super.init()
      }
      override var view: UIView? { hit }
    }

    /// The components whose tap recognizer accepts a touch at `point`. Only a running application
    /// recognizes gestures, so this asks each recognizer the touch reaches as UIKit does.
    private func tapReceivers(at point: CGPoint) async throws -> [Int] {
      let player = RemoteComposeNativePlayerView(data: Self.document(), resourceResolver: nil)
      try await waitUntil("the document opens") { !player.isOpeningDocument }
      player.frame = CGRect(x: 0, y: 0, width: Self.side, height: Self.side)
      player.layoutIfNeeded()
      let hit = try #require(player.hitTest(point, with: nil))
      let touch = Touch(on: hit)
      var receivers: [Int] = []
      for view in sequence(first: hit, next: \.superview) {
        guard let component = view as? NativeComponentView else { continue }
        for case let tap as UITapGestureRecognizer in component.gestureRecognizers ?? []
        where tap.delegate?.gestureRecognizer?(tap, shouldReceive: touch) ?? true {
          receivers.append(
            try #require(
              [Self.cardID, Self.buttonID].first {
                component.accessibilityIdentifier
                  == nativeComponentAccessibilityIdentifier(componentID: $0)
              }))
        }
      }
      return receivers
    }
  #elseif canImport(AppKit)
    /// The components whose click recognizer attempts a press at `point`. A window that is not on
    /// screen recognizes no gestures, so this asks each recognizer the press reaches as AppKit does.
    private func tapReceivers(at point: CGPoint) async throws -> [Int] {
      let player = try NativeAppKitWindowController.makeView(data: Self.document())
      let frame = NSRect(x: 0, y: 0, width: Self.side, height: Self.side)
      let window = NSWindow(
        contentRect: frame, styleMask: .borderless, backing: .buffered, defer: false)
      window.isReleasedWhenClosed = false
      defer {
        window.contentView = nil
        window.close()
      }
      window.contentView = player
      player.frame = frame
      player.layoutSubtreeIfNeeded()
      let press = try #require(
        NSEvent.mouseEvent(
          with: .leftMouseDown, location: player.convert(point, to: nil), modifierFlags: [],
          timestamp: 0, windowNumber: window.windowNumber, context: nil, eventNumber: 1,
          clickCount: 1, pressure: 1))
      let hit = try #require(player.hitTest(player.convert(point, to: player.superview)))
      var receivers: [Int] = []
      for view in sequence(first: hit, next: \.superview) where view !== player {
        // The component views are private to the player; their sizes tell them apart.
        let id = view.bounds.width == CGFloat(Self.buttonSide) ? Self.buttonID : Self.cardID
        for case let click as NSClickGestureRecognizer in view.gestureRecognizers
        where click.delegate?.gestureRecognizer?(click, shouldAttemptToRecognizeWith: press) ?? true
        {
          receivers.append(id)
        }
      }
      return receivers
    }
  #endif

  @Test func aTapOnTheInnerClickableRunsOnlyIt() async throws {
    #expect(try await tapReceivers(at: Self.onButton) == [Self.buttonID])
  }

  @Test func aTapElsewhereOnTheCardRunsTheCard() async throws {
    #expect(try await tapReceivers(at: Self.onCardOnly) == [Self.cardID])
  }
}
