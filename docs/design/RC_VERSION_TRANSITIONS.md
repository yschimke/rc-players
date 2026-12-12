# Version transitions: animating a live document's recompositions

**Status:** `RcVersionTransition` on `RcComposePlayer(RcLiveDocument, …)` and `RcStreamPlayer`
(CMP: Android, JVM, Wasm). Opt-in; the default, `RcVersionTransition.None`, plays every version at
once as before. Demo: `./gradlew :rc-player-demos:runLivePresentation`.

## The idea, from refract

[refract](https://github.com/camaelon/refract) turns a markdown deck into one `.rc` per slide, and
animates between slides by **baking the previous slide into the next one's document**: a crossfade
is a `StateLayout` whose state 0 is the previous slide and state 1 this one, flipped by `animTime`
on load; a `:: same` step matches blocks between the two slides by identity (text by its text,
bullets by `(level, text)`, images by path) and animates only what changed; a push slides the two
side by side. It works, and it has three costs that follow from where the transition lives:

- every slide document carries a copy of the one before it;
- a transition only exists in one direction — going back to slide 4 replays slide 4's entrance
  from slide 3, not a move from slide 5;
- the identity matching is reimplemented per transition kind, in the generator.

Keep the idea (a slide change is a move between two states, and elements both states share should
travel rather than reappear), and move it to where the two states already meet: the player, when a
live document goes from one version to the next.

## The model

A creator composes the whole presentation; which slide is showing is state. Changing it is a
recomposition, which `rcDocumentStream` sends as a changeset (RC_CHANGESETS.md) and the player
applies to its `RcLiveDocument`. The player already knows, for every version:

- whether it changed only values (taken in place, no transition — a clock ticking, a counter);
- whether it **continues** the last version (a changeset or a stream version: its ids agree with
  the last one's), or replaces it (`replace`: ids mean nothing across the two);
- each component's id, which a keyed creator (`LocalKeyedComponentIds`) takes from the component's
  composition key, or which the creator sets outright (`RemoteModifier.componentId`).

That is exactly what refract's `samematch` computes by hand. So a structural version is played the
way a `StateLayout` already plays its alternatives (`RcAnimatedAlternatives`): a
`SharedTransitionLayout` around an `AnimatedContent` over the versions, with

- the outgoing and incoming versions **faded through**: the incoming version fades in over the
  first half, on top, and the outgoing one fades out under it over the second half. A plain
  cross-fade put two full-bleed slide backgrounds at half alpha mid-move and dimmed the whole
  frame;
- every component both versions have, under the same key, **morphing** between its two bounds
  (`sharedBounds`, `RemeasureToBounds`, so text re-wraps rather than stretching);
- a component whose layout node is equal in both versions still drawn twice, faded through like
  the rest: a node names its text and images by id, so a changeset can change what it shows
  without changing the node, and only the two copies are certain to show both. Faded through, an
  identical pair never dims.

The key is the component's animation id when the document gives one (as a `StateLayout` matches
its shared elements), else its component id. A key two components carry in one version is
dropped: `sharedBounds` must not see one twice in a branch. Inside a `StateLayout`'s alternatives
the switcher's own transition owns what is there, so version sharing stops at its boundary.

Because a transition is computed from the two versions and nothing else, **direction is free**:
slide 5 → 4 is the 4 → 5 morph played the other way, and a jump from 2 to 7 morphs whatever 2 and
7 share. No document carries another slide, and nothing writes a transition.

## Identity is the creator's

As in Compose, a component is "the same" across versions when its key is. A keyed creator gives
every component an id from `currentCompositeKeyHashCode`, which is a *path*: the title at the same
call site under the same parents keeps its id; the same text under a different parent does not.
For a presentation that is usually wrong — the deck title sits centred on the title slide and at
the top of the next, in a different container — so the demo names its elements:
`RemoteModifier.componentId(stableId("title:$text"))`, refract's `samematch` rule written as ids.
Bullets are keyed by text the same way, so a bullet that moves to the other column travels there.

## Evidence

`RcLivePresentationTest` (`:rc-player-demos`) captures the demo's nine slides with keyed ids,
walks a live document through them and back by changesets, and writes every move as a strip of
frames 0–500 ms apart. Under `renders/live-presentation-transitions/`:

- `01-02.png`: the deck title moves from the middle of the title slide to the top of the first
  bullet slide (a different container), and the subtitle fades as the first bullet comes in;
- `02-01.png`: the same move going back;
- `04-05.png`: a bullet slide to a section heading, nothing shared but the background;
- `05-06.png`, `06-07.png`: bullets moving from the main list to the set-aside list beneath it,
  restyled on the way.

## Limits, and what is next

- **Player state** of the outgoing version is not carried into the incoming one while both are
  composed (each branch builds its own `RcPlayerState`); state an action changed in the last
  version starts afresh in the next. Carrying it needs the kept-state slot hoisted out of
  `RcComposePlayerResolved`.
- **Every structural version transitions.** A creator streaming frequent structural edits (typing
  into a list) should leave the transition off, or a future option could limit it to versions the
  creator marks (a scene change).
- **Only the CMP player.** The TypeScript and Swift players apply changesets but would each need
  the same two-version composition.
- **refract** would get this by rendering its deck through the Compose creation API rather than
  through component JSON and `json2rc`; its `cmp-player` already plays its `.rc` output with
  `RcComposePlayer`, and a live mode is the step after this one.
