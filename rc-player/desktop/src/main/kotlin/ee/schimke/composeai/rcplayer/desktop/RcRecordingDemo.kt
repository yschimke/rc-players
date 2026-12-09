package ee.schimke.composeai.rcplayer.desktop

import ee.schimke.composeai.rcplayer.editstream.RcRecordedInput
import ee.schimke.composeai.rcplayer.editstream.RcStreamEvent
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import ee.schimke.composeai.rcplayer.editstream.RcStreamRecorder
import ee.schimke.composeai.rcplayer.editstream.RcStreamRecordingFormat
import ee.schimke.composeai.rcplayer.protocol.RcDocument
import ee.schimke.composeai.rcplayer.protocol.RcDocumentCodec
import ee.schimke.composeai.rcplayer.protocol.RcDraw3
import ee.schimke.composeai.rcplayer.protocol.RcDraw4
import ee.schimke.composeai.rcplayer.protocol.RcDraw6
import ee.schimke.composeai.rcplayer.protocol.RcDrawText
import ee.schimke.composeai.rcplayer.protocol.RcFloatExpression
import ee.schimke.composeai.rcplayer.protocol.RcFloatWord
import ee.schimke.composeai.rcplayer.protocol.RcHeader
import ee.schimke.composeai.rcplayer.protocol.RcOpcodes
import ee.schimke.composeai.rcplayer.protocol.RcOperation
import ee.schimke.composeai.rcplayer.protocol.RcPaintData
import ee.schimke.composeai.rcplayer.protocol.RcSystemVariables
import ee.schimke.composeai.rcplayer.protocol.RcTextData
import ee.schimke.composeai.rcplayer.protocol.RcVersion

/**
 * A recording to try the `--rcrec` tools on, made the way the simulator makes one: a shop screen
 * whose versions follow what the person does, recorded as they come. In nine seconds someone taps
 * **Add** on a coffee, drags the list up, adds a second, a dialog opens over the screen (a track of
 * its own, with bounds and `z`) and they tap **Checkout** on it (an `Event`), then nothing happens
 * for three seconds, then they search for "decaf" (typed text, withheld) and press Back (input that
 * went to no document). Markers name the three parts.
 */
internal object RcRecordingDemo {
  const val WIDTH = 360
  const val HEIGHT = 640

  private const val MS = 1_000L

  private data class Product(val name: String, val origin: String, val price: String)

  private val PRODUCTS =
    listOf(
      Product("Yirgacheffe", "Ethiopia", "€14"),
      Product("Huila", "Colombia", "€12"),
      Product("Tarrazú", "Costa Rica", "€13"),
      Product("Sidama Decaf", "Ethiopia", "€15"),
      Product("Kiambu", "Kenya", "€16"),
      Product("Cerrado", "Brazil", "€11"),
    )

  /** The shop screen: what is in the cart, how far the list is scrolled, the search typed. */
  private data class Shop(
    val added: Set<Int> = emptySet(),
    val scroll: Float = 0f,
    val search: String = "",
    val searching: Boolean = false,
  )

  fun record(): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val recorder =
      RcStreamRecorder(
        sink = out::write,
        meta =
          mapOf(
            RcStreamRecordingFormat.META_TITLE to "Coffee shop demo",
            RcStreamRecordingFormat.META_SOURCE to "remote-compose-player --rcrec demo",
            RcStreamRecordingFormat.META_DEVICE to "${WIDTH}x$HEIGHT",
          ),
      )
    val screen =
      recorder.track(
        0,
        mapOf(
          RcStreamRecordingFormat.META_TITLE to "Shop",
          RcStreamRecordingFormat.META_BOUNDS to "0,0,$WIDTH,$HEIGHT",
        ),
      )
    var shop = Shop()
    fun show(micros: Long) = screen.version(micros, shopScreen(shop))
    fun tap(micros: Long, x: Float, y: Float, then: () -> Unit) {
      screen.input(micros, RcRecordedInput.Pointer(RcRecordedInput.Pointer.DOWN, 0, x, y))
      screen.input(micros + 110 * MS, RcRecordedInput.Pointer(RcRecordedInput.Pointer.UP, 0, x, y))
      then()
      show(micros + 160 * MS)
    }

