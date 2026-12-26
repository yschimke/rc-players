# The conformance corpus as a TestBalloon suite

**Status: prototype. Nothing here is published.** It shows what the suite looks like when TestBalloon
runs it, and what another project would have to write to use it.

```kotlin
val MyPlayerConformance by
  rcConformanceSuite(
    corpus = RcCorpus.classpath(),
    record = File("conformance"),
  ) {
    MyPlayerEngine()
  }
```

## Upstream's files are the tests

AndroidX maintains the golds. We keep them on the vendor branch exactly as upstream writes them, and
the suite reads those files when tests are discovered. Nothing is generated, converted or annotated,
so updating is `refresh.sh` on the vendor branch and a run.

The tree follows the files: category, gold, then one test per check, plus `plays` for a document that
throws. That is 413 golds and 5,436 checks.

```
RcPlayerConformance
  layout
    column_basic
      plays
      initial tree
      resize_1 tree
```

A gold is played once, in a fixture, when its first test starts. The checks read what that playback
saw. Whatever we have to say about a gold lives in our own files, never in upstream's.

## The record

`rc-conformance/record/<player>/` holds two files, both written by the suite:

- `known-failures.txt`: the failing checks of each gold, with an optional reason after `#`. Reasons
  survive a rewrite.
- `corpus.lock`: the hash of each gold when it was recorded.

A recorded failure is reported as skipped. A new failure fails, and so does a recorded one that now
passes, so the record can't go stale. The lock tells the two causes apart: a failure says whether
upstream added or changed that gold since the record. With neither, the player changed.

| `-Prc.onChange=` | A check that differs from the record |
| --- | --- |
| `report` (default here) | is skipped, so the nightly run stays a measurement |
| `fail` (the library's default) | fails its test |
| `record` | is written to the record |

Checked by recording against the September corpus (364 golds) and gating on December's (413). All 257
new failures were in golds upstream had added, all 39 new passes were in golds it had changed, and
none was put down to the player.

## Updating the corpus

1. Refresh the vendor branch from Gerrit.
2. Run with `-Prc.onChange=fail`. The failures are the upstream changes, each labelled as such.
3. Run with `-Prc.onChange=record`, add reasons, and commit the record's diff with the new revision.

## Running part of it

`-Prc.filter=layout` works on the `conformance` task. A project with an ordinary `test` task can pick
one check, with `*` between the levels:

```bash
./gradlew test --tests '*MyPlayerConformance*column_basic*resize_1 tree'
```

## The pieces

| Module | Contents | Depends on |
| --- | --- | --- |
| `:rc-conformance-runner` | Formats, timeline loop, comparators, record, reports | kotlinx.serialization. No player, no test framework. |
| `:rc-conformance-testballoon` | `rcConformanceSuite` | The runner and TestBalloon |
| `:rc-conformance-corpus` | Upstream's golds and fonts, byte for byte, in a jar | Nothing. Versioned by the upstream revision. |
| `:rc-conformance` | This repository's three player adapters | The first two |

The corpus has its own version so that a consumer updates the tests and the runner separately, and so
an upstream revision arrives as a one-line dependency update. `RcCorpus + RcCorpus` adds a project's
own golds in the same format, for behaviour upstream doesn't cover.

To try it from another build, publish to `build/conformance-repo` (a local directory, the only
repository configured):

```bash
./gradlew publishAllPublicationsToConformancePrototypeRepository \
  -Prc.specDir="$spec" -Prc.corpusVersion=4302372.9
```

## What a separate project needed

A standalone build ran AndroidX's own `remote-core` 1.0.0-alpha26 from those jars. The suite was about
ten lines and the adapter about 190. 296 of 413 golds passed. **That number measures a quick adapter,
not AndroidX**: it draws nothing and leaves out several step kinds and probes.

It also showed that `concurrent = true` is only safe for an engine whose documents share nothing.
`remote-core` shares a `Calendar`, so playing in parallel broke 38 golds and changed from run to run.
The default is one gold at a time. The CMP lane plays in parallel, with the same results.

## Before publishing

- The upstream change (Gerrit 4302372) is unmerged, so check numbering and names can still move.
- The runner is JVM only: it uses `java.io.File` and ImageIO. A player on iOS, Wasm or an Android
  device needs a worker process, as the Swift and GPUI lanes have, until that is ported.
- TestBalloon is tied to a Kotlin version, so the suite module would need a release for each. The
  runner doesn't have that problem.
- The runner and suite have no ABI check yet.
