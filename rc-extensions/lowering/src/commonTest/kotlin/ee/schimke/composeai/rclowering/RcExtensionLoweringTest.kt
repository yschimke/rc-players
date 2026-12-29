package ee.schimke.composeai.rclowering

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.rclowering.RcLoweringNote.Change
import ee.schimke.composeai.rcplayer.protocol.RcDocument
import ee.schimke.composeai.rcplayer.protocol.RcDocumentCodec
import ee.schimke.composeai.rcplayer.protocol.RcExtendedOpcode
import ee.schimke.composeai.rcplayer.protocol.RcExtensionOperation
import ee.schimke.composeai.rcplayer.protocol.RcHeader
import ee.schimke.composeai.rcplayer.protocol.RcHeaderProperty
import ee.schimke.composeai.rcplayer.protocol.RcHeaderValue
import ee.schimke.composeai.rcplayer.protocol.RcIntegerConstant
import ee.schimke.composeai.rcplayer.protocol.RcNamedVariable
import ee.schimke.composeai.rcplayer.protocol.RcOperation
import ee.schimke.composeai.rcplayer.protocol.RcOperationCodec
import ee.schimke.composeai.rcplayer.protocol.RcOperationSpec
import ee.schimke.composeai.rcplayer.protocol.RcPaintData
import ee.schimke.composeai.rcplayer.protocol.RcTextData
import ee.schimke.composeai.rcplayer.protocol.RcTextMerge
import ee.schimke.composeai.rcplayer.protocol.RcVersion
import ee.schimke.composeai.rcplayer.protocol.RcWireExtension
import ee.schimke.composeai.rcplayer.protocol.RcWireReader
import ee.schimke.composeai.rcplayer.protocol.RcWireWriter
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Declares the text [outId], which is the text [nameId] with a greeting. */
private data class Greeting(val outId: Int, val nameId: Int) : RcExtensionOperation {
  override val extensionId: String
    get() = Greetings.id

  override val codec: RcOperationCodec<Greeting>
    get() = GreetingCodec

  override val opcode: Int
    get() = codec.spec.opcode

  override val declaredIds: Set<Int>
    get() = setOf(outId)
}

private object Greetings : RcWireExtension {
  override val id = "test.greetings"
  override val codecs = listOf(GreetingCodec)
}

private object GreetingCodec : RcOperationCodec<Greeting> {
  override val spec = RcOperationSpec(RcExtendedOpcode.of(0x7001, 1), "Greeting")

  override fun decode(input: RcWireReader) =
    Greeting(input.readDeclaredId("outId"), input.readId("nameId"))

  override fun encode(output: RcWireWriter, value: Greeting) {
    output.writeInt(value.outId)
    output.writeInt(value.nameId)
  }
}

/** Lowers a [Greeting] as [write] says. */
private fun lowering(write: RcLoweringScope.(Greeting) -> Unit) =
  object : RcExtensionLowering {
    override val extension = Greetings

    override fun lower(operation: RcExtensionOperation, scope: RcLoweringScope) =
      scope.write(operation as Greeting)
  }

/** The constant that the last [Greeting] of [document] has for a name, or null. */
private fun nameIn(document: RcDocument): String? {
  var text: String? = null
  document.lowerExtensions(listOf(lowering { text = constantText(it.nameId) }))
  return text
}

private fun document(vararg operations: RcOperation) =
  RcDocument(
    RcHeader(
      RcVersion(1, 1, 0),
      listOf(
        RcHeaderProperty(
          RcHeader.DOC_PROFILES,
          RcHeaderValue.IntValue(0x200 or RcExtendedOpcode.PROFILE_OEM),
        ),
      ),
    ),
    operations.toList(),
  )

private val RcDocument.profiles
  get() = header.properties.single().value

private val HELLO = document(RcTextData(42, "Ada"), Greeting(43, 42))