    show(0)
    recorder.marker(500 * MS, "Add to cart")
    tap(600 * MS, 300f, rowY(0, shop) + 36f) { shop = shop.copy(added = shop.added + 0) }

    // A drag up the list: the screen follows it, a version a frame.
    val dragStart = 1_400 * MS
    screen.input(dragStart, RcRecordedInput.Pointer(RcRecordedInput.Pointer.DOWN, 0, 180f, 540f))
    for (frame in 1..30) {
      val micros = dragStart + frame * 16 * MS
      val y = 540f - frame * 6f
      screen.input(micros, RcRecordedInput.Pointer(RcRecordedInput.Pointer.MOVE, 0, 180f, y))
      shop = shop.copy(scroll = frame * 6f)
      show(micros)
    }
    screen.input(
      dragStart + 31 * 16 * MS,
      RcRecordedInput.Pointer(RcRecordedInput.Pointer.UP, 0, 180f, 360f),
    )

    tap(2_300 * MS, 300f, rowY(3, shop) + 36f) { shop = shop.copy(added = shop.added + 3) }

    // The dialog: a document of its own, over the screen.
    recorder.marker(2_800 * MS, "Checkout dialog")
    val dialog =
      recorder.track(
        2_800 * MS,
        mapOf(
          RcStreamRecordingFormat.META_TITLE to "Added to cart",
          RcStreamRecordingFormat.META_BOUNDS to "30,200,300,220",
          RcStreamRecordingFormat.META_Z to "1",
        ),
      )
    dialog.version(2_800 * MS, dialogDocument(shop.added.size, pressed = false))
    val checkout = 4_000 * MS
    dialog.input(checkout, RcRecordedInput.Pointer(RcRecordedInput.Pointer.DOWN, 0, 220f, 180f))
    dialog.version(checkout + 30 * MS, dialogDocument(shop.added.size, pressed = true))
    dialog.input(
      checkout + 120 * MS,
      RcRecordedInput.Pointer(RcRecordedInput.Pointer.UP, 0, 220f, 180f),
    )
    dialog.event(checkout + 120 * MS, RcStreamMessage.Event(RcStreamEvent.HostAction(CHECKOUT)))
    dialog.end(4_300 * MS)

