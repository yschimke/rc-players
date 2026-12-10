@file:Suppress("RestrictedApi", "RestrictedApiAndroidX")

package ee.schimke.composeai.rcwidget.wear.live

import android.content.Context
import androidx.glance.wear.core.RendererVersion
import androidx.glance.wear.core.WearWidgetParams
import androidx.glance.wear.core.WidgetInstanceId
import androidx.glance.wear.parcel.WearWidgetRequestParcel
import java.io.File

/**
 * What a widget instance needs to answer again after its process died: the params its host last
 * sent (in Glance Wear's own request encoding) and the last template it rendered. Written after a
 * render that changed the template, read when an instance has no session.
 */
internal class RcWearLiveStore(private val directory: File) {
  constructor(context: Context) : this(File(context.noBackupFilesDir, "rc-wear-live"))

  fun saveParams(params: WearWidgetParams) {
    write(file(params.instanceId, PARAMS), params.toParcel().payload)
  }

  fun loadParams(context: Context, id: WidgetInstanceId): WearWidgetParams? =
    read(file(id, PARAMS))?.let { payload ->
      runCatching {
          WearWidgetParams.fromParcel(WearWidgetRequestParcel().apply { this.payload = payload }) {
            RendererVersion.fromPlHostPackage(context)
          }
        }
        .getOrNull()
    }

  fun saveTemplate(id: WidgetInstanceId, template: ByteArray) {
    write(file(id, TEMPLATE), template)
  }

  fun loadTemplate(id: WidgetInstanceId): ByteArray? = read(file(id, TEMPLATE))

  fun forget(id: WidgetInstanceId) {
    file(id, PARAMS).delete()
    file(id, TEMPLATE).delete()
  }

  private fun file(id: WidgetInstanceId, suffix: String): File {
    val name = id.flattenToString().map { if (it.isLetterOrDigit()) it else '_' }.joinToString("")
    return File(directory, "$name.${id.flattenToString().hashCode().toUInt()}.$suffix")
  }

  private fun read(file: File): ByteArray? = runCatching { file.readBytes() }.getOrNull()

  // Written beside and renamed over, so a process killed mid-write leaves the last good file.
  private fun write(file: File, bytes: ByteArray) {
    runCatching {
      directory.mkdirs()
      val partial = File(directory, file.name + ".partial")
      partial.writeBytes(bytes)
      if (!partial.renameTo(file)) {
        file.delete()
        partial.renameTo(file)
      }
    }
  }

  private companion object {
    const val PARAMS = "params"
    const val TEMPLATE = "rc"
  }
}
