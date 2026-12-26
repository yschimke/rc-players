# Reactive databases and Remote Compose (experiment)

The same live list of sessions, from a real SpacetimeDB or Convex server, played two ways:

- **Bound in the client** (`RcBoundSessions.kt`): one card document, shared by every card. A changed row writes named values.
- **Composed on the server** (`RcSessionsServer.kt`): a server follows the database, composes the screen with `rcDocumentHost`, and streams changesets over a WebSocket to `RcStreamPlayer`.

Both read one interface, `RcRowSource`. `SpacetimeRowSource` and `ConvexRowSource` are small hand-written clients, with no reconnect, sign-in or error handling.

## Results (2026-12-26, 10 rows, everything on one 4-core Linux container)

SpacetimeDB 2.19.0 over its v1 JSON protocol; Convex's open source backend. Bytes and layout nodes are what the player's side receives and recomposes for one change. Times are from the write to the changed data arriving, not to the screen, over 20 votes.

| | Bound, SpacetimeDB | Bound, Convex | Composed, SpacetimeDB | Composed, Convex |
|---|---|---|---|---|
| One vote | 676 bytes | 1,117 bytes | 62 bytes | 62 bytes |
| One new row | 661 bytes | 1,191 bytes | 414 bytes | 414 bytes |
| Layout nodes, one vote | 0 | 0 | 6 | 6 |
| Layout nodes, new row | 8 | 8 | 9 | 9 |
| Median time | 3.9 ms | 13.4 ms | 12.8 ms | 21.0 ms |

- The card document is 551 bytes; the server's whole screen is 4,192 bytes with 11 rows.
- Convex sends a query's whole result for each change, so its bytes grow with the list. SpacetimeDB sends the changed rows, inside an envelope of about 500 bytes in JSON.
- A tap on a card came back as one more vote in every combination.
- Publishing a new card document into SpacetimeDB's `design` table restyled the open screen.

Server cost of one changed row for 200 players, in one process, with no database and no sockets (players included):

| | Reached all 200 | CPU | Memory per player, both ends |
|---|---|---|---|
| One shared screen | 10.3 ms | 41.5 ms | 49 KB |
| A screen each | 44.9 ms | 151.5 ms | 559 KB |

Not tried: phones, iOS or the browser, a real network, SpacetimeDB's binary protocol, offline, sign-in, Supabase or Firestore.

## Running it

```
# SpacetimeDB: from databases/spacetime, after `npm install`
spacetime start --listen-addr 127.0.0.1:3111
spacetime publish live-sessions -s http://127.0.0.1:3111 -p . --yes
# Convex: a self-hosted backend on port 3210, then from databases/convex, after `npm install`
npx convex deploy   # with CONVEX_SELF_HOSTED_URL and CONVEX_SELF_HOSTED_ADMIN_KEY set

./gradlew :rc-player-reactive-sample:test -Prc.reactive.spacetime=ws://127.0.0.1:3111 \
  -Prc.reactive.convex=ws://127.0.0.1:3210 -Prc.reactive.out=/tmp/out
```

Without the properties, only the server cost tests run.
