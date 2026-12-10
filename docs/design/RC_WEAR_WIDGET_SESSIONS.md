# Wear widget sessions: long-lived, resumable compositions behind a Glance Wear widget

**Status:** proposal. Nothing here is built yet. It builds on `RemoteDocumentSession` (the fork's
retained composition), the stream (RC_STREAM.md), changesets (RC_CHANGESETS.md) and `rc-widget-wear`
(RC_WIDGETS.md).

The goal is a Wear widget whose content is ordinary Compose code:

- it can use `LaunchedEffect`, `produceState` and `collectAsStateWithLifecycle`, for example over a
  `DataStore`;
- it keeps its composition between host requests, so an update recomposes only what changed, and
  what changed can go out as a changeset;
- it gives the host a document at once, delaying a little only when a load is close to finishing;
- code outside the service (a worker, an FCM message, a Data Layer listener, the app's own UI) can
  wake it and push an update.

There is one hard constraint: **the widget must never run continuously.** It does work only while
the host is asking for content or while a caller that woke it is still running. The rest of the
time it does nothing: no frames, no collectors that cost anything, no bindings and no started
service.

## How Glance Wear works today (`androidx.glance.wear` 1.0.0-alpha24)

These notes come from the alpha24 sources jars (`wear`, `wear-core`). Restricted names are internal
and may change.

### The provider service and its binder

- `GlanceWearWidgetService` is a `LifecycleService` with a `final onBind`. For
  `ACTION_BIND_WIDGET_PROVIDER`, or the tiles bind action carrying the widget identifier, it returns
  `WearWidgetProviderImpl`, an `IWearWidgetProvider.Stub`. For the plain tiles action it returns a
  legacy `TileProvider.Stub`. Its comments say clients must not rely on the service's lifecycle. It
  is a bound service only: it is never started and never in the foreground.
- The host is SysUI: `Settings.Global.clockwork_sysui_package`, defaulting to
  `com.google.android.wearable.app`. On Android 14 (U) it is found by resolving `HOME_MAIN`
  instead. The host binds and calls into the stub:
  - **`onWidgetRequest(WearWidgetRequestParcel, IWearWidgetCallback)`**, the content pull. The
    implementation launches on the service's `lifecycleScope`, which runs on the main thread. That
    coroutine:
    1. decodes `WearWidgetParams`: instance id, container type, size in dp, paddings, corner radius
       and the renderer version, whose supported operations become the capture profile;
    2. in a child job, marks the instance active (before U) and writes its params and container type
       to `WearWidgetCache`, a proto `DataStore`;
    3. calls `GlanceWearWidget.provideWidgetDataAsRawContent`, which calls `provideWidgetData`
       (`@MainThread`, suspend), then `WearWidgetData.captureRawContent`, then
       `WearWidgetCapture.checkContentSize`;
    4. answers with `callback.updateWidgetContent(WearWidgetRawContentParcel)`. The parcel holds
       proto bytes (`rc_document` and an optional `widget_title`) and an extras `Bundle` (the
       document's `PendingIntent`s under `pending_intents`, and `creation_uptime_millis` on a
       push).
    A document over **400 KiB** (`MAX_CONTENT_SIZE_BYTES`) is never sent: it throws
    `WearWidgetContentTooLargeException`, which is logged, and the host gets no answer. A smaller
    threshold only logs a warning.
  - `onAdded`, `onRemoved`, `onActivated` and `onDeactivated` each carry an
    `ActiveWearWidgetHandle` and are answered through `IExecutionCallback`. Only `onAdded` and
    `onRemoved` reach the widget. Before U, all four keep the active-widget store up to date.
  - **`onEvents(WearWidgetEventBatchParcel)`** delivers a batch of `WearWidgetVisibleEvent`s, each
    an instance, a start time and a duration. These arrive **after the fact**, batched, at an
    interval nobody should rely on, and the handler has 10 s. They report that a widget was seen.
    They do not tell you it is on screen now.
- **The capture is one-shot.** `WearWidgetDocument.captureRawContent` goes to
  `captureSingleRemoteDocument`, the same loop as the fork's `captureCommonRemoteDocumentInto`:
  1. make a fresh `Recomposer` on a single-threaded dispatcher;
  2. compose;
  3. drive an on-demand `BroadcastFrameClock` until `Recomposer.State.Idle`;
  4. render once, then dispose everything.

  **"Idle" does not wait for effects.** A `LaunchedEffect` suspended in `collect`, or a
  `DataStore.data` read that has not finished its file I/O, does not keep the recomposer busy.
  Content that uses `collectAsState(initial)` therefore almost always captures `initial`, and the
  effect is cancelled when the composition is disposed. That is why widget content today has to
  load everything before `provideWidgetData` returns.

### Updates started by the app

- `GlanceWearWidget.triggerUpdate(context, instanceId)` and `triggerUpdateAll(context)` each run
  under a 10 s timeout.
  - **API 37 and later: push.** Read the instance's last params from `WearWidgetCache`, run
    `provideWidgetDataAsRawContent` on `Dispatchers.Main.immediate`, then send the content with
    `IWearWidgetUpdateRequester.requestUpdate(request, rawContent, callback)` on a service bound in
    SysUI (`androidx.glance.wear.action.BIND_UPDATE_REQUESTER`, `BIND_AUTO_CREATE`). The binding is
    a `shareIn(WhileSubscribed(stopTimeout = 1 s))` flow: it is held only while a push is in
    flight and dropped about a second later. If the cache has no entry for the instance, it falls
    back to a pull.
  - **Before API 37, or with developer settings enabled: pull.** Ask the legacy
    `TileUpdateRequesterService` to `requestUpdate(component, TileUpdateRequestData)`. The host
    later binds and calls `onWidgetRequest`. The app does not choose when that happens.
  - A debuggable build also broadcasts `androidx.wear.tiles.action.REQUEST_TILE_UPDATE` for the
    tray emulator.
- `GlanceWearWidgetManager.fetchActiveWidgets(KClass)` lists the instances placed on the watch.

### What this means for the design

1. **The host's contract is a whole document.** Both the pull answer and the push request carry
   `rc_document` bytes in full. The host has no message for a delta. Changesets can be used inside
   the app and towards our own players today. Sending them to SysUI needs a host extension
   (Proposal C).
2. **`provideWidgetData` is the single entry point** for both pull and push. A long-lived session
   plugs in there: answer from the session instead of capturing from nothing.
3. **The process is alive only while something holds it.** That means while the host is bound and
   calling, or while the component that woke us is still running (a worker, a `goAsync` receiver, a
   `WearableListenerService` callback). From Android 14, a cached process is frozen once it has
   been idle a few seconds. So a coroutine that is "waiting for DataStore" after the host unbinds
   may simply never run. **A session must borrow the caller's execution window and finish inside
   it.** It must never start one of its own.
4. **Every update costs the host a decode and a redraw.** Pushing bytes that have not changed is
   pure waste, and changeset hashes make that cheap to detect.

### Prior art

Glance for app widgets (`GlanceAppWidget.provideContent`) already keeps a composition alive. It
runs in a WorkManager-backed session that stays up while it recomposes and closes after an idle
timeout. This proposal keeps the good part, which is real effects and recompositions that re-emit,
and drops the costly part, which is a scheduled job per session. Here the composition borrows the
window of whatever woke it.

## Pieces every proposal shares

### A process-wide widget recomposer that does nothing when idle

One `Recomposer` for all widget sessions in the process:

- It runs on `Dispatchers.Default.limitedParallelism(1)`, the fork's own run rule
  (RC_CREATION_BRIDGE.md).
- It uses an **on-demand** `BroadcastFrameClock`, which sends a frame only when something awaits
  one, as the one-shot capture's clock does.
- With nothing invalidated, `runRecomposeAndApplyChanges` stays suspended: no wakeups and no
  timers. That is the only "running" state this design ever allows when nothing has woken it.

**Runaway guard.** A wake allows a bounded number of frames, for example 30. Content that never goes
idle, such as an infinite transition or a `withFrameNanos` loop, is rendered as it stands when the
budget runs out, the session is parked, and a warning is logged.

**Motion belongs in the document**, as Remote Compose expressions, time variables and animations.
It must never come from recompositions. The player animates without waking the app. A lint check on
`@RemoteComposable` widget content can flag `rememberInfiniteTransition` and `withFrameNanos`.

### Each session drives its own lifecycle

Each session owns a `LifecycleRegistry` and provides it as `LocalLifecycleOwner`.
`collectAsStateWithLifecycle` and `repeatOnLifecycle` then follow the session, not an activity:

| session state | lifecycle | what content does |
|---|---|---|
| **warm**: a host request is in flight, a trigger is running, or an in-app player is following | `RESUMED` | collectors run, effects run, changes recompose and render |
| **parked**: retained, nothing has woken it | `CREATED` | `collectAsStateWithLifecycle` collectors are cancelled; the composition and its state stay in memory |
| **evicted**: dropped by the LRU or by process death | – | only the persisted snapshot is left (below) |

Rules for content authors:

- Use `collectAsStateWithLifecycle` for anything that costs while it is collected: sensors,
  location, network, `callbackFlow`s that register listeners.
- A plain `LaunchedEffect` over a passive in-process flow, such as `DataStore.data`, may stay
  subscribed while parked. It costs nothing until someone writes, and a write marks the session
  dirty. **A parked session never renders or pushes on its own.** A dirty parked session renders at
  its next wake.

### The first frame: answer now, wait a little for loads

Content declares what it is waiting for, so the host knows when the first frame is worth sending:

```kotlin
@Composable @RemoteComposable
fun ForecastWidget() {
  val settings by settingsStore.data.collectAsWidgetState(initial = null) // pending until first emit
  val forecast by produceWidgetState<Forecast?>(null) { value = repo.forecast() } // pending until set
  if (settings == null || forecast == null) ForecastPlaceholder() else Forecast(settings!!, forecast!!)
}
```

`collectAsWidgetState` and `produceWidgetState` are thin wrappers over `collectAsStateWithLifecycle`
and `produceState`. They register with a `LocalWidgetLoads` tracker until their first value arrives.
A request then answers in this order:

1. **If the session is warm or parked and clean, send its last document.** This takes
   microseconds.
2. **If it was evicted but a last-good document is on disk** (keyed by instance and params hash,
   through `RcDocumentCache` and `RcFileTemplateStore`), **send that at once.** This is
   stale-while-revalidate: re-create the session in the same request window and push the fresh
   version if its content hash differs (see "Waking from outside").
3. **Otherwise, settle.** Compose, then wait until `loads.pending == 0 && recomposer idle`, or until
   the **first-frame budget** runs out (default 250 ms; the host is waiting on its callback), and
   render what is there. Loads that miss the budget keep running only for the rest of the request's
   window (below) and go out as a push if they finish in time.

### Last-good state survives the process

These are written after each render that changes the content hash, off the main thread, and
coalesced:

- **the document bytes and their hash**, for step 2 above, and as the base a changeset is derived
  from;
- **saveable state.** Each session runs under a `SaveableStateRegistry` whose snapshot is stored as
  a proto, so a selected tab or a scroll index survives process death. App data stays in the app's
  own `DataStore`; this is only UI state;
- **the params.** Glance Wear already caches these, but its `WearWidgetCache` is internal, so the
  session keeps its own copy. A wake with no pending host request can then compose at the right size
  and with the right renderer version.

### Coalescing, skipping and budgets

- **Conflate.** While a render or push is in flight, further changes only mark the session dirty
  (as `rcDocumentStream` already does).
- **Skip pushes that change nothing.** Compare the new document's content hash with the last one
  delivered to the host. If they are equal, do not push. Every changeset already carries the next
  hash, so this check is free.
- **Rate-limit.** Each instance gets a minimum interval between pushes (for example 1 s, allowing a
  short burst) and an hourly budget. Changes over budget are folded into the next allowed push.
- **Respect the host's limits.** Pushes have 10 s, `onEvents` has 10 s, and documents are capped at
  400 KiB (check before sending; `RcWidgetImages` downsamples).

## Proposal A: a retained session per instance, parked between wakes (recommended)

A base class keeps a `RemoteDocumentSession` per `WidgetInstanceId` on the shared recomposer:

```kotlin
abstract class RcLiveWearWidget(
  private val policy: RcLivePolicy = RcLivePolicy(firstFrameBudget = 250.milliseconds),
) : GlanceWearWidget() {

  @Composable @RemoteComposable
  abstract fun Content(params: WearWidgetParams)

  final override suspend fun provideWidgetData(
    context: Context,
    params: WearWidgetParams,
  ): WearWidgetData = sessions.warm(context, params, policy.requestWindow) { firstFrame(policy) }
}
```

- **The session's key is the instance id.** A change in `params` (size, container, renderer
  version) recreates the session, because `RemoteDocumentSession` fixes its
  `RemoteCreationDisplayInfo` and profile when it is constructed.
