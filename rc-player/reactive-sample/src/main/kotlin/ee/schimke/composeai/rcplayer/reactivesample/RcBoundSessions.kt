@file:OptIn(ExperimentalRcCreationApi::class)

package ee.schimke.composeai.rcplayer.reactivesample

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import ee.schimke.composeai.rccreation.bridge.ExperimentalRcCreationApi
import ee.schimke.composeai.rccreation.bridge.rcBridgeName
import ee.schimke.composeai.rcplayer.compose.RcComposePlayer
import ee.schimke.composeai.rcplayer.compose.RcPreparedDocument
import ee.schimke.composeai.rcplayer.compose.rememberRcNamedValues
import ee.schimke.composeai.rcplayer.protocol.RcDocumentCodec
import ee.schimke.composeai.rcplayer.runtime.RcNamedValue
import ee.schimke.composeai.rcplayer.runtime.RcPlayerEvent
import java.util.Base64

/**
 * The client half: one [RcPreparedDocument] shared by every card, each bound to its own row. A row
 * that changes writes named values, so nothing is captured, sent or decoded again. The document is
 * read from the `design` table when it holds one, so publishing a design restyles open clients.
 */
@Composable
fun BoundSessions(
  source: RcRowSource,
  bundled: ByteArray,
  vote: (id: Int) -> Unit,
  modifier: Modifier = Modifier,
) {
  val published = source.rows("design")["session-card"]?.text("document")
  val design =
    remember(published, bundled) {
      RcPreparedDocument(
        RcDocumentCodec.decode(published?.let { Base64.getDecoder().decode(it) } ?: bundled),
      )
    }
  Column(modifier) {
    for (row in source.rows("session").values.sortedBy { it.int("id") }) {
      key(row.int("id")) { BoundCard(design, row, vote) }
    }
  }
}

@Composable
private fun BoundCard(design: RcPreparedDocument, row: Row, vote: (id: Int) -> Unit) {
  val values = rememberRcNamedValues()
  SideEffect {
    values[rcBridgeName("title")] = RcNamedValue.Text(row.text("title"))
    values[rcBridgeName("detail")] = RcNamedValue.Text(row.detail())
    values[rcBridgeName("votes")] = RcNamedValue.FloatValue(row.int("votes").toFloat())
    values[rcBridgeName("accent")] = RcNamedValue.Color(row.accent().toArgb())
  }
  RcComposePlayer(
    design,
    Modifier.fillMaxWidth().height(CARD_HEIGHT.dp),
    namedValues = values,
    onEvent = { if (it is RcPlayerEvent.HostNamedAction && it.name == VOTE) vote(row.int("id")) },
  )
}
