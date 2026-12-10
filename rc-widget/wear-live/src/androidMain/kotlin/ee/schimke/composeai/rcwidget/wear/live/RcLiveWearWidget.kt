@file:Suppress("RestrictedApi", "RestrictedApiAndroidX")

package ee.schimke.composeai.rcwidget.wear.live

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.glance.wear.GlanceWearWidget
import androidx.glance.wear.WearWidgetBrush
import androidx.glance.wear.WearWidgetData
import androidx.glance.wear.WearWidgetDocument
import androidx.glance.wear.core.ActiveWearWidgetHandle
import androidx.glance.wear.core.WearWidgetParams
import androidx.glance.wear.core.WearWidgetRawContent
import ee.schimke.composeai.rccreation.compose.layout.RemoteComposable
import ee.schimke.composeai.rcwidget.creation.RcWearBackground

/**
 * A Glance Wear widget whose content is a long-lived composition.
 *
 * [Content] is composed once per widget instance and kept between host requests, so it can use
 * `LaunchedEffect`, `produceState` and `collectAsStateWithLifecycle` (over a `DataStore`, say) as
 * any Compose code does. A request is answered at once from the last render when nothing changed,
 * or from the instance's saved document after a restart; otherwise after a short, bounded wait
 * for content that holds its first frame ([WaitFor], [collectAsWidgetState],
 * [produceWidgetState]).
 *
 * Between wakes the composition is parked: no frames, and its lifecycle is `CREATED`, so
 * lifecycle-aware collectors stop. It wakes for a host request (for [RcLivePolicy.requestWindow])
 * and for an update ([RcWearWidgetUpdates]), never on its own.
 *
 * Content is written against rc-players' creation API (`ee.schimke.composeai.rccreation`) and is
 * drawn inside the watch's own widget container, as `rc-widget-wear`'s templates are.
 */
public abstract class RcLiveWearWidget(public val policy: RcLivePolicy = RcLivePolicy()) :
  GlanceWearWidget() {

  /** The widget's content, for the instance [params] describe. */
  @Composable @RemoteComposable public abstract fun Content(params: WearWidgetParams)

  /** The container's custom background, or null for the host's own surface. */
  public open val background: RcWearBackground?
    get() = null

  /**
   * What the host gets when the content can't be made playable as a Wear widget (it uses
   * something the watch's player can't draw). An empty container by default.
   */
  public open suspend fun fallback(context: Context, params: WearWidgetParams): WearWidgetData =
    WearWidgetDocument(WearWidgetBrush.Companion) {}

  final override suspend fun provideWidgetData(
    context: Context,
    params: WearWidgetParams,
  ): WearWidgetData =
    RcWearLive.runtime(context).answer(this, params)?.let(::RcRawWearWidgetData)
      ?: fallback(context, params)

  /** Drops the instance's session and saved document. Call through when overriding. */
  override suspend fun onRemoved(context: Context, widgetHandle: ActiveWearWidgetHandle) {
    RcWearLive.runtime(context).forget(widgetHandle.instanceId)
  }
}

/** Content made already: what a live session rendered for this request. */
private class RcRawWearWidgetData(private val raw: WearWidgetRawContent) : WearWidgetData {
  override suspend fun captureRawContent(
    context: Context,
    params: WearWidgetParams,
    isInspectionMode: Boolean,
  ): WearWidgetRawContent = raw
}
