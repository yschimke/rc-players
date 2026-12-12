package ee.schimke.composeai.rcplayer.demos

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.graphics.Color
import ee.schimke.composeai.rccreation.compose.layout.RemoteAlignment
import ee.schimke.composeai.rccreation.compose.layout.RemoteArrangement
import ee.schimke.composeai.rccreation.compose.layout.RemoteBox
import ee.schimke.composeai.rccreation.compose.layout.RemoteColumn
import ee.schimke.composeai.rccreation.compose.layout.RemoteComposable
import ee.schimke.composeai.rccreation.compose.layout.RemoteRow
import ee.schimke.composeai.rccreation.compose.layout.RemoteText
import ee.schimke.composeai.rccreation.compose.modifier.MaxExplicitComponentId
import ee.schimke.composeai.rccreation.compose.modifier.RemoteModifier
import ee.schimke.composeai.rccreation.compose.modifier.background
import ee.schimke.composeai.rccreation.compose.modifier.componentId
import ee.schimke.composeai.rccreation.compose.modifier.fillMaxSize
import ee.schimke.composeai.rccreation.compose.modifier.padding
import ee.schimke.composeai.rccreation.compose.modifier.size
import ee.schimke.composeai.rccreation.compose.state.RemoteColor
import ee.schimke.composeai.rccreation.compose.state.rdp
import ee.schimke.composeai.rccreation.compose.state.rf
import ee.schimke.composeai.rccreation.compose.state.rs
import ee.schimke.composeai.rccreation.compose.state.rsp

/**
 * A presentation written as one composition: which slide is showing is state, and each slide is
 * what the composition draws for it. Streamed (`rcDocumentStream`), moving to another slide is a
 * recomposition, which reaches the player as a changeset; played with an `RcVersionTransition`, the
 * player animates it — every element both slides have morphs from where it was to where it is, the
 * rest fade. No slide knows which one came before it, so going back animates as well as going
 * forward, and nothing writes a transition document.
 *
 * Identity is the creator's to give, as in Compose: a component keeps its id across versions where
 * its composition key does. Here the title and each bullet take explicit ids from their text
 * ([stableId]), so the deck's title can move from the middle of the title slide to the top of the
 * next, and a bullet can move between lists, both of which change their place in the tree.
 */
public object RcLivePresentation {
  public sealed interface Slide {
    public val title: String
  }

  public data class TitleSlide(override val title: String, val subtitle: String) : Slide

  public data class Bullets(
    override val title: String,
    val bullets: List<String>,
    /** Bullets set aside, muted, under the others. */
    val aside: List<String> = emptyList(),
  ) : Slide

  public data class Section(val number: Int, override val title: String) : Slide

  public val slides: List<Slide> =
    listOf(
      TitleSlide("Live slides", "One composition, every slide a state of it"),
      Bullets("Live slides", listOf("The slide shown is state")),
      Bullets(
        "Live slides",
        listOf("The slide shown is state", "Moving on is a recomposition"),
      ),
      Bullets(
        "Live slides",
        listOf(
          "The slide shown is state",
          "Moving on is a recomposition",
          "It streams as a changeset",
        ),
      ),
      Section(1, "Matched by key"),
      Bullets(
        "Matched by key",
        listOf("It streams as a changeset", "Keys survive a recomposition"),
        aside = listOf("The slide shown is state"),
      ),
      Bullets(
        "Matched by key",
        listOf("Keys survive a recomposition", "Same key, same element"),
        aside = listOf("It streams as a changeset", "The slide shown is state"),
      ),
      Section(2, "Back is free"),
      TitleSlide("Back is free", "A transition is between two states, not after one"),
    )

  private val Background = Color(0xFF0E1726)
  private val Ink = Color(0xFFF2F5FA)
  private val Accent = Color(0xFF4FB3E8)
  private val Muted = Color(0xFF9FB3C8)

  /**
   * An id for [name] that is the same in every version: what lets the player tell that the title of
   * one slide is the title of the next.
   */
  public fun stableId(name: String): Int {
    val hash = name.hashCode().toLong() and 0x3FFFFFFF
    return MaxExplicitComponentId - 1 - (hash % 100_000_000).toInt()
  }

  @Composable
  @RemoteComposable
  public fun Presentation(index: Int) {
    val slide = slides[index.coerceIn(0, slides.lastIndex)]
    RemoteBox(RemoteModifier.fillMaxSize().background(RemoteColor(Background)).padding(64.rf)) {
      when (slide) {
        is TitleSlide ->
          RemoteColumn(
            RemoteModifier.fillMaxSize(),
            verticalArrangement = RemoteArrangement.Center,
            horizontalAlignment = RemoteAlignment.CenterHorizontally,
          ) {
            Title(slide.title, 84)
            RemoteText(
              slide.subtitle.rs,
              RemoteModifier.componentId(stableId("subtitle:${slide.subtitle}"))
                .padding(top = 24.rf),
              color = RemoteColor(Accent),
              fontSize = 30.rsp,
            )
          }
        is Section ->
          RemoteRow(
            RemoteModifier.fillMaxSize(),
            horizontalArrangement = RemoteArrangement.Center,
            verticalAlignment = RemoteAlignment.CenterVertically,
          ) {
            RemoteText(
              "${slide.number}.".rs,
              RemoteModifier.componentId(stableId("section-number")).padding(end = 24.rf),
              color = RemoteColor(Accent),
              fontSize = 72.rsp,
            )
            Title(slide.title, 72)
          }
        is Bullets ->
          RemoteColumn(RemoteModifier.fillMaxSize()) {
            Title(slide.title, 56)
            RemoteColumn(RemoteModifier.padding(top = 40.rf)) {
              for (bullet in slide.bullets) key(bullet) { Bullet(bullet) }
            }
            // Set aside: the same bullets, in another container, muted. A bullet that moves here
            // keeps its id ([stableId]), so it travels rather than reappearing.
            RemoteColumn(RemoteModifier.padding(top = 24.rf)) {
              for (bullet in slide.aside) key(bullet) { Bullet(bullet, aside = true) }
            }
          }
      }
    }
  }

  @Composable
  @RemoteComposable
  private fun Title(text: String, size: Int) {
    RemoteText(
      text.rs,
      RemoteModifier.componentId(stableId("title:$text")),
      color = RemoteColor(Ink),
      fontSize = size.rsp,
    )
  }

  @Composable
  @RemoteComposable
  private fun Bullet(text: String, aside: Boolean = false) {
    RemoteRow(
      RemoteModifier.componentId(stableId("bullet:$text")).padding(bottom = 20.rf),
      verticalAlignment = RemoteAlignment.CenterVertically,
    ) {
      RemoteBox(
        RemoteModifier.size(14.rdp).background(RemoteColor(if (aside) Muted else Accent)),
      ) {}
      RemoteText(
        text.rs,
        RemoteModifier.padding(start = 20.rf),
        color = RemoteColor(if (aside) Muted else Ink),
        fontSize = (if (aside) 30 else 36).rsp,
      )
    }
  }
}
