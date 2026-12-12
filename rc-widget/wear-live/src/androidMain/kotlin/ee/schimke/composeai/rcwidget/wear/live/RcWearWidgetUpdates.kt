package ee.schimke.composeai.rcwidget.wear.live

import android.content.Context
import androidx.glance.wear.core.WidgetInstanceId
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import kotlinx.coroutines.flow.Flow

/** What an update did for one widget instance. */
public enum class RcWearUpdateOutcome {
  /**
   * A changed document was sent to the host (a push on API 37+, a pull request before) after the
   * update began: by this update's pass, or by one already under way that carried its change.
   */
  PUSHED,
  /** The document was the one the host already has: nothing was sent. */
  UNCHANGED,
  /** The instance has never been asked for here, so the host was asked to request it. */
  PULL_REQUESTED,
  /** The content can't be made playable as a Wear widget; the host keeps what it has. */
  UNPLAYABLE,
  /** Rendering or delivering failed; the instance is updated at its next wake. */
  FAILED,
}

/**
 * Wakes live widgets from outside their service: a `CoroutineWorker`, an FCM message, a Data Layer
 * listener, a receiver, or the app's own UI after it writes a setting.
 *
 * An update borrows its caller's execution window. [update] suspends until every changed document
 * is delivered, so the caller's component keeps the process awake for exactly as long as that
 * takes; nothing is started, scheduled or run in the foreground on the widget's behalf.
 *
 * Concurrent updates of one instance coalesce: each asks for the newest state, one render at a time
 * delivers it, and every caller it covers resumes. A document equal to the one the host has is not
 * sent, and pushes to one instance are at least [RcLivePolicy.minPushInterval] apart.
 */
public class RcWearWidgetUpdates(context: Context) {
  private val runtime = RcWearLive.runtime(context)

  /**
   * Runs [mutate] (a `DataStore.updateData`, say), then brings [widget]'s instances (or just
   * [instanceId]) up to date and delivers each that changed. Suspends until done.
   */
  public suspend fun update(
    widget: RcLiveWearWidget,
    instanceId: WidgetInstanceId? = null,
    mutate: suspend () -> Unit = {},
  ): Map<WidgetInstanceId, RcWearUpdateOutcome> = runtime.update(widget, instanceId, mutate)

  /**
   * [update] without waiting: only from a process that is awake anyway (the app in the
   * foreground). From a worker or a receiver, call [update] so the work finishes inside its window.
   */
  public fun requestUpdate(widget: RcLiveWearWidget, instanceId: WidgetInstanceId? = null) {
    runtime.requestUpdate(widget, instanceId)
  }

  /**
   * [instanceId]'s versions as a one-way edit stream (docs/design/RC_STREAM.md): its document, then
   * a changeset per change, for an in-app card or a companion that shows the widget. Collecting
   * keeps the session warm, so collect only while it is on screen.
   */
  public fun follow(
    widget: RcLiveWearWidget,
    instanceId: WidgetInstanceId,
  ): Flow<RcStreamMessage.Downstream> = runtime.follow(widget, instanceId)
}

/** The process's one runtime. */
internal object RcWearLive {
  @Volatile private var runtime: RcWearLiveRuntime? = null

  fun runtime(context: Context): RcWearLiveRuntime =
    runtime
      ?: synchronized(this) {
        runtime
          ?: context.applicationContext.let { app ->
            RcWearLiveRuntime(app, GlanceWearLiveHost, RcWearLiveStore(app)).also { runtime = it }
          }
      }

  /** For tests: replaces the runtime, closing the last. */
  fun install(next: RcWearLiveRuntime?) {
    synchronized(this) {
      runtime?.close()
      runtime = next
    }
  }
}
