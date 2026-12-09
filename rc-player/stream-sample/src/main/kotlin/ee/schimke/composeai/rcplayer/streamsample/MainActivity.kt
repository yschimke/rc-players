package ee.schimke.composeai.rcplayer.streamsample

import android.app.Application
import android.content.ComponentName
import android.os.Bundle
import android.os.Process
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import ee.schimke.composeai.rcplayer.compose.RcStreamPlayer
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import ee.schimke.composeai.rcplayer.editstream.grpc.followRcStream
import ee.schimke.composeai.rcplayer.editstream.grpc.rcStreamBinderChannel
import io.grpc.ManagedChannel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * The player: binds to [CreatorService] in `:creator` and follows its "tasks" document. Each tap on
 * the document goes back to the creator as an event; each version comes back as a changeset.
 */
class MainActivity : ComponentActivity() {
  private lateinit var channel: ManagedChannel

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    channel = rcStreamBinderChannel(ComponentName(this, CreatorService::class.java))
    val where = "${Application.getProcessName()}, pid ${Process.myPid()}"
    Log.i(TAG, "player in $where")
    setContent {
      var documents by remember { mutableIntStateOf(0) }
      var changesets by remember { mutableIntStateOf(0) }
      var ended by remember { mutableStateOf<Int?>(null) }
      val upstream = remember { Channel<RcStreamMessage.Upstream>(Channel.UNLIMITED) }
      val downstream = remember {
        channel.followRcStream("tasks", upstream.receiveAsFlow()).onEach { message ->
          when (message) {
            is RcStreamMessage.Document -> documents++
            is RcStreamMessage.Changeset -> changesets++
            else -> Unit
          }
          Log.i(TAG, "down $message")
        }
      }
      Column(Modifier.fillMaxSize().background(Color.White).safeDrawingPadding().padding(8.dp)) {
        BasicText("Player in $where")
        BasicText(
          "Received $documents document(s), $changesets changeset(s)" +
            (ended?.let { ", ended ($it)" } ?: ""),
        )
        RcStreamPlayer(
          downstream,
          onUpstream = { message ->
            if (message is RcStreamMessage.Event) Log.i(TAG, "up $message")
            upstream.trySend(message)
          },
          modifier = Modifier.fillMaxSize(),
          onEnd = { ended = it },
        )
      }
    }
  }

  override fun onDestroy() {
    channel.shutdownNow()
    super.onDestroy()
  }
}
