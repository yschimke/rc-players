@file:Suppress("RestrictedApi", "RestrictedApiAndroidX")

package ee.schimke.composeai.rcwidget.wear.live

import android.content.Context
import android.util.Log
import androidx.compose.runtime.snapshots.ObserverHandle
import androidx.compose.runtime.snapshots.Snapshot
import androidx.glance.wear.GlanceWearWidgetManager
import androidx.glance.wear.core.WearWidgetParams
import androidx.glance.wear.core.WearWidgetRawContent
import androidx.glance.wear.core.WidgetInstanceId
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import ee.schimke.composeai.rcplayer.editstream.RcStreamSender
import ee.schimke.composeai.rcplayer.editstream.RcStreamSource
import ee.schimke.composeai.rcwidget.wear.RcWearWidgetTemplate
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Where a live widget's documents go, and which of its instances the watch has placed. */
internal interface RcWearLiveHost {
  suspend fun activeInstances(context: Context, widget: RcLiveWearWidget): List<WidgetInstanceId>

  /**
   * Sends [instanceId]'s current document to the host. Through Glance Wear this is a push on API
   * 37+ (which asks [RcLiveWearWidget.provideWidgetData], answered from the fresh session) and a
   * pull request before.
   */
  suspend fun deliver(context: Context, widget: RcLiveWearWidget, instanceId: WidgetInstanceId)
}

internal object GlanceWearLiveHost : RcWearLiveHost {
  override suspend fun activeInstances(
    context: Context,
    widget: RcLiveWearWidget,
  ): List<WidgetInstanceId> =
    GlanceWearWidgetManager(context).fetchActiveWidgets(widget::class).map { it.instanceId }

  override suspend fun deliver(
    context: Context,
    widget: RcLiveWearWidget,
    instanceId: WidgetInstanceId,
  ) {
    widget.triggerUpdate(context, instanceId)
  }
}

/**
 * The process's live widget coordinator: owns every [RcWearLiveSession], on one thread, and is the
 * only thing that touches them. Host requests ([answer]), updates ([refresh]) and followers
 * ([follow]) all come through it, so concurrent triggers coalesce instead of racing.
 *
 * Per instance, a trigger only raises the generation it asks for; one pass at a time renders the
 * newest state and delivers it, and every caller whose generation that pass covered resumes. A
 * caller that is cancelled stops waiting; the pass it joined carries on for the others.
 */
