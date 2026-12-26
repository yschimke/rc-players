@file:OptIn(ExperimentalRcCreationApi::class)

package ee.schimke.composeai.rcplayer.reactivesample

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import ee.schimke.composeai.rccreation.bridge.ExperimentalRcCreationApi
import ee.schimke.composeai.rccreation.bridge.LocalRcHostBridge
import ee.schimke.composeai.rccreation.compose.action.RemoteAction
import ee.schimke.composeai.rccreation.compose.capture.RemoteCreationDisplayInfo
import ee.schimke.composeai.rccreation.compose.capture.captureCommonRemoteDocument
import ee.schimke.composeai.rccreation.compose.layout.RemoteBox
import ee.schimke.composeai.rccreation.compose.layout.RemoteColumn
import ee.schimke.composeai.rccreation.compose.layout.RemoteComposable
import ee.schimke.composeai.rccreation.compose.layout.RemoteText
import ee.schimke.composeai.rccreation.compose.modifier.RemoteModifier
import ee.schimke.composeai.rccreation.compose.modifier.background
import ee.schimke.composeai.rccreation.compose.modifier.clickable
import ee.schimke.composeai.rccreation.compose.modifier.fillMaxWidth
import ee.schimke.composeai.rccreation.compose.modifier.height
import ee.schimke.composeai.rccreation.compose.modifier.padding
import ee.schimke.composeai.rccreation.compose.modifier.width
import ee.schimke.composeai.rccreation.compose.state.RemoteColor
import ee.schimke.composeai.rccreation.compose.state.RemoteFloat
import ee.schimke.composeai.rccreation.compose.state.RemoteString
import ee.schimke.composeai.rccreation.compose.state.rdp
import ee.schimke.composeai.rccreation.compose.state.rf
import ee.schimke.composeai.rccreation.compose.state.rs
import ee.schimke.composeai.rccreation.compose.state.rsp

const val CARD_HEIGHT = 64
const val VOTE = "vote"

/** The card both halves draw. [votes] also drives the bar, computed in the document. */
@Composable
@RemoteComposable
fun SessionCard(
  title: RemoteString,
  detail: RemoteString,
  votes: RemoteFloat,
  accent: RemoteColor,
  vote: RemoteAction,
) {
  RemoteBox(RemoteModifier.fillMaxWidth().height(CARD_HEIGHT.rdp).padding(4.rdp)) {
    RemoteColumn(
      RemoteModifier.fillMaxWidth()
        .background(RemoteColor(Color(0xFF1F2430).toArgb()))
        .clickable(vote)
        .padding(6.rdp),
    ) {
      RemoteText(title, color = RemoteColor(Color.White.toArgb()), fontSize = 16.rsp)
      RemoteText(detail, color = RemoteColor(Color(0xFFB8C0D0).toArgb()), fontSize = 11.rsp)
      RemoteBox(RemoteModifier.width(votes * 12f.rf + 4f.rf).height(6.rdp).background(accent))
    }
  }
}

fun Row.detail(): String = "${text("room")} · ${int("votes")} votes"

fun Row.accent(): Color = if (flag("live")) Color(0xFFFF5252) else Color(0xFF4FC3F7)

/**
 * The card as a document of its own, its columns named values a client binds a row to. It is
 * captured once, and can itself be a row of the database.
 */
suspend fun sessionCardDocument(widthPx: Int, accentOverride: Color? = null): ByteArray =
  captureCommonRemoteDocument(RemoteCreationDisplayInfo(widthPx, CARD_HEIGHT, 160)) {
    val bridge = LocalRcHostBridge.current
    SessionCard(
      bridge.text("title") { "" },
      bridge.text("detail") { "" },
      bridge.float("votes") { 0f },
      accentOverride?.let { RemoteColor(it.toArgb()) } ?: bridge.argb("accent") { Color.Gray.toArgb() },
      bridge.action(VOTE) {},
    )
  }

/** The whole screen, composed from the live rows on a server. A tap is written by the server. */
@Composable
@RemoteComposable
fun SessionsScreen(rows: Map<String, Row>, vote: (id: Int) -> Unit) {
  val bridge = LocalRcHostBridge.current
  RemoteColumn(RemoteModifier.fillMaxWidth()) {
    for (row in rows.values.sortedBy { it.int("id") }) {
      val id = row.int("id")
      key(id) {
        SessionCard(
          row.text("title").rs,
          row.detail().rs,
          row.int("votes").toFloat().rf,
          RemoteColor(row.accent().toArgb()),
          bridge.action("$VOTE-$id") { vote(id) },
        )
      }
    }
  }
}
