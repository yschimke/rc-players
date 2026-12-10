package ee.schimke.composeai.rcplayer.compose

import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import org.jetbrains.skiko.wasm.onWasmReady

internal actual suspend fun awaitSkia() = suspendCoroutine { done ->
  onWasmReady { done.resume(Unit) }
}
