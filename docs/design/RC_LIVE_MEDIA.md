# Live media: cameras and videos in a document

**Status: experimental, not published** (`@ExperimentalRcLiveMedia`).

A document can hold a picture, or name one the host replaces. A camera shown that way is a new
bitmap each time, set from outside, and an app that receives video has to choose between that and
drawing the card itself. This extension gives a document a place for a camera, a video or any other
moving picture of the host's. The document names it and draws over and around it; the app decodes it.

It is a [vendor's extension](RC_OEM_EXTENSIONS.md), and a sample shows it in
one file:
[`LiveMedia.kt`](../../samples/features/src/main/kotlin/ee/schimke/composeai/rcsamples/LiveMedia.kt).

![The sample while it connects, playing, paused, and in a player without the extension](../../renders/live-media/doorbell.png)

*The sample while it connects, playing, paused by a tap, and in a player without the extension.*

## In a document

```kotlin
val play = remember { MutableRemoteBoolean(true) }
val camera = rememberRemoteMedia("camera.front_door".rs, play)

RemoteMediaPicture(camera, RemoteModifier.fillMaxSize()) { DoorStill() }
RemoteText(camera.isStatus(RcMediaStatus.Playing).select("Live".rs, "Connecting".rs))
RemoteText("Pause".rs, RemoteModifier.clickable(valueChangeAction(play, !play)))
```

- **The source is a name.** What it means is the host's to say: an entity's id, a talk's, a level
  meter's. It is text of the document's, so a host can set it like any other.
- **The still is ordinary content**, laid out under the video. It is seen until there is a picture,
  when the source is lost, and in a player that can't play it. No fallback of the extension's own is
  needed for that.
- **Playing is a boolean of the document's.** A pause button is an ordinary action on it, and the
  player keeps it as it keeps any state, also from one version of a stream to the next.
- **The status and the picture's age are integers**, to choose text by, or show and hide things. The
  age counts on when a source is lost, so a card can say when the camera was last seen.

`drawMedia` draws the picture in a canvas of the document's own, clipped or transformed as anything
in it is, at the paint's opacity.

## Controls of the document's own

A document can draw its own buttons and seek bar, over the player's commands. They are Media3's:
[`Player.Command`](https://developer.android.com/reference/androidx/media3/common/Player.Command),
number for number, and a button has what the button states of `media3-ui-compose` have, whether it is
enabled and what a click does.

```kotlin
val player = rememberRemoteMediaControls(video)

RemoteText(
  player.showPlay.select("Play".rs, "Pause".rs),
  RemoteModifier.clickable(player.playPause.onClick),
  color = player.playPause.isEnabled.select(Color.White.rc, dimmed),
)
RemoteText("Half way".rs, RemoteModifier.clickable(player.seekTo(player.durationSeconds / 2f.rf)))
```

![A card with a dimmed Previous button, other buttons and a seek bar](../../renders/live-media/controls.png)

*The [`MediaControls`](../../samples/features/src/main/kotlin/ee/schimke/composeai/rcsamples/MediaControls.kt)
sample, after its bar was dragged. The player has nothing before this video, so Previous is dimmed.*

- **Ready-made:** play/pause, previous, next, seek back, seek forward, mute, shuffle and repeat, each
  a `RemoteMediaButton`, with position, duration, buffered position, speed, volume, title and artist.
  What a document doesn't use isn't written into it.
- **Any command:** `isEnabled(command)` and `command(command, value)` give the two halves of a button
  for the rest, with a value the document works out: a speed, a volume, a position.
- **A command that isn't available does nothing,** whatever the document shows. The player checks when
  the action runs, so an author can't get this wrong and a document can't get round it. Values are
  checked too: a seek stays within the item, a volume within 0 and 1.
- **A play button does what Media3's does:** it prepares an idle player, starts again one that has
  ended, and tries again one that failed.
- **A camera has play/pause as well.** A provider that only shows pictures has no other command.
  Pausing it cancels the provider.

These work the host's one player, for every document that shows the source. The `play` boolean above is
the document's alone. While it is false, all the controls are off.

## In an app

```kotlin
val players = RcMediaPlayers(scope) { source, output -> /* decode, and output.show(picture) */ }
RcComposePlayer(document, RcPlayerExtensions(RcMediaExtension(players)))
```

An app keeps one `RcMediaPlayers` for all the documents it shows. It plays a source once however many
of them show it, for five seconds after the last one goes, and tries a lost one again after thirty.
Pictures that come faster than they are shown are dropped.

A new picture redraws the canvas it is in. It doesn't compose or lay out the document, which happens
only when the status or the age, in whole seconds, changes and the document reads it.

For a document's controls the provider also hands over how its player is, at each change, and gets the
commands. With Media3:

```kotlin
/** Plays what [open] makes a Media3 player for, which it releases when nothing shows it any more. */
class Media3Provider(private val open: (source: String) -> Player?) : RcMediaProvider {
  override suspend fun play(source: String, output: RcMediaOutput) {
    val player = open(source) ?: throw RcMediaUnavailableException("No $source")
    // Its pictures go to output.show(), from an ImageReader's surface say.
    fun update() = output.update(player.playback()) { command, value -> player.perform(command, value) }
    player.addListener(
      object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = update()
      }
    )
    try {
      update()
      awaitCancellation()
    } finally {
      player.release()
    }
  }
}

private fun Player.playback() =
  RcMediaPlayback(
    RcMediaPlaybackState.entries.first { it.wireValue == playbackState },
    playWhenReady,
    // All that a card may use. A command the player has beyond these isn't passed on.
    listOf(PlayPause, Prepare, SeekToDefaultPosition, SeekInCurrentMediaItem, SeekToPrevious)
      .plus(listOf(SeekToNext, SeekBack, SeekForward, SetSpeedAndPitch, SetVolume))
      .filterTo(mutableSetOf()) { isCommandAvailable(it.wireValue) },
    position = currentPosition.milliseconds,
    duration = duration.takeIf { it != C.TIME_UNSET }?.milliseconds,
    bufferedPosition = bufferedPosition.milliseconds,
    seekBackIncrement = seekBackIncrement.milliseconds,
    seekForwardIncrement = seekForwardIncrement.milliseconds,
    speed = playbackParameters.speed,
    volume = volume,
    title = mediaMetadata.title?.toString().orEmpty(),
    artist = mediaMetadata.artist?.toString().orEmpty(),
    hasFailed = playerError != null,
  )

private fun Player.perform(command: RcMediaCommand, value: Float) {
  when (command) {
    PlayPause -> playWhenReady = value != 0f
    Prepare -> prepare()
    SeekToDefaultPosition -> seekToDefaultPosition()
    SeekInCurrentMediaItem -> seekTo((value * 1000).toLong())
    SeekToPrevious -> seekToPrevious()
    SeekToNext -> seekToNext()
    SeekBack -> seekBack()
    SeekForward -> seekForward()
    SetSpeedAndPitch -> setPlaybackSpeed(value)
    SetVolume -> volume = value
  }
}
```

`availableCommands` is what the app allows, so leave out what a card shouldn't do. Between changes the
position is counted on from the last one, and a document that shows it hears four times a second.

**A document is from outside.** The provider decides what a name may play. It shouldn't open an
address because a document has it, and a camera the reader may not see should be refused with
`RcMediaUnavailableException`.

## The operations

Vendor `0x5953`, which the other experiments here share.

| Opcode | Operation | Fields |
| --- | --- | --- |
| `0x50` | `MediaSource` | declares the integer `mediaId`, its status; `sourceId`, a text; `playId`, a boolean |
| `0x51` | `MediaAge` | declares the integer `ageId`; `mediaId` |
| `0x52` | `DrawMedia` | `mediaId`; `scale`, AndroidX's `ImageScaling` |
| `0x53` | `MediaCommandEnabled` | declares the boolean `enabledId`; `mediaId`; `command`, Media3's number |
| `0x54` | `MediaCommandAction` | an action: `mediaId`; `command`; `hasValue`; `value`, a float |
| `0x55` | `MediaValue` | declares `valueId`; `mediaId`; `property`, an `RcMediaProperty` |

A command or property number the player doesn't know is never available, or stays empty: the document
still opens.

| Status | | |
| --- | --- | --- |
| 0 | None | No source is named, or the player has no extension |
| 1 | Connecting | It is to play, and has no picture yet |
| 2 | Playing | |
| 3 | Paused | The document's boolean is false, or the player is paused; its last picture stays |
| 4 | Failed | Lost, or no picture came in 20 seconds. The still shows, as an old picture would pass for what a camera sees now |
| 5 | Ended | Its last picture stays |
| 6 | Unavailable | The host has nothing by that name |

## What it doesn't do

- **Notice what is off screen.** A source plays from when it is first drawn until its document
  leaves composition. In a lazy list that is when its card scrolls away; in one long document it is
  not. The part visibility extension's placement hook is what this will use.
- **Give video a surface of its own.** Each picture is drawn on the canvas, as an `ImageBitmap`. A
  decoder that only renders to a surface, protected video included, needs a custom component.
- **Playlists, tracks and captions.** A document can go to the next item, but can't list them, pick a
  track or add an item. Nor does it have an app's own session commands, such as "like".
- **Remember a paused camera** that nothing has shown for five seconds: it plays when it is shown
  again. A video's place is the app's player's to keep.
- **Keep a paused picture across versions.** A streamed document that changes more than five seconds
  after it was paused shows its still.
- **Other players.** Swift, Rust and TypeScript players show the still.
