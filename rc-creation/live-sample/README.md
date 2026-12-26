# Live sample

A server, on the JVM or native Linux, whose documents are composed from a
[SpacetimeDB](https://spacetimedb.com) database. Not published.

- `GET /sessions` answers with the document as it is now, an `.rc` file any player opens.
- A WebSocket to `/sessions` follows it: the whole document, then a changeset for each change, as
  [`RC_STREAM.md`](../../docs/design/RC_STREAM.md) describes. Tapping a card votes in the database.
- `/sessions/{room}` is one room's document, with a subscription of its own.

The players hold no credentials for the database and know nothing of its rows.
`RcLiveDocuments` and `RcLiveRows`, in `rc-creation-bridge`, do the work; what is written here is the
database's messages (`SpacetimeSessionStore`), the screen (`SessionsScreen`) and the two routes
(`SessionsServer`). Another database is another `SessionStore`.

```sh
./gradlew :rc-creation-live-sample:linkReleaseExecutableLinuxX64
rc-creation/live-sample/build/bin/linuxX64/releaseExecutable/rc-creation-live-sample.kexe \
  ws://127.0.0.1:3000/v1/database/live-sessions 8080
```

The database has a public `session` table of `id: u32` (the key), `title: string`, `room: string`,
`votes: u32` and `live: bool`, in that order, and a `vote(id: u32)` reducer. It listens on this
machine only, and has no sign-in: anyone who reaches it can vote.