    // Three seconds of nothing, then a search.
    recorder.marker(7_200 * MS, "Search")
    tap(7_300 * MS, 150f, 96f) { shop = shop.copy(searching = true, scroll = 0f) }
    var typed = ""
    for ((i, c) in "decaf".withIndex()) {
      val micros = 7_700 * MS + i * 140 * MS
      screen.input(micros, RcRecordedInput.Key(true, 29 + (c - 'a'), typed = true))
      typed += c
      shop = shop.copy(search = typed)
      show(micros + 40 * MS)
      screen.input(micros + 60 * MS, RcRecordedInput.Key(false, 29 + (c - 'a'), typed = true))
    }
    screen.input(8_500 * MS, RcRecordedInput.Key(true, 66))
    screen.input(8_560 * MS, RcRecordedInput.Key(false, 66))
    recorder.input(9_000 * MS, RcRecordedInput.Key(true, 4))
    recorder.input(9_080 * MS, RcRecordedInput.Key(false, 4))
    recorder.finish(9_600 * MS)
    return out.toByteArray()
  }

  private const val CHECKOUT = 7

  /** The roast dot's x, an expression of the animation clock, and how fast it goes (px/s). */
  private const val ROAST_X = 90
  private const val ROAST_SPEED = 160f
  private const val ANIMATION_TIME = RcSystemVariables.ANIMATION_TIME
  // `FloatExpression` operators, as `RcFloatExpressionEvaluator` numbers them.
  private const val ADD = 1
  private const val MUL = 3
  private const val MOD = 5

  private const val SURFACE = 0xFFFFFBFE.toInt()
  private const val PRIMARY = 0xFF6F4E37.toInt()
  private const val ON_PRIMARY = 0xFFFFFFFF.toInt()
  private const val CARD = 0xFFF3EDE7.toInt()
  private const val INK = 0xFF1D1B20.toInt()
  private const val MUTED = 0xFF6B625C.toInt()
  private const val ADDED = 0xFF2E7D32.toInt()

  private fun rowY(index: Int, shop: Shop) = 150f + index * 84f - shop.scroll

  private fun visible(shop: Shop): List<IndexedValue<Product>> =
    PRODUCTS.withIndex().filter {
      shop.search.isEmpty() || it.value.name.contains(shop.search, ignoreCase = true)
    }

  private fun shopScreen(shop: Shop): ByteArray {
    val ops = Ops()
    ops.fill(SURFACE)
    ops.rect(0f, 0f, WIDTH.toFloat(), HEIGHT.toFloat())
    // The list, under the bar.
    for ((slot, product) in visible(shop).withIndex()) {
      val index = product.index
      val top = rowY(slot, shop)
      if (top > HEIGHT || top + 76 < 130) continue
      ops.fill(CARD)
      ops.roundRect(12f, top, WIDTH - 12f, top + 76f, 14f)
      ops.fill(PRIMARY)
      ops.circle(46f, top + 38f, 22f)
      ops.text(product.value.name, 80f, top + 32f, INK, 18f)
      ops.text("${product.value.origin} · ${product.value.price}", 80f, top + 56f, MUTED, 14f)
      val added = index in shop.added
      ops.fill(if (added) ADDED else PRIMARY)
      ops.roundRect(254f, top + 20f, 340f, top + 56f, 18f)
      ops.text(if (added) "Added" else "Add", if (added) 270f else 280f, top + 44f, ON_PRIMARY, 16f)
    }
    // The bar and the search field over it.
    ops.fill(PRIMARY)
    ops.rect(0f, 0f, WIDTH.toFloat(), 130f)
    ops.text("Coffee beans", 20f, 48f, ON_PRIMARY, 24f)
    ops.fill(ON_PRIMARY)
    ops.roundRect(250f, 22f, 344f, 56f, 17f)
    ops.text("Cart · ${shop.added.size}", 264f, 45f, PRIMARY, 16f)
    // A roast in progress: a dot along the bar's foot, round every two seconds of the document's
    // own animation clock, so a slowed part of the recording shows it slowed too.
    ops.fill(CARD)
    ops.rect(20f, 122f, WIDTH - 20f, 124f)
    ops.fill(ON_PRIMARY)
    ops.animatedCircle(
      ROAST_X,
      listOf(
        Ops.system(ANIMATION_TIME),
        RcFloatWord.literal(ROAST_SPEED),
        Ops.operator(MUL),
        RcFloatWord.literal(WIDTH - 40f),
        Ops.operator(MOD),
        RcFloatWord.literal(20f),
        Ops.operator(ADD),
      ),
      y = 123f,
      radius = 5f,
    )
    ops.fill(if (shop.searching) ON_PRIMARY else CARD)
    ops.roundRect(16f, 74f, WIDTH - 16f, 116f, 21f)
    when {
      shop.search.isNotEmpty() -> ops.text(shop.search + "|", 36f, 101f, INK, 17f)
      shop.searching -> ops.text("|", 36f, 101f, INK, 17f)
      else -> ops.text("Search beans", 36f, 101f, MUTED, 17f)
    }
    return ops.encode(WIDTH, HEIGHT)
  }

  private fun dialogDocument(items: Int, pressed: Boolean): ByteArray {
    val ops = Ops()
    ops.fill(0xFFFFFFFF.toInt())
    ops.roundRect(0f, 0f, 300f, 220f, 24f)
    ops.fill(ADDED)
    ops.circle(40f, 44f, 16f)
    ops.text("Added to cart", 66f, 50f, INK, 20f)
    ops.text("$items items, ready to order.", 24f, 96f, MUTED, 16f)
    ops.fill(CARD)
    ops.roundRect(24f, 150f, 140f, 196f, 23f)
    ops.text("Keep shopping", 34f, 179f, INK, 14f)
    ops.fill(if (pressed) 0xFF4A3426.toInt() else PRIMARY)
    ops.roundRect(156f, 150f, 280f, 196f, 23f)
    ops.text("Checkout", 182f, 179f, ON_PRIMARY, 16f)
    return ops.encode(300, 220)
  }

  /** Canvas operations, no layout: the player's raw draw path, as a captured screen has. */
  private class Ops {
    private val operations = ArrayList<RcOperation>()
    private var nextText = 100

    fun fill(argb: Int) {
      operations += RcPaintData(listOf(PAINT_COLOR, argb, PAINT_STYLE or (PAINT_FILL shl 16)))
    }

    fun rect(l: Float, t: Float, r: Float, b: Float) {
      operations += RcDraw4(RcOpcodes.DRAW_RECT, f(l), f(t), f(r), f(b))
    }

    fun roundRect(l: Float, t: Float, r: Float, b: Float, radius: Float) {
      operations += RcDraw6(RcOpcodes.DRAW_ROUND_RECT, f(l), f(t), f(r), f(b), f(radius), f(radius))
    }

    fun circle(x: Float, y: Float, radius: Float) {
      operations += RcDraw3(RcOpcodes.DRAW_CIRCLE, f(x), f(y), f(radius))
    }

    /** A circle at an x that [expression] works out each frame, as [id]. */
    fun animatedCircle(id: Int, expression: List<RcFloatWord>, y: Float, radius: Float) {
      operations += RcFloatExpression(id, expression, animation = null)
      operations += RcDraw3(RcOpcodes.DRAW_CIRCLE, reference(id), f(y), f(radius))
    }

    fun text(text: String, x: Float, y: Float, argb: Int, size: Float) {
      val id = nextText++
      operations += RcTextData(id, text)
      operations +=
        RcPaintData(
          listOf(
            PAINT_COLOR,
            argb,
            PAINT_STYLE or (PAINT_FILL shl 16),
            PAINT_TEXT_SIZE,
            size.toRawBits(),
          ),
        )
      operations += RcDrawText(id, 0, -1, 0, -1, f(x), f(y), false)
    }

    fun encode(width: Int, height: Int): ByteArray =
      RcDocumentCodec.encode(
        RcDocument(
          RcHeader(RcVersion(1, 0, 0), legacyWidth = width, legacyHeight = height, modern = false),
          operations,
        ),
      )

    private fun f(value: Float) = RcFloatWord.literal(value)

    companion object {
      /** A reference to [id], a value of the document's or the player's. */
      fun reference(id: Int) = RcFloatWord(NAN_REFERENCE or id)

      /** One of the values the player supplies ([RcSystemVariables]). */
      fun system(id: Int) = reference(id)

      /** A `FloatExpression` operator. */
      fun operator(operator: Int) = RcFloatWord(OPERATOR or OPERATOR_OFFSET or operator)

      private const val NAN_REFERENCE = 0x7fc00000
      private const val OPERATOR = 0xff800000.toInt()
      private const val OPERATOR_OFFSET = 0x310000

      // `PaintBundle` field ids, as `RcProfileDocuments` writes them.
      private const val PAINT_TEXT_SIZE = 1
      private const val PAINT_COLOR = 4
      private const val PAINT_STYLE = 8
      private const val PAINT_FILL = 0
    }
  }
}