- **Each render goes through the session.** Renders use `reuseUnchangedComponents` and
  `LocalKeyedComponentIds`, so only changed components re-record (RC_CHANGESETS.md, steps 3–4),
  then pass through `rc-widget-wear`'s `instantiate` path (frame, density, Wear profile, size
  folding).
- **Changesets go everywhere except SysUI.** The session publishes each version to an
  `RcStreamSource` (one per instance). The host gets the whole document. An `RcStreamSender` per
  follower gets changesets:
  - the app's own card (`RcWearTemplates.forApp`) through `RcStreamPlayer` in-process;
  - the phone companion over the Data Layer (`MessageClient` payloads are already stream frames);
  - the simulator and UI-builder previews over `rcStreamBinderChannel`.
  A follower keeps its session warm while it follows, which is fine, because the user is looking at
  it in the app.
- **The request window.** After answering the host, the session stays warm only for
  `policy.requestWindow` (for example 2 s) so that late loads can land. Then it parks. A late load
  that lands inside the window is pushed (API 37) or pulled (older), subject to the hash skip. One
  that misses it is dropped. The next wake recomposes, because the data is still dirty.
- **Memory.** Parked sessions are an LRU with a byte budget (a few instances, a few hundred KB each).
  Eviction keeps the persisted snapshot.

