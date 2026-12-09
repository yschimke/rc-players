# RC cards on AT Protocol

**Status:** an experiment. The lexicons are drafts ([`atproto/`](atproto/ee/schimke/rc/)), and
`RcAtprotoCardTest` measures the three uses below on a poll card. Nothing in the player or the
stream protocol changes. The client to try it in is [Heron](#heron), a Compose Multiplatform
Bluesky client.

## The idea

A post on the AT Protocol network (Bluesky's) carries a **card**: a Remote Compose document that
a player draws in the timeline. Three things make the changeset encoding
([RC_CHANGESETS.md](RC_CHANGESETS.md)) a good fit:

1. **Templates.** Most cards share a shape: a poll, a score, a check-in. A card can be a changeset
   against a template document that every reader caches by hash. The record then carries about the
   size of the card's data, and the template is fetched once.
2. **Edits.** AT Protocol records can be rewritten (`putRecord`), and Jetstream reports each
   rewrite as an `update` carrying the whole record. Bluesky posts can't be edited, but a card is our
   own record. An edit is a changeset from the version before it, so the record can keep its whole
   history as a chain of small steps, each checked by hash.
3. **Live cards.** A poll that's open, or a draft being written, is a stream
   ([RC_STREAM.md](RC_STREAM.md)) while it changes, and a fixed record once it's done. This is the
   live/finished split of [RC_STREAM_CHAT.md](RC_STREAM_CHAT.md), with an AT Protocol record as the
   finished form.

## Measured

`RcAtprotoCardTest`, a four-option poll card. Rows are keyed, and the display is 400×600 at 160 dpi.

**Template + data.** The template is the same card with placeholder text, 861 B:

| card | document | changeset from the template | record JSON (changeset as base64) |
|---|---:|---:|---:|
| Lunch today? | 844 B | 116 B | 377 B |
| Which player should ship next? | 887 B | 159 B | 452 B |
| Best season for a run? | 856 B | 128 B | 402 B |

A PDS stores records as CBOR, so a stored changeset costs its own bytes rather than their base64
form. A card is about the size of its text. A changeset names the document it makes by length and
hash. Applied to the wrong template, it either still makes exactly that card (when the template
differs only in what the changeset overwrites) or fails. It never makes a different card.

**Edits.**

| edit | document | changeset | groups changed |
|---|---:|---:|---:|
| fix a typo in the question | 844 B | 29 B | 1 |
| change an option | 843 B | 37 B | 1 |

**A live poll.** Each vote reaches the creator as a `HostNamedAction("vote<i>")` event. The
tallies come back as changesets, and closing the poll finishes the stream:

| version | document | changeset |
|---|---:|---:|
| a vote | 844 B | 29 B |
| a vote | 844 B | 29 B |
| a vote | 844 B | 29 B |
| closed: the final results, with no click targets | 730 B | 51 B |

## Records

Two lexicons, drafted under [`atproto/ee/schimke/rc/`](atproto/ee/schimke/rc/):

- **`ee.schimke.rc.card`**, in the author's repository:
  - the card itself, as either `template` + `changeset` or a whole `document` blob;
  - `edits`, a list of changesets in order;
  - `hash`, the current version's hash;
  - `live`, the stream's endpoint, present only while the card is live;
  - `text`, a plain fallback.

  A reader takes the template (or the document), applies the changeset and the edits, and checks
  the result against `hash`.
- **`ee.schimke.rc.action`**, in the reader's repository: a lasting answer to a card (a vote, an
  RSVP). It names the card (a strong reference) and an action of its document. It is the record form
  of the stream's `HostNamedAction` event, as [pollz](https://tangled.org/zzstoatzz.io/pollz) keeps
  its votes.

The post that announces a card is an ordinary `app.bsky.feed.post`. Its text is the card's `text`,
and it has an `app.bsky.embed.external` link to the card's page, `https://<host>/p/<actor>/c/<rkey>`:

- **Other clients** (the Bluesky app included) show the link card: a title, the text, and a
  thumbnail the host renders from the document.
- **A client with a player** resolves the link to `at://<actor>/ee.schimke.rc.card/<rkey>` and draws
  the card.

This is how Heron already resolves atmo.rsvp and Smoke Signal links to `community.lexicon.calendar.event`
records (below).

## The lifecycle of a poll

1. **Create.** The author's client writes the card (`template` + `changeset`, `live` set to the
   host's stream) and the post linking to it.
2. **Live.** A reader's player holds the version the record describes and subscribes from its hash
   (`Hello(held = hash)`), exactly as a chat client follows a live reply. A tap sends `vote<i>` up
   the stream. The client also writes an `ee.schimke.rc.action` record, so the vote belongs to the
   reader and survives the host. The host counts votes from Jetstream, so a reader without a live
   connection still counts. Tallies reach everyone watching as 29-byte changesets.
3. **Close.** The host finishes the stream (`RcDocumentHost.finish()`). The author's client appends
   the changeset to the final version to `edits`, updates `hash`, and drops `live`. From then on the
   card is a fixed record that any reader makes from the cached template and two small changesets.

Readers who never connect to the stream still see a correct card. While the poll is open they see
the version the record last stored. After it closes they see the final one.

A **live draft** is the same thing with the author's composer as the creator. Followers or a DM
recipient watch the post being written, and posting finishes the stream. That needs creation on the
device, from the composer's Compose state, which is step 4 below.

### Who may write

A stream has one creator ([RC_STREAM.md](RC_STREAM.md), non-goals). Here that is the host the
card's `live` names, which acts for the author. Readers never edit the card. They send events and
write their own action records. Only the author's repository can hold the card's record, so only
the author (or a host they authorised through OAuth) can store a version. Concurrent edits are not
merged: that rules out collaborative documents, and keeps polls, scores and drafts simple.

## Heron

[tunjid/heron](https://github.com/tunjid/heron) (Apache-2.0) is an offline-first Bluesky client in
Compose Multiplatform for Android, iOS and desktop JVM. Those are the platforms `RcStreamPlayer`
already runs on, and it supports third-party records in a way a card can copy directly. Read at
`tunjid/heron@main` on 2026-12-09:

| Heron today | A card would |
|---|---|
| `Record.Embeddable.External` (`data/models/.../Record.kt`), implemented by `Event`, `StandardDocument` and `StandardPublication` | add `RcCard : Record.Embeddable.External` |
| `String.externalRecordUriOrNull()` (`data/core/.../network/models/ExternalRecordLinks.kt`) turns atmo.rsvp, Smoke Signal and Blacksky links into `at://` event URIs, with `ExternalRecordLinksTest` | add the card page's prefix, mapping to `ee.schimke.rc.card` |
| `SaveExternalEmbedAssociatedRecords` and `PostExternalAssociatedRecordEntity` store the resolved record beside the post | store the card's bytes by hash, so a finished card never fetches again |
| `PostExternal.kt` (`ui/timeline`) draws `Record.Embeddable.External` under the link | draw `RcStreamPlayer` for a card, and subscribe while `live` is set |
| `community.lexicon.calendar.rsvp` answers an event from the reader's repository | `ee.schimke.rc.action` answers a card the same way |
| `data/lexicons/schemas` generates Ozone bindings from JSON lexicons | add `atproto/ee/schimke/rc/*.json` there |

Heron's `:feature:compose` already builds an event's `LinkPreview` from a local record, so the
composer can draw a card before posting. That is where a live draft would start.

## Order of work

1. **A card in Heron's timeline.** Started on the fork's
   [`agent/festive-babbage-10bvah`](https://github.com/yschimke/heron/tree/agent/festive-babbage-10bvah)
   branch, all in `ui/timeline`. A post whose link card points at an https URL ending in `.rc` draws
   that document with `rc-player-compose` 4.7.0, in place of the link preview. The card keeps the
   document's aspect ratio, and the link preview shows while it loads or if it can't be read. Below,
   two of this repository's fixtures, fetched from GitHub and drawn by Heron's card on the desktop
   JVM. Still to do: the `ee.schimke.rc.card` record in the data layer, in place of a bare URL, and
   a check in a real timeline for scrolling and recycling.

   ![A 640×480 title card drawn in a Heron post](../../renders/heron-rc-card/titlecard.png)
   ![A wrap-content tile drawn in a Heron post](../../renders/heron-rc-card/tile.png)
2. **Templates.** Template + changeset records from a JVM script, with the template cached by hash
   in Heron's database.
3. **A live poll.** A small host serves the stream (`rcDocumentHost` plus the long-poll binding),
   reads votes from Jetstream, and writes the final version. This is the two-way case.
4. **Live drafts.** The composer as creator. This needs device-side creation from Compose state,
   which `rcDocumentStream` already provides on the JVM and Android.

## Open questions

- **Template trust.** A template is fetched from a URL, so whoever serves it controls what every card
  using it draws. Pinning it by hash in the record keeps a reader from drawing a substituted one.
  Hosting templates as blobs in the author's repository would remove the third party altogether.
- **Changesets need the same writer.** A changeset against a template only stays small while the
  creator writes the template's shape the same way, with keyed rows and keyed data ids. A card
  written by a different creator version falls back to a whole `document` blob, which is still
  correct.
- **Thumbnails for other clients.** The link card wants an image, which means rendering the document
  off-screen on the host (the desktop player can).
- **Moderation.** Labels apply to the post and the card record like any other. A card's text should
  also be in `text`, so that labellers and search see what the card shows.
