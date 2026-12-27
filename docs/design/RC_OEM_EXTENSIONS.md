# A vendor's own operations, from creation to the player

**Status: experimental** (`@ExperimentalRcWireExtension`, `@ExperimentalRcPlayerApi`).

AndroidX reserves opcode `0xFF` for operations a vendor (an OEM) defines: the byte, then a 32-bit
opcode that holds the vendor's id and its own number for the operation, and a profile bit,
`PROFILE_OEM`, for the documents that use them. `RcExtendedOpcode` is that format. This is how such
an operation is written by content, edited, streamed and played, with no module here knowing what
any vendor's operations are.

[`rc-creation/extension-sample`](../../rc-creation/extension-sample) is a whole one: an invented
vendor's value, drawing, action and container.

![The sample's card; after a tap; in a player without the extension](../../renders/oem-extension/rating-card.png)

*The sample's card as it opens, after one tap on the star, and in a player without the extension.*

## The three halves

| | A vendor writes | Where it is used |
| --- | --- | --- |
| The wire | An `RcExtensionOperation` and its `RcOperationCodec` for each operation, listed by an `RcWireExtension` | Everywhere below: creation, `rc-player-edit`, both ends of a stream, players |
| Creation | Functions over the document's values, on the hooks below | Content, on every target creation has, Linux native included |
| The player | An `RcPlayerExtension`, whose `RcExtensionSession` draws, evaluates and performs the operations | `LocalRcPlayerExtensions`, in the Compose player |

An operation carries its own codec, so a document that holds one can be encoded, rewritten and
optimised with no list of extensions. Only decoding needs the list: `RcDocumentCodec.decode(bytes,
extensions)`, `RcWireIndex.of(bytes, extensions)`.

## Four kinds of operation

| | In creation | In the operation | In the player's session |
| --- | --- | --- | --- |
| A drawing | `RemoteDrawScope.drawExtension(paint) { … }` | | `draw(operation, scope)` |
| A value | `remoteExtensionFloat`, `Int`, `Boolean`, `String`, `Color` | `declaredIds` | `evaluate(operation, values)` |
| An action | `remoteExtensionAction { … }`, wherever a `RemoteAction` goes | | `perform(operation, values)` |
| A container | `RemoteExtensionContainer({ … }) { content }`; `RemoteDrawScope.extensionContainer` in a canvas | `opensContainer`, `expand(body)` | nothing more: it is expanded as the document is linked |

The lambdas build the operation from the document's values as it is written: `id(value)` for a field
that is an id, `float(value)` for a float field, which can be a number or an id.

```kotlin
fun rememberInitials(text: RemoteString): RemoteString = remember(text) {
  remoteExtensionString { id -> RcInitials(id, id(text)) }
}
```

- **A value** is declared once, by what first reads it, and placed as any other declaration is: in
  a block when it reads something of the block's, ahead of it otherwise. The player asks for it to
  be evaluated before the drawing that follows it, and again when something it read changes. What
  the host sets by name wins over what is evaluated.
- **An action** runs where the player's own do, in order with them, and what it sets stays. A tap on
  an action nobody handles is an error, reported as any other failed action.
- **A container** says what becomes of its content: `body.play()` once, `body.repeat(ids)` for a copy
  that reads other ids in place of the container's own, or neither. Each copy gets ids of its own for
  what it declares, as `MacroForEach`'s copies do; it is the same code. `declarations` are operations
  written ahead of a copy, for what it reads of the container's own that no id holds yet.

What a container's content declares without reading the container's ids is written ahead of it, and is
one for all the copies: a tap in one row changes every row. `rememberRemoteItemState { … }` makes a
state each copy has one of.

## Containers that follow the host

An operation's `expand` sees its own fields, once, as the document is linked. Where the copies depend
on something of the host's, such as a list it changes, the player's half decides instead:
`RcPlayerExtension.createExpansion()` returns an `RcExtensionExpansion`, which says what becomes of
each container in one pass over the document.

```kotlin
override fun createExpansion() = object : RcExtensionExpansion {
  override fun expand(operation: RcExtensionOperation, body: RcExtensionBody) {
    for (row in rows) body.repeat(mapOf(operation.itemId to row.textId), key = row.id)
  }
}
```

It runs in composition, so when Compose state it read changes, the player expands the document again
(`RcDocumentExpander`, in `rc-player-runtime`) and plays the result as its next version. A copy with
the same `key` keeps its ids, and so its state and its place in the composition, wherever it moves
to, also when a streamed document changes in the same frame. One that goes and comes back starts again. `RcComposePlayer`, `RcStreamPlayer` and
`RcEmbeddedPlayer` all do this.

## Players without the extension

A vendor's operation is only written for a profile that says it may be:
`RcPlatformProfiles.ANDROIDX.withVendorExtensions()`. Writing one for any other fails, naming the
operation.

From document API 7, each operation is written after a `Skip` that a player without `PROFILE_OEM`
follows past it, so the rest of the document plays. A container that declares something for its
content is skipped with its content, which would read ids nobody declared. One that declares nothing
is skipped alone, and its content plays as if it weren't there. Content for such a player to show
instead can't be written yet.

A player that does set `PROFILE_OEM` and doesn't know this vendor's operations refuses the document,
as AndroidX's format gives no length to pass over an unknown one.

## Streams

Both ends need the wire half: `RcStreamOptions(extensions = …)` where the document is made, and
`RcStreamReceiver(extensions)` where it is played. `RcStreamPlayer` makes its receiver from
`LocalRcPlayerExtensions`, and `RcEmbeddedPlayer` uses them for content composed in place.
A changeset treats the operations as any others: a value keeps its state while its operation stays.

## What it doesn't do

- **Other players.** The Swift, Rust and TypeScript players have no support for a vendor's
  operations; they pass over the ones a `Skip` guards.
- **Expansion inside a macro.** A container in a macro's definition is expanded by its own `expand`
  only, not by the host's.
- **A first container in a stream.** A streamed document that gains its first such container, or
  loses its last, starts its state afresh.
- **Part of a document.** A host's change that alters the copies expands the whole document again.
- **AndroidX's writer and player** have the format (`remote-generator`) and nothing on top of it yet
  (December 2026). The names here are ours and may move to theirs.