Costs: heap for retained compositions, and the complexity of making the request window and parking
correct. This option gives the most benefit: cheap incremental renders, real effects, changesets for
every player we control, and nothing running between wakes.

## Proposal B: no retained composition; compose from a snapshot each time

The simplest model, and the most robust against process death:

- Every request or trigger composes from nothing, seeded with the persisted saveable snapshot and an
  **in-memory or disk cache of the data the content last read** (a `WidgetDataCache` that
  `collectAsWidgetState` reads synchronously for its initial value). The first composition then
  already shows real data, and the settle gate rarely has to wait.
- The capture is the fork's `captureCommonRemoteDocumentInto` with the settle gate added: wait for
  pending loads and idle, up to the budget, not just idle.
- Changesets, where wanted, are **derived** with `RcChangeset.derive(lastDocument, nextDocument)`
  rather than captured from a recomposition. That is correct and only a little larger with keyed
  ids.
- After the capture, nothing is retained, so there is nothing to park.

Costs: a full composition per update (tens of ms on a watch for a typical widget), and a cache that
can be stale. It is a good first step: it fixes "`LaunchedEffect` loads never make it into the
document" with a small change, and Proposal A can replace it later without changing content code.

## Proposal C: a host extension that applies changesets in SysUI

This is for the case where SysUI itself should receive changesets. It needs Glance Wear and host
changes, so it is a proposal to upstream and should be gated.