internal class RcWearLiveRuntime(
  private val context: Context,
  private val host: RcWearLiveHost,
  private val store: RcWearLiveStore,
  // Monotonic, in the same time base as `delay`.
  private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
  private val thread = Dispatchers.Default.limitedParallelism(1)
  private val scope = CoroutineScope(SupervisorJob() + thread)

  // In access order: the first is the least recently used, for eviction.
  private val entries = LinkedHashMap<String, Entry>(8, 0.75f, true)

  // Snapshot writes from outside a composition (a collector's state, a callback) reach a recomposer
  // only once applied, and in a process with no UI nothing applies them. Observed only while a
  // session is warm, so a parked process does not even notice writes.
  private val applies = Channel<Unit>(Channel.CONFLATED)
  private var writeObserver: ObserverHandle? = null

  init {
    scope.launch { for (apply in applies) Snapshot.sendApplyNotifications() }
  }

  private inner class Entry(val id: WidgetInstanceId) {
    var widget: RcLiveWearWidget? = null
    var params: WearWidgetParams? = null
    var session: RcWearLiveSession? = null
    var template: ByteArray? = null
    var raw: WearWidgetRawContent? = null
    var deliveredTemplate: ByteArray? = null
    var lastPushAt: Long = Long.MIN_VALUE / 2
    /** Documents delivered so far, by any pass: what [update] compares to see its change go out. */
    var pushes = 0L
    var requested = 0L
    var completed = 0L
    var pass: Deferred<RcWearUpdateOutcome>? = null
    /** A pass is handing the document to the host, which asks for it again (Glance's push). */
    var delivering = false
    var warm = false
    /** Host requests being answered: a session never parks under one. */
    var answering = 0
    var warmUntil = 0L
    var parkJob: Job? = null
    var revalidating: Job? = null
    var source: RcStreamSource? = null
    val followers = LinkedHashMap<RcStreamSender, SendChannel<RcStreamMessage.Downstream>>()
    var followerRender: Job? = null
    /**
     * Held while a host request is answered and while a session is created or replaced: starting
     * one suspends (its lifecycle moves on the main thread), so the single-thread dispatcher alone
     * would let a second request with other params (a resize) dispose it mid-start.
     */
    val sessionLock = Mutex()
    /** Set under [sessionLock] when the widget is removed: nothing may start or render it again. */
    var removed = false

    val policy: RcLivePolicy
      get() = widget?.policy ?: DEFAULT_POLICY
  }

  private fun entry(id: WidgetInstanceId): Entry =
    entries.getOrPut(id.flattenToString()) { Entry(id) }

  /**
   * The document for a host request, as soon as there is one worth sending:
   * 1. the session's last render, when nothing changed since;
   * 2. for an instance with no session, its saved template, revalidated by a fresh session in the
   *    background and pushed if it differs;
   * 3. otherwise the first frame, after waiting up to the policy's budget for content that holds
   *    it ([WaitFor]); content still loading after that is pushed if it lands in the request window.
   *
   * Null when the content can't be made playable as a Wear widget.
   */
  suspend fun answer(widget: RcLiveWearWidget, params: WearWidgetParams): WearWidgetRawContent? =
    withContext(thread) {
      val e = entry(params.instanceId)
      e.widget = widget
      e.answering++
      try {
        answer(e, widget, params)
      } finally {
        e.answering--
        // A change that landed while the answer was rendering (and so was not scheduled on its
        // own) still reaches the host, as after an update pass.
        if (e.answering == 0 && e.session?.isClean == false && now() < e.warmUntil) revalidate(e)
        // Cleanup runs even for a request cancelled mid-wake, which would otherwise leave the
        // session warm with no park job to stop it.
        withContext(NonCancellable) { maybePark(e) }
      }
    }

  private suspend fun answer(
    e: Entry,
    widget: RcLiveWearWidget,
    params: WearWidgetParams,
  ): WearWidgetRawContent? {
      // Our own push asking for what it just rendered: not a host request, so it wakes nothing.
      if (e.delivering && e.session?.params == params) e.raw?.let { return delivered(e, it) }
      return e.sessionLock.withLock { answerLocked(e, widget, params) }
  }

  private suspend fun answerLocked(
    e: Entry,
    widget: RcLiveWearWidget,
    params: WearWidgetParams,
  ): WearWidgetRawContent? {
      if (e.removed) return null
      if (e.params != params) {
        e.params = params
        store.saveParams(params)
      }
      val hadSession = e.session?.params == params
      val session = ensureSession(e, widget, params)
      warm(e, e.policy.requestWindow)

      e.raw
        ?.takeIf { hadSession && session.isIdle && session.isClean }
        ?.let {
          // Woken parked: the last render is sent now, and a subscription's fresh value, when it
          // comes, is pushed if it changed anything.
          if (session.readiness.holds.value > 0) revalidate(e)
          return delivered(e, it)
        }

      if (!hadSession) {
        val saved = e.template ?: store.loadTemplate(e.id)
        val raw = saved?.let { instantiate(it, params) }
        if (saved != null && raw != null) {
          e.template = saved
          e.raw = raw
          revalidate(e)
          return delivered(e, raw)
        }
      }

      val settled = session.settle(e.policy.firstFrameBudget)
      val raw = renderNow(e)
      if (!settled) revalidate(e)
      return raw?.let { delivered(e, it) }
  }

  private fun delivered(e: Entry, raw: WearWidgetRawContent): WearWidgetRawContent {
    e.deliveredTemplate = e.template
    return raw
  }

  private fun finish(e: Entry, target: Long, outcome: RcWearUpdateOutcome): RcWearUpdateOutcome {
    e.completed = target
    return outcome
  }

  /** [e]'s session for [params], started if need be; null once the widget is removed. */
  private suspend fun currentSession(
    e: Entry,
    widget: RcLiveWearWidget,
    params: WearWidgetParams,
  ): RcWearLiveSession? = e.sessionLock.withLock { if (e.removed) null else ensureSession(e, widget, params) }

  private class Render(val raw: WearWidgetRawContent?)

  /**
   * Renders [session] if it is still [e]'s; null if a host request replaced it, or the widget was
   * removed, while the caller was settling it.
   */
  private suspend fun renderIfCurrent(e: Entry, session: RcWearLiveSession): Render? =
    e.sessionLock.withLock {
      if (e.removed || e.session !== session) null else Render(renderNow(e))
    }

  /**
   * After answering early (from disk, or before held content was ready): once the session settles
   * within the request window, deliver its render if it differs from what the host has.
   */
  private fun revalidate(e: Entry) {
    if (e.revalidating?.isActive == true) return
    e.revalidating =
      scope.launch {
        // Repeats while the request window is open and something changed during the last pass,
        // after it read its document (while the push was in flight, say).
        do {
          val left = (e.warmUntil - now()).coerceAtLeast(0L).milliseconds
          val session = e.session ?: return@launch
          if (!session.settle(left)) return@launch
          refresh(e)
        } while (e.session?.isClean == false && now() < e.warmUntil)
      }
  }

  /**
   * Brings [e] up to date and delivers it if it changed; returns what was done. With [pushesBefore]
   * ([pushes] as of the caller's change), a document another pass already delivered since then
   * counts as pushed: a change applied while the session is warm can be pushed by the request
   * window's revalidation before this pass starts, and this pass then finds the host has it.
   */
  suspend fun refresh(
    widget: RcLiveWearWidget,
    id: WidgetInstanceId,
    pushesBefore: Long? = null,
  ): RcWearUpdateOutcome =
    withContext(thread) {
      val e = entry(id)
      e.widget = widget
      val outcome = refresh(e)
      if (outcome == RcWearUpdateOutcome.UNCHANGED && pushesBefore != null && e.pushes > pushesBefore) {
        RcWearUpdateOutcome.PUSHED
      } else {
        outcome
      }
    }

  /** Documents delivered to [id] so far, by any pass. */
  private suspend fun pushes(id: WidgetInstanceId): Long =
    withContext(thread) { entries[id.flattenToString()]?.pushes ?: 0L }

  private suspend fun refresh(e: Entry): RcWearUpdateOutcome {
    val generation = ++e.requested
    var outcome = RcWearUpdateOutcome.UNCHANGED
    while (e.completed < generation) {
      val pass = e.pass ?: scope.async { runPass(e) }.also { e.pass = it }
      outcome = pass.await()
    }
    return outcome
  }

  private suspend fun runPass(e: Entry): RcWearUpdateOutcome {
    val target = e.requested
    try {
      val widget = checkNotNull(e.widget)
      val params = e.params ?: store.loadParams(context, e.id)?.also { e.params = it }
      if (params == null) {
        // Never asked for by a host in this install: it sends params with its next request.
        host.deliver(context, widget, e.id)
        e.completed = target
        return RcWearUpdateOutcome.PULL_REQUESTED
      }
      // A host request may replace the session (a resize) while this pass settles it: the pass
      // then starts over on the new one rather than rendering a session that is going away.
      var attempts = 0
      pass@ while (true) {
        // The latest params: a retry after a resize uses the resized session, not the old size.
        val session =
          currentSession(e, widget, e.params ?: params)
            ?: return finish(e, target, RcWearUpdateOutcome.UNCHANGED)
        warm(e, Duration.ZERO)
        Snapshot.sendApplyNotifications()
        session.settle(e.policy.updateSettleBudget)
        val first = renderIfCurrent(e, session)
        if (first == null) {
          if (++attempts < MAX_PASS_ATTEMPTS) continue@pass
          return finish(e, target, RcWearUpdateOutcome.FAILED)
        }
        if (first.raw == null) return finish(e, target, RcWearUpdateOutcome.UNPLAYABLE)
        if (e.template != null && e.template.contentEquals(e.deliveredTemplate)) {
          return finish(e, target, RcWearUpdateOutcome.UNCHANGED)
        }
        val wait = e.lastPushAt + e.policy.minPushInterval.inWholeMilliseconds - now()
        if (wait > 0) {
          delay(wait)
          // What changed while held back goes out in this push, unless it can't be played or the
          // host already has it.
          if (!session.isClean) {
            val again = renderIfCurrent(e, session)
            if (again == null) {
              if (++attempts < MAX_PASS_ATTEMPTS) continue@pass
              return finish(e, target, RcWearUpdateOutcome.FAILED)
            }
            if (again.raw == null) return finish(e, target, RcWearUpdateOutcome.UNPLAYABLE)
            if (e.template?.contentEquals(e.deliveredTemplate) == true) {
              return finish(e, target, RcWearUpdateOutcome.UNCHANGED)
            }
          }
        }
        break
      }
      e.lastPushAt = now()
      e.delivering = true
      try {
        host.deliver(context, widget, e.id)
      } finally {
        e.delivering = false
      }
      e.pushes++
      e.completed = target
      return RcWearUpdateOutcome.PUSHED
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (error: Throwable) {
      Log.w(TAG, "Update of ${e.id} failed", error)
      e.completed = target
      return RcWearUpdateOutcome.FAILED
    } finally {
      e.pass = null
      // A change that landed after this pass read its document, inside a host request's window,
      // still reaches the host.
      if (e.session?.isClean == false && now() < e.warmUntil) revalidate(e)
      maybePark(e)
    }
  }

  /** The session's current render, instantiated for the widget's params; null if unplayable. */
  private suspend fun renderNow(e: Entry): WearWidgetRawContent? {
    val session = checkNotNull(e.session)
    val rendered = session.render()
    val template = rendered.template
    if (e.raw != null && e.template?.contentEquals(template) == true) return e.raw
    val raw = instantiate(template, session.params)
    e.template = template
    e.raw = raw
    store.saveTemplate(e.id, template)
    e.source?.publish(template, rendered.captured)?.forEach { (sender, messages) ->
      e.followers[sender]?.let { channel -> messages.forEach { channel.trySend(it) } }
    }
    return raw
  }

  private suspend fun instantiate(template: ByteArray, params: WearWidgetParams) =
    RcWearWidgetTemplate.instantiate(context, template, params)

  private suspend fun ensureSession(
    e: Entry,
    widget: RcLiveWearWidget,
    params: WearWidgetParams,
  ): RcWearLiveSession {
    e.session?.takeIf { it.params == params }?.let { return it }
    e.session?.let { old ->
      e.session = null
      old.dispose()
    }
    e.raw = null
    val session = RcWearLiveSession(params, widget, scope, e.policy.frameBudget)
    session.onChanged = { onChanged(e) }
    e.warm = false
    // Published only once started: a start that fails or is cancelled (its request went away
    // mid-lifecycle hop) leaves no half-built session for the next request to reuse.
    try {
      session.start()
    } catch (failure: Throwable) {
      withContext(NonCancellable) { session.dispose() }
      throw failure
    }
    e.session = session
    sessionsStarted++
    // The new session is about to answer: it is never the one evicted to make room for itself.
    evict(e.policy.maxSessions, keep = e)
    return session
  }

  private fun onChanged(e: Entry) {
    if (e.followers.isNotEmpty()) renderForFollowers(e)
    // A change inside a host request's window, after the answer went out (a collector restarted on
    // wake that emits without holding the frame, say), is pushed if it changes the document,
    // whether or not followers are also watching.
    if (e.warm && e.answering == 0 && e.pass == null && now() < e.warmUntil) revalidate(e)
  }


  private fun renderForFollowers(e: Entry) {
    if (e.followerRender?.isActive == true) return
    e.followerRender =
      scope.launch {
        val session = e.session ?: return@launch
        // Repeats while followers watch and the session changed again during the last render:
        // such a change found this job active and was not scheduled separately.
        do {
          session.settle(e.policy.firstFrameBudget)
          if (!session.isClean && renderIfCurrent(e, session) == null) return@launch
        } while (!session.isClean && e.session === session && e.followers.isNotEmpty())
      }
  }

  private suspend fun warm(e: Entry, window: Duration) {
    val session = checkNotNull(e.session)
    if (!e.warm) {
      e.warm = true
      if (writeObserver == null) {
        writeObserver = Snapshot.registerGlobalWriteObserver { applies.trySend(Unit) }
      }
      Snapshot.sendApplyNotifications()
      session.warm()
    }
    e.warmUntil = maxOf(e.warmUntil, now() + window.inWholeMilliseconds)
    e.parkJob?.cancel()
    e.parkJob =
      scope.launch {
        delay((e.warmUntil - now()).coerceAtLeast(0L))
        maybePark(e)
      }
  }

  private suspend fun maybePark(e: Entry) {
    if (
      !e.warm ||
        now() < e.warmUntil ||
        e.answering > 0 ||
        e.pass != null ||
        e.followers.isNotEmpty()
    )
      return
    e.warm = false
    e.session?.park()
    // Sessions created past the cap while the others were warm are reclaimed once they park.
    evict(e.policy.maxSessions)
    releaseWriteObserverIfCold()
  }

  private fun releaseWriteObserverIfCold() {
    if (entries.values.none { it.warm }) {
      writeObserver?.dispose()
      writeObserver = null
    }
  }

  private suspend fun evict(maxSessions: Int, keep: Entry? = null) {
    val live = entries.values.filter { it.session != null }
    var excess = live.size - maxSessions
    for (e in live) {
      if (excess <= 0) break
      // Never one being answered or started: its request would resume on a disposed session.
      if (
        e === keep ||
          e.answering > 0 ||
          e.warm ||
          e.pass != null ||
          e.followers.isNotEmpty() ||
          !e.sessionLock.tryLock()
      )
        continue
      try {
        // Cleared before disposal suspends, so a request arriving meanwhile starts a new session
        // rather than warming this one.
        val session = e.session ?: continue
        e.session = null
        session.dispose()
        excess--
      } finally {
        e.sessionLock.unlock()
      }
    }
  }

  /** Every instance of [widget] the host has placed, and those this process already knows. */
  suspend fun instancesOf(widget: RcLiveWearWidget): List<WidgetInstanceId> {
    val placed =
      runCatching { host.activeInstances(context, widget) }
        .onFailure { Log.w(TAG, "Could not list placed widgets", it) }
        .getOrDefault(emptyList())
    val known = withContext(thread) {
      entries.values.filter { it.widget?.let { w -> w::class == widget::class } == true }.map { it.id }
    }
    return (placed + known).distinct()
  }

  /**
   * Runs [mutate], then refreshes [instanceId] (or every instance of [widget]). An instance pushed
   * at any point after [mutate] began reports [RcWearUpdateOutcome.PUSHED], whichever pass did it.
   */
  suspend fun update(
    widget: RcLiveWearWidget,
    instanceId: WidgetInstanceId?,
    mutate: suspend () -> Unit = {},
  ): Map<WidgetInstanceId, RcWearUpdateOutcome> {
    val ids = instanceId?.let(::listOf) ?: instancesOf(widget)
    val before = ids.associateWith { pushes(it) }
    mutate()
    return coroutineScope {
      ids.map { id -> async { id to refresh(widget, id, before.getValue(id)) } }.awaitAll().toMap()
    }
  }

  fun requestUpdate(widget: RcLiveWearWidget, instanceId: WidgetInstanceId?) {
    scope.launch { update(widget, instanceId) }
  }

  /**
   * [id]'s versions as a one-way stream: its current document, then a changeset per change, while
   * collected. A follower keeps the session warm, so collect only while it is on screen.
   */
  fun follow(widget: RcLiveWearWidget, id: WidgetInstanceId): Flow<RcStreamMessage.Downstream> =
    channelFlow {
        val channel = this
        // Set as soon as the follower is registered, so cancellation at any point after that,
        // even while the first render is still being made, unregisters it.
        var sender: RcStreamSender? = null
        try {
          withContext(thread) {
            val e = entry(id)
            e.widget = widget
            val source = e.source ?: RcStreamSource().also { e.source = it }
            if (source.latest == null) e.template?.let { source.publish(it) }
            val connected = source.connect(oneWay = true)
            e.followers[connected] = channel
            sender = connected
            connected.start().forEach { channel.trySend(it) }
            val params = e.params ?: store.loadParams(context, id)?.also { e.params = it }
            if (params != null) {
              val session = currentSession(e, widget, params)
              if (session != null) {
                warm(e, Duration.ZERO)
                session.settle(e.policy.firstFrameBudget)
                if (!session.isClean || e.template == null) renderIfCurrent(e, session)
              }
            }
          }
          awaitClose()
        } finally {
          sender?.let { connected ->
            scope.launch {
              val e = entry(id)
              e.followers.remove(connected)
              connected.close()
              maybePark(e)
            }
          }
        }
      }
      .buffer(Channel.UNLIMITED)

  /** Drops [id]'s session and saved state: the widget was removed. */
  suspend fun forget(id: WidgetInstanceId) =
    withContext(thread) {
      entries.remove(id.flattenToString())?.let { e ->
        // Waits out a request or session start in flight, so none publishes a session into the
        // removed entry or saves its files again after they are deleted below.
        e.sessionLock.withLock {
          e.removed = true
          e.parkJob?.cancel()
          e.revalidating?.cancel()
          e.followerRender?.cancel()
          e.session?.let { session ->
            e.session = null
            session.dispose()
          }
        }
        e.followers.values.forEach { it.close() }
      }
      releaseWriteObserverIfCold()
      store.forget(id)
    }

  /** For tests: whether [id]'s session is warm, and how many sessions are retained. */
  internal suspend fun isWarm(id: WidgetInstanceId): Boolean =
    withContext(thread) { entries[id.flattenToString()]?.warm == true }

  /** For tests: whether [id]'s session has finished parking (its collectors are stopped). */
  internal suspend fun isParked(id: WidgetInstanceId): Boolean =
    withContext(thread) {
      val e = entries[id.flattenToString()]
      e != null && !e.warm && e.session?.isParked != false
    }

  internal suspend fun observesWrites(): Boolean = withContext(thread) { writeObserver != null }

  /** For tests: how many sessions have been started, across instances. */
  internal var sessionsStarted = 0
    private set

  internal suspend fun retainedSessions(): Int =
    withContext(thread) { entries.values.count { it.session != null } }

  /** Disposes every session; the returned job completes once they are. */
  fun close(): Job =
    scope.launch {
      entries.values.forEach { e ->
        e.parkJob?.cancel()
        e.revalidating?.cancel()
        e.followerRender?.cancel()
        e.pass?.cancel()
        val session = e.session
        e.session = null
        session?.dispose()
      }
      entries.clear()
      writeObserver?.dispose()
      writeObserver = null
      applies.close()
    }

  private companion object {
    const val TAG = "RcWearLive"
    val DEFAULT_POLICY = RcLivePolicy()
    /** Times an update pass starts over because its session was replaced under it. */
    const val MAX_PASS_ATTEMPTS = 3
  }
}
