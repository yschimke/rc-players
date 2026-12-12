package ee.schimke.composeai.rcplayer.demos

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import ee.schimke.composeai.rccreation.bridge.ExperimentalRcCreationApi
import ee.schimke.composeai.rccreation.bridge.rcDocumentStream
import ee.schimke.composeai.rccreation.compose.capture.RemoteCreationDisplayInfo
import ee.schimke.composeai.rcplayer.compose.ExperimentalRcPlayerApi
import ee.schimke.composeai.rcplayer.compose.RcPlayerTheme
import ee.schimke.composeai.rcplayer.compose.RcStreamPlayer
import ee.schimke.composeai.rcplayer.compose.RcVersionTransition
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * `./gradlew :rc-player-demos:runLivePresentation` — [RcLivePresentation] composed by a creator in
 * this process and played over the RC stream, with each slide change animated by the player. `→` /
 * space forward, `←` back, `Home` / `End`, `T` toggles the transition to compare.
 */
@OptIn(ExperimentalRcCreationApi::class, ExperimentalRcPlayerApi::class)
public fun main() {
  application {
    // The creator's state: which slide the composition draws.
    var slide by remember { mutableIntStateOf(0) }
    var animate by remember { mutableIntStateOf(1) }
    val upstream = remember { Channel<RcStreamMessage.Upstream>(Channel.UNLIMITED) }
    val downstream = remember {
      rcDocumentStream(RemoteCreationDisplayInfo(1600, 900, 160), upstream.receiveAsFlow()) {
        RcLivePresentation.Presentation(slide)
      }
    }
    val last = RcLivePresentation.slides.lastIndex
    Window(
      onCloseRequest = ::exitApplication,
      title =
        "Live slides — ${slide + 1}/${last + 1}${if (animate == 0) " (no transition)" else ""}",
      state = rememberWindowState(size = DpSize(1280.dp, 720.dp)),
      onKeyEvent = { event ->
        if (event.type != KeyEventType.KeyDown) return@Window false
        when (event.key) {
          Key.DirectionRight,
          Key.Spacebar,
          Key.PageDown -> slide = (slide + 1).coerceAtMost(last)
          Key.DirectionLeft,
          Key.Backspace,
          Key.PageUp -> slide = (slide - 1).coerceAtLeast(0)
          Key.MoveHome -> slide = 0
          Key.MoveEnd -> slide = last
          Key.T -> animate = 1 - animate
          else -> return@Window false
        }
        true
      },
    ) {
      RcStreamPlayer(
        downstream,
        onUpstream = { upstream.trySend(it) },
        transition =
          if (animate == 1) RcVersionTransition(durationMillis = 600) else RcVersionTransition.None,
        modifier = Modifier.fillMaxSize().background(Color(0xFF0E1726)),
        theme = RcPlayerTheme.Light,
      )
    }
  }
}