val RcExtensionLoweringTest by testSuite {
  test("what is written takes the operation's place, with its constants ahead of the document") {
    val lowered =
      HELLO.lowerExtensions(
          listOf(
            lowering { emitText(it.outId, listOf(RcText.Literal("Hi "), RcText.Id(it.nameId))) },
          ),
        )
        .document
    assertEquals(
      listOf("TextData", "TextData", "TextMerge"),
      lowered.operations.map { it::class.simpleName?.removePrefix("Rc") },
    )
    assertEquals("Hi ", (lowered.operations.first() as RcTextData).text)
    // The decoder that knows no extension reads it.
    assertEquals(
      lowered.operations,
      RcDocumentCodec.decode(RcDocumentCodec.encode(lowered)).operations,
    )
  }

  test("the header no longer says that there may be a vendor's operations") {
    val lowered = HELLO.lowerExtensions(listOf(lowering {})).document
    assertEquals(RcHeaderValue.IntValue(0x200), lowered.profiles)
  }

  test("a document without the extension is left as it is") {
    val plain = document(RcTextData(42, "Ada"))
    assertSame(plain, plain.lowerExtensions(listOf(lowering {})).document)
  }

  test("a note is there once, with the operation's name") {
    val twice = document(RcTextData(42, "Ada"), Greeting(43, 42), Greeting(44, 42))
    val notes =
      twice.lowerExtensions(listOf(lowering { note(Change.Removed, "no greeting") })).notes
    assertEquals(listOf(RcLoweringNote("Greeting", Change.Removed, "no greeting")), notes)
  }

  test("a new id is none that the document has") {
    val taken = document(RcTextData(9_999, "Ada"), RcTextData(9_998, "Eve"), Greeting(43, 9_999))
    taken.lowerExtensions(
      listOf(
        lowering {
          assertEquals(9_997, newId())
          assertEquals(9_996, newId())
        },
      ),
    )
  }

  test("a text that is only read is a constant") {
    assertEquals("Ada", nameIn(HELLO))
    val read = RcTextMerge(44, 42, 42)
    assertEquals("Ada", nameIn(document(RcTextData(42, "Ada"), read, Greeting(43, 42))))
  }
  val writers =
    mapOf(
      "the app sets by name" to RcNamedVariable(42, RcNamedVariable.STRING_TYPE, "USER:name"),
      "an expression sets" to RcTextMerge(42, 44, 44),
      "an extension sets" to Greeting(42, 44),
    )
  for ((what, writer) in writers) {
    test("a text that $what is not a constant") {
      val initial = listOf(RcTextData(44, "Eve"), RcTextData(42, "Ada"))
      assertNull(nameIn(document(*initial.toTypedArray(), writer, Greeting(43, 42))))
    }
  }

  test("values with the same name are copies of the first") {
    val twice = document(RcTextData(42, "Ada"), Greeting(43, 42), Greeting(44, 42))
    val lowered =
      twice.lowerExtensions(listOf(lowering { emitNamedInt(it.outId, "count", 7) })).document
    assertEquals(
      listOf(RcNamedVariable(43, RcNamedVariable.INT_TYPE, "USER:count")),
      lowered.operations.filterIsInstance<RcNamedVariable>(),
    )
    assertTrue(RcIntegerConstant(43, 7) in lowered.operations)
    assertTrue(lowered.operations.none { it is RcIntegerConstant && it.id == 44 })
  }

  test("a paint is put back as it was, with the alpha that a color would have reset") {
    val alpha = 0.5f.toRawBits()
    val document =
      document(
        RcTextData(42, "Ada"),
        RcPaintData(listOf(4, 0x11223344, 12, alpha, 5, 3f.toRawBits())),
        Greeting(43, 42),
      )
    document.lowerExtensions(
      listOf(
        lowering {
          val paint = paint()
          assertEquals(0x11223344, paint.color)
          val changed = RcPaintSettings.verticalGradient(1, 2, areIds = false, 100f.toRawBits())
          assertEquals(listOf(4, 0x11223344, 8, 9, 0, 12, alpha), paint.restoring(changed))
        },
      ),
    )
  }
}
