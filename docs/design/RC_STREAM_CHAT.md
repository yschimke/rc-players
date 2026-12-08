# RC streams in a chat app

*Proposal.* How an AI chat app would use [RC streams](RC_STREAM.md): each reply that carries UI is
a document the server composes while the model generates it, which players follow live and which
becomes a fixed, cacheable document once the reply is done. This also covers what the stream
protocol needs to add for it, and an HTTP long-poll binding for networks where WebSockets don't get
through.

It builds on the resume behaviour from the stream-history work (#1115):
- versions are kept while nobody is connected;
- a player resumes from any version it holds;
- `End` is final;
- a restarted creator can continue its stream.

## The model

**A message is a document, and while it is generated it is a stream.** One document per assistant
message (or per UI part of one) at a stable path, `/rc/chat/{chat}/{message}`:

| State | What the server has | What a client does |
| --- | --- | --- |
| **Live** | A composition rendering the reply as the model writes it (`rcDocumentHost`) | Draws the snapshot it was given, then follows the stream |
| **Finished** | The final version only, stored by its hash | Draws it from cache, forever |

A reply is finished once the server stops composing it: the model is done, and nothing in the
message is waiting on the user. The server ends the stream with `End(0)` (done), *after* every
player holds the final version, and keeps those final bytes as an immutable blob.

Normally only the last message is live. Parallel agents or tool calls can make several live at
once. Every earlier message is a plain document, the same as any other fixed `.rc`.

## Loading a chat: get, then subscribe from the snapshot

One request lists a page of messages. A finished message is a reference to its final bytes. A live
one also says which stream it is and which version the snapshot is:

```json
{"messages": [
  {"id": "m41", "final": {"hash": "…", "url": "/rc/chat/c7/m41.rc"}},
  {"id": "m42", "live": {"stream": "…", "hash": "…", "url": "/rc/chat/c7/m42.rc?v=…"}}
]}
```

The client draws every message at once from that page. Bytes it already holds by hash are not
fetched again. Small snapshots may be inlined in the response, so the first frame doesn't wait.
Then, for each live message, it opens the stream, and on `Start` of that `stream` sends
`Hello(held = snapshot hash)`. From there it is the resume path the creator already has:

- **Still generating:** one changeset from the snapshot to the newest version, then changesets as
  the reply grows.
- **Finished in between:** a changeset to the final version, then `End(0)`. The client stores the
  final version under its hash, and the message is fixed from then on.
- **Snapshot too old:** the server no longer keeps it (past `ringSize`, or `historyBytes`), so the
  client gets a whole `Document`. That is correct, just a few kilobytes more.
- **Server restarted:**
  - If it saved and resumed (`save()`, `rcDocumentHost(resume = …)`), the stream is the same one,
    and the client gets a changeset.
  - If not, a new `stream` id means the client starts from `Hello(held = 0)`.

The version the page names must still be kept when the client subscribes. It is: the page serves
the newest version, and the creator keeps that until 64 newer versions, or a megabyte of
changesets, push it out.

## What the reply costs on the wire

The creator coalesces. A version is rendered per recomposition, not per token, and a player is sent
at most `maxInFlight` (2) unacknowledged versions, so a slow phone gets fewer, larger changesets
rather than a queue of stale ones.

**How text is laid out decides the cost.** A text component is one operation, so a changeset that
grows a text carries the whole text again. Measured with `rcDocumentHost` and a player following
directly: a 4,740-character reply grown 24 characters at a time:

| Content | Changesets | Changeset bytes | Final document |
| --- | --- | --- | --- |
| One `RemoteText` | 71 | 155,063 (2,183 each) | 4,160 |
| Keyed paragraphs of at most 300 characters | 85 | 18,650 (219 each) | 5,378 |

Each run sent one whole `Document`, at the start. A chat creator should therefore:
- give each paragraph or block its own keyed component, so only the last one changes;
- end a paragraph at a natural break, not at a fixed length, so earlier ones never change again.

## Actions in a message

While a message is live, a tap in it is an `Event` on its stream, and the composition handles it
like any action (`LocalRcHostBridge.action`).

Once it is finished, nothing composes it any more, so its actions can't go up its stream. Two
choices, by what the action is:

- **The action starts a new turn** ("Tell me more", picking an option): the app sends it to its
  chat API, like a typed message. Most actions in a finished reply are this kind.
- **The message is a stateful control** (a form being filled in, a live chart): it stays live while
  it is in use, and finishes when the conversation moves on, with its final state as its final
  version.

## What the protocol needs

1. **A finish that delivers the final version.** Today `end()` drops everything it kept, and a
   sender's `pending()` returns `End` at once: a player one version behind ends on a stale version,
   and a player that subscribes after the end gets `Start` and `End` with no document. For a reply,
   `End(0)` should promise that the player holds the final version:
   - the source keeps its newest version after the end (and drops only its history);
   - a sender whose player doesn't hold the newest version sends it, as a changeset or a document,
     before `End`;
   - a two-way player that subscribes afterwards sends its `Hello`, gets the final version (or
     nothing, if it holds it), then `End`.

   `End(1)` (error) and `End(3)` (gone) stay as they are: there is no final version to promise.
2. **The snapshot's identity in the page.** This needs no protocol change. The page carries the
   stream id and the snapshot's hash, and the existing `Hello(stream, held)` does the rest.
3. **An HTTP long-poll binding**, below, for networks where a socket doesn't survive.

## Over HTTP long-polls

Some proxies cut WebSockets or buffer server-sent events. Livery's agent sessions avoid both for
that reason. The stream protocol maps onto long-polls with no new state on the server, because a
poll is a `Hello` and an `Ack` at once:

```
GET /rc/{document}/next?stream={id}&held={hash}&features=1&width=412&height=915&density=2.625
```

- **Answer:** held for up to 25 s. Then 200 with the downstream frames, each prefixed with a
  `u32` length:
  - `Start`;
  - then a `Changeset` from `held`, or a `Document`;
  - and `End` if the stream ended.

  Or 204 when nothing changed in 25 s.
- **The next poll names the version it now holds.** There is nothing to acknowledge, nothing in
  flight, and no back-pressure state: a slow client simply polls less often and gets one changeset
  to the newest version.
- **Upstream:** `Event` and `Display` frames go up as `POST /rc/{document}/up`.
- **Server side:** this is a sender used for one round. `connect`, then `onUpstream(Hello(held))`,
  then wait for the next wake, then `pending()`. An `RcDocumentHost.next(held, display, timeout)`
  would package it.

It costs a request per version, against a frame per version over a WebSocket. For a reply that
changes a few times a second, that is fine. A client may use a WebSocket where one works, and fall
back to polls.