- **Negotiate.** The host advertises support through `RendererVersion` or the provider
  `API_VERSION`, as RC_STREAM's `Hello.features` does. Without that capability, nothing changes.
- **Encode.** Add two fields to `WearWidgetRawContentProto` beside `rc_document`: `base_hash` (the
  content hash of the document the changeset applies to) and `changeset` (RC_CHANGESETS.md
  encoding). A push carries either a whole document or a changeset, never both. The sender chooses
  the changeset only if it is smaller and the host's last acknowledged hash equals `base_hash`.
- **Apply.** The host holds each instance's document as an `RcSlotTable`, applies the changeset,
  checks the resulting hash, and on any mismatch answers `UPDATE_ERROR_CODE_INVALID_REQUEST_ERROR`
  with a "resync" detail. The library then pushes the whole document, the way the stream's `Resync`
  works.
- **Why bother.** It would cut binder payload and parse cost on every update. It would also give
  the renderer the set of changed groups, so it can redraw only those. Every update today is a full
  decode of up to 400 KiB on the SysUI main path.

Until a host supports this, A and B send whole documents to SysUI, and C's encoder runs only for our
own followers.

## Proposal D: no composition when an update happens

This is the existing `rc-widget` path, worth stating as the baseline the others are compared with:
capture the **template** once, hoist all data into `RcNamedValues`, and on update only `bake` (or
`instantiate`) with new values. No `LaunchedEffect` or `DataStore` code runs at update time. A
trigger reads the store, bakes and pushes, with no composition at all. A value-only change is also
the smallest possible changeset: an `UPDATE` of the named-value operations.

It suits widgets whose structure is fixed. It fits poorly with content whose structure depends on
data (lists, conditional sections). A combination works well: Proposal A for structure, with named
values for high-frequency numbers, so most updates are value-only.

## Waking from outside the service

One API, borrowed by whatever has the process awake:

