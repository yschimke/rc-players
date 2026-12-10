# Wear widget sessions: long-lived, resumable compositions behind a Glance Wear widget

**Status:** Proposal A, phase 1, is built as `rc-widget/wear-live` (`rc-widget-wear-live`). It
works with Glance Wear's current AIDL and uses rc-players' own creation API, which is the only one
with a retained session. [Phase 1 as built](#phase-1-as-built) describes what it does and where it
differs from this proposal. Proposals B, C and D, and phase 2, are still proposals. This builds on
`RemoteDocumentSession` (the fork's retained composition), the stream (RC_STREAM.md), changesets
(RC_CHANGESETS.md) and `rc-widget-wear` (RC_WIDGETS.md).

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

## Developer patterns

### Asking for a slightly later first frame

A developer never names a time. They say only that the content is *not ready yet*, using whatever
state they already have. The library owns the budget, because the budget is a power decision: 0 ms
when it can answer from a warm session or from disk, about 250 ms for a cold first frame, and never
long enough for the network.

Three tiers, cheapest first:

1. **Nothing to declare: synchronous initial values.** A repository that exposes a `StateFlow`
   seeded from memory (`stateIn(processScope, SharingStarted.Eagerly, cached)`) gives
   `collectAsStateWithLifecycle()` a real first value during composition. The first frame is
   correct without any waiting. This is the pattern to recommend.
2. **`WaitFor(condition)`, a composable shaped like `BackHandler(enabled)`.** It holds the first
   frame while `condition` is false, up to the budget, and works with any loading idiom:

   ```kotlin
   val ui by viewModelLikeState.collectAsStateWithLifecycle()   // UiState.Loading | Ready
   WaitFor(ui !is UiState.Loading)
   val prefs by settingsStore.data.collectAsStateWithLifecycle(initialValue = null)
   WaitFor(prefs != null)
   ```

   `WaitFor` registers a hold in `LocalWidgetReadiness` while its condition is false and releases it
   when the condition turns true or when it leaves composition. The first frame is rendered when
   there are no holds and the recomposer is idle, or when the budget runs out, whichever comes
   first. `collectAsWidgetState` and `produceWidgetState` (above) are `WaitFor` built in.
3. **A suspend hook before composing, for coroutine code that is not Compose.**
   `override suspend fun prepare(context, params)` runs before the first composition of a wake, under
   the same budget (`withTimeoutOrNull`). It suits "warm the in-memory cache from disk". It does not
   suit "fetch from the network": a fetch belongs in a worker that then signals an update.

No implicit "quiescence" detection, such as watching effect dispatchers until they go quiet. It
cannot tell an I/O wait that is about to finish from a collector that will wait forever, so it
would make every frame pay the whole budget.

### Signalling that an update is needed

Every trigger reduces to one call. There are two forms:

```kotlin
interface RcWearWidgetUpdates {
  /** Fire and forget: mark dirty and coalesce. Only from a process that is already awake (foreground UI). */
  fun requestUpdate(widget: KClass<out RcLiveWearWidget>, instanceId: WidgetInstanceId? = null)
  /** Await delivery inside the caller's execution window (worker, receiver, listener service). */
  suspend fun update(widget: KClass<out RcLiveWearWidget>, instanceId: WidgetInstanceId? = null): RcWearUpdateResult
}
```

- **A WorkManager refresh job.** Fetch, write the store, then await the update inside `doWork`, so
  the worker's window covers the render and the push:

  ```kotlin
  override suspend fun doWork(): Result {
    val fresh = api.forecast() ?: return Result.retry()
    forecastStore.updateData { fresh }
    widgetUpdates.update(ForecastWidget::class)   // skipped if the document hash is unchanged
    return Result.success()
  }
  ```

  Use constraints (network, battery not low) and periods of 15 minutes or more. Use
  `onEvents`-based staleness to skip the work entirely when nobody has looked at the widget.
- **A ViewModel with write-behind caching.** The in-memory state is the UI's. The widget follows
  what is **persisted**, so the signal belongs to the flusher, not to each edit:

  ```kotlin
  private val pending = MutableStateFlow<Settings?>(null)
  init {
    viewModelScope.launch {
      pending.filterNotNull().debounce(500).collect { s ->
        store.updateData { s }
        widgetUpdates.requestUpdate(SettingsWidget::class)  // app is foreground: fire and forget is fine
      }
    }
  }
  ```

  Flush on `ProcessLifecycleOwner` `ON_STOP` as well, because a write-behind cache that dies with
  the process loses the edit and the widget update with it. If the repository is the single source
  of truth (a process-wide `StateFlow` that both the ViewModel and the widget read), a warm widget
  session would see unflushed edits. That is fine to show in an in-app follower, but pushes to SysUI
  still happen only at the coalesced moments.
- **A store that announces its own writes.** `forecastStore.notifying(widgetUpdates,
  ForecastWidget::class)` wraps `updateData` so that a successful write calls `requestUpdate`. Use it
  when writes come from many places; the coalescing below keeps it cheap.
- **FCM, Data Layer, alarms.** These are the worker pattern: write, then `update(...)` inside the
  callback's window.

`requestUpdate` from a background context with no component running is a bug: the process may be
frozen before the coalesced render runs. Debug builds log it, using `ProcessLifecycleOwner` state as
the check.

### Many triggers at once

All triggers go to one **coordinator** per process, an actor on the widget recomposer's
single-threaded dispatcher. Nothing else touches sessions.

- **One state machine per instance:** `Clean → Dirty → Rendering → Delivering → Clean`. A trigger
  only increments the instance's `requestedGeneration` and wakes the coordinator. A trigger that
  arrives while it is rendering or delivering leaves the instance dirty, so exactly one more pass
  follows, never one per trigger.
- **Awaiters share a pass.** `update()` records the generation at the moment of the call and
  resumes when a pass whose generation is greater than or equal to it has been delivered (or skipped
  as unchanged). Five concurrent workers get one render and one push.
- **Never send an older version after a newer one.** Each rendered document carries its
  generation. Deliveries for an instance are serialized (one in flight). A result is sent only if
  it is still the newest. A host pull (`onWidgetRequest`) is answered from the newest rendered
  version, or joins the pass in flight, and never starts a second render.
- **Data writes stay atomic where they already are.** `DataStore.updateData` is a serialized
  transform. Read-modify-write outside it is the developer's race, not the coordinator's.
  Composition state is changed only on the coordinator's dispatcher or through
  `Snapshot.withMutableSnapshot`.
- **Cancellation is per awaiter.** A worker stopped by the system cancels its own await, not the
  pass. If no awaiter is left and no window is open, the pass finishes the render it is in, parks,
  and leaves the instance dirty for the next wake.
- **Param changes.** The session key includes the params hash, so a resize while a pass is running
  makes that pass's result stale, and it is dropped.
- **Rate limit and budget.** A token bucket per instance sits in front of delivery. Over budget,
  the instance stays dirty and is folded into the next allowed pass.
- **One process.** Workers and listeners run in the widget's process by default. An app that
  splits processes routes triggers to the widget process (a bound service) and uses multi-process
  `DataStore`. The coordinator does not span processes.

## The system contract: today's AIDL first, changes later

### Phase 1: nothing changes in SysUI

Everything in Proposals A, B and D, the patterns above and the coordinator works with the current
AIDL. Phase 1 uses only:

- `IWearWidgetProvider.onWidgetRequest` / `IWearWidgetCallback.updateWidgetContent` with a whole
  document;
- `IWearWidgetUpdateRequester.requestUpdate` (push, API 37+) through `GlanceWearWidget.triggerUpdate`,
  and the legacy `TileUpdateRequesterService` pull below 37;
- `onAdded` / `onRemoved` / `onEvents` as hints.

The limits phase 1 accepts:

- whole documents to SysUI on every update, even when the content hash shows only a small change
  (changesets go only to followers);
- no way to say "this is a placeholder, a better frame is coming", so a late load costs a second
  push;
- no live visibility, so "warm while visible" is impossible and warmth comes only from requests and
  triggers;
- pull-only devices update only when the host chooses to bind.

Changes to the content's extras `Bundle` stay additive and are ignored by today's host. The library
may already write keys such as `rc.content_hash` and `rc.generation` there, so phase 2 needs no
change on the app side.

### Phase 2: proposed contract changes, each negotiated and each falling back to phase 1

Each change is gated on a host capability (`RendererVersion` or the provider `API_VERSION`). Older
hosts keep the phase 1 behaviour.

| change | what it removes | sketch |
|---|---|---|
| **Changeset updates** (Proposal C) | whole-document decode and binder copies | `base_hash` and `changeset` in the content proto; resync error leads to a whole document |
| **Provisional content** | a second full push for a late load | `provisional = true` with a deadline: the host shows it, and keeps the binding (or the request) open until the follow-up arrives or the deadline passes |
| **Live visibility** | guessing; batched after-the-fact `onEvents` | `onVisibilityChanged(instance, visible)`, so a session is warm only while the widget is on screen and parked otherwise |
| **Value-only updates** | recomposing and resending for a changed number | push `RcNamedValues` for an instance; the host writes them into the document it holds (Proposal D, through the system) |
| **Acknowledged hash** | pushing what the host already shows | the host's callback returns the content hash it holds; the coordinator skips equal pushes and picks the changeset base |
| **Update budget feedback** | the app guessing the rate limit | the host reports remaining push budget, or throttles with an explicit error the coordinator backs off on |

Order of value: acknowledged hash and changesets first (largest steady-state saving), then live
visibility (most power), then provisional content, then value-only updates.

## What runs, and when

| moment | what runs | how it ends |
|---|---|---|
| host `onWidgetRequest` | a session warms; the last document is sent, or the first frame within the budget | park after `requestWindow`, or earlier once loads are done and the result is delivered |
| `RcWearWidgetUpdates.update` from a worker, FCM or a receiver | a session warms, `mutate` runs, settle, render, hash check, push or pull | returns, and the caller's component finishes |
| the app shows the widget's card | the session is warm while the in-app player follows | the player leaves the composition |
| anything else | **nothing**: the recomposer is suspended, lifecycle collectors are cancelled, there are no bindings | – |

## Phase 1 as built

`rc-widget/wear-live` implements Proposal A against today's AIDL. This is the public surface:

```kotlin
class Forecast : RcLiveWearWidget(RcLivePolicy(firstFrameBudget = 250.milliseconds)) {
  @Composable @RemoteComposable
  override fun Content(params: WearWidgetParams) {
    val settings by settingsStore.data.collectAsWidgetState(initial = null) // holds the first frame
    val ui by repo.state.collectAsStateWithLifecycle()                        // follows the session
    WaitFor(ui !is UiState.Loading)
    RemoteText((settings?.title ?: "…").rs)
  }
}

class ForecastService : GlanceWearWidgetService() { override val widget = Forecast() }

// From a CoroutineWorker, FCM or a Data Layer listener: suspends until delivered.
RcWearWidgetUpdates(context).update(Forecast()) { settingsStore.updateData { it.copy(units = C) } }
// From the foreground app after a write: coalesced, does not wait.
RcWearWidgetUpdates(context).requestUpdate(Forecast())
// An in-app card or a companion: the document, then a changeset per change, while collected.
RcWearWidgetUpdates(context).follow(Forecast(), instanceId)
```

What it does:

- **One coordinator per process** (`RcWearLiveRuntime`) runs on a single thread and owns every
  session. Host requests, updates and followers all go through it. Each update raises a generation.
  One pass at a time renders the newest state and delivers it, and every caller covered by that
  pass resumes. A caller that is cancelled stops waiting, but the pass it joined carries on.
- **First frame.** A request is answered in this order:
  1. the last render, when nothing changed and no recomposition is pending;
  2. otherwise the saved template, instantiated for the params and revalidated in the request
     window;
  3. otherwise after settling: no `WaitFor` holds and the recomposer is idle, up to
     `firstFrameBudget`.
  A load that lands later inside `requestWindow` is pushed. So is any other change the session
  composes in that window after the answer went out, such as a plain `collectAsStateWithLifecycle`
  that holds nothing but catches up after a wake. It is rendered, and pushed if the document
  differs, whether or not in-app followers are also watching.
- **Waiting at each wake, for the first value only.** `collectAsWidgetState` holds the frame
  again at every wake, not just the first. Parking stopped its collector, so the value it last
  showed may be stale (a `DataStore` written while parked). The hold is taken before the lifecycle
  restarts collectors, and it is released by that subscription's **first** value, after the value
  has been applied as a snapshot change, so `settle` also waits for it to be composed. Later values
  are ordinary changes and are never waited for, so a flow that keeps emitting cannot hold a wake
  open. A host request that wakes a parked session is answered at once with the last render, and
  the fresh value is pushed if it differs. Waking and parking are serialized (each hops to the main
  thread for the lifecycle), and a session never parks while a request is being answered.
  `produceWidgetState` runs once per composition, not per wake; use `collectAsWidgetState` for data
  that should be read fresh each time.
- **Session cap.** Past `maxSessions`, the least recently used cold sessions are disposed. A
  session being created for a request is never the one evicted, so the cap can be exceeded briefly
  while every other session is warm; the excess is reclaimed as sessions park. A disposed session's teardown renders nothing, and its
  recomposer-state collector is cancelled with it.
- **Parking.** The session's frame clock sends frames only while the session is warm. Its lifecycle
  is `RESUMED` while warm and `CREATED` while parked, so `collectAsStateWithLifecycle` stops. The
  global snapshot write observer, which a headless process needs before collector writes reach a
  recomposer, is registered only while some session is warm. A change made while parked waits for
  the next wake.
- **The runaway guard.** `frameBudget` caps the frames between two idle points. Content that never
  goes idle is rendered as it stands once the budget is spent.
- **Delivery** goes through `GlanceWearWidget.triggerUpdate`: a push on API 37+, a pull request
  before. The push asks `provideWidgetData` again, which is answered from the fresh render without
  extending the session's warm time. A template equal to the one last delivered is not sent, and
  pushes to one instance are at least `minPushInterval` apart.
- **Saved state.** The params (in Glance Wear's request encoding) and the last template are stored
  under `noBackupFilesDir/rc-wear-live`, written to a temporary file and renamed into place.
  `onRemoved` deletes them.
- **The document path** is `rc-widget-wear`'s own. Content is composed inside
  `RcWearTemplateContainer` (the CMP binding) and rendered as a template. Then
  `RcWearWidgetTemplate.instantiate` writes the watch's frame in and adapts the result to the Wear
  widget profile. A live widget therefore plays wherever a template does.

Where it differs from the proposal:

- **A recomposer per session, not one shared.** They all run on one thread. A suspended recomposer
  costs nothing, and per-session idle and frame budgets are simpler to get right.
- **Followers are one-way and see the template's default frame** (a large Default host). That is
  right for an in-app card. A follower that needs a specific watch's frame waits for a stream
  `Display` message.
- **Not yet built:** saveable UI state across process death (`SaveableStateRegistry`), an hourly
  push budget, and a debug-build warning for `requestUpdate` from a background process.

The tests (`RcLiveWearWidgetTest`, Robolectric) cover:
- a short load landing in the first frame;
- a slow load answered at once and pushed when it lands;
- five concurrent updates making one push;
- an unchanged document not being pushed;
- a parked session ending its collector, and a change made while parked going out at the next
  update, after which the session parks again;
- a wake waiting for a store-like flow's first value (a write made while parked is pushed, not
  reported unchanged), a flow that keeps emitting not holding the wake past its first value, and a
  host request on wake answered at once and then pushed the fresh value;
- a restarted process answering from the saved template and pushing the fresh one;
- content that never goes idle being rendered within its frame budget;
- a follower getting `Start`, a `Document`, then a `Changeset`;
- the document validating against the Wear widget profile.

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