```kotlin
object RcWearWidgetUpdates {
  /**
   * Warms the sessions of [widget] (or just [instanceId]), runs [mutate], waits for them to settle
   * (budget), renders, and delivers each changed document: a push on API 37+, a pull request before.
   * Suspends until delivered, so the caller's component keeps the process alive for exactly as
   * long as the update needs. Unchanged documents are not sent.
   */
  suspend fun update(
    context: Context,
    widget: KClass<out RcLiveWearWidget>,
    instanceId: WidgetInstanceId? = null,
    mutate: suspend () -> Unit = {},
  ): RcWearUpdateResult
}
```

- **Callers** include a `CoroutineWorker` (periodic refresh, with backoff), FCM `onMessageReceived`
  or a `WearableListenerService` (phone pushed new data), a `goAsync()` receiver (an alarm, a time
  zone change), and the app's own UI after it writes a setting. Each runs `update` inside its own
  execution window. **No service is started, nothing runs in the foreground, and nothing is
  scheduled on the widget's behalf.**
- **`mutate`** is optional sugar for "write then refresh":
  `update(ctx, Forecast::class) { settingsStore.updateData { it.copy(units = C) } }`. Because the
  session's collector sees the write directly, the next render already has it, with no polling.
- **Choosing which instances to update.** `fetchActiveWidgets` lists the placed instances. An
  instance with no warm session and no persisted params cannot be pushed, so it gets a pull request
  instead. The host asks for its params on the next request.
- **Delivery reuses Glance Wear.** Call `triggerUpdate(context, instanceId)`, whose push path calls
  our `provideWidgetData`, which answers from the now-fresh session. That keeps the library on
  Glance Wear's own binder, timeouts and developer-mode behaviour, rather than reimplementing
  `IWearWidgetUpdateRequester`.
- **Pulls before API 37.** On a pull device, the host binds later. The session therefore keeps the
  fresh document (parked, clean) so that the eventual `onWidgetRequest` is answered by step 1 of the
  first-frame order. If the session was evicted first, step 2 still answers from disk.
- **`onEvents` is a hint, not a trigger.** Visibility batches arrive late. Use them to decide whether
  an instance is worth refreshing at all, for example skipping periodic work for instances that
  nobody has looked at in a day. Do not use them to start rendering.
- **`onRemoved`** drops the session, its stream source and its persisted snapshot.

## What runs, and when

| moment | what runs | how it ends |
|---|---|---|
| host `onWidgetRequest` | a session warms; the last document is sent, or the first frame within the budget | park after `requestWindow`, or earlier once loads are done and the result is delivered |
| `RcWearWidgetUpdates.update` from a worker, FCM or a receiver | a session warms, `mutate` runs, settle, render, hash check, push or pull | returns, and the caller's component finishes |
| the app shows the widget's card | the session is warm while the in-app player follows | the player leaves the composition |
| anything else | **nothing**: the recomposer is suspended, lifecycle collectors are cancelled, there are no bindings | – |

## Open questions

- **How long to settle.** The first-frame budget depends on how long SysUI waits for
  `updateWidgetContent` before it shows its own placeholder. That should be measured on the
  simulator's host (android-simulator) and on a watch rather than guessed.
- **The freezer.** Late pushes inside the request window assume the process is not frozen within
  about 2 s of the host unbinding. That should be verified on Wear 5 and 6. If it does not hold, the
  window should end at the callback, and late loads should be left for the next wake.
- **Several instances with identical content.** Two instances of one widget in the same container
  type could share a session and differ only in named values (Proposal D's split). Worth doing
  once a widget with many instances shows up.
- **Choosing between the restricted `WearWidgetData.captureRawContent` override and a public seam.**
  `rc-widget-wear` already overrides it under `@Suppress("RestrictedApi")`. Upstream, a supported
  "provide raw content" hook would make A and B safe across alphas.

## Order of work

1. **The settle gate and `collectAsWidgetState` / `produceWidgetState` in the one-shot capture
   (Proposal B).** This fixes effects that never land, without retaining anything.
2. **Last-good document and params on disk; send at once, then revalidate.**
3. **`RcWearWidgetUpdates.update`, with the hash skip and rate limits.**
4. **Retained sessions on a shared idle recomposer, with lifecycle parking and the LRU
   (Proposal A).**
5. **An `RcStreamSource` per instance, so in-app, companion and simulator followers get
   changesets.**
6. **Take Proposal C upstream, with measurements from 5.**
