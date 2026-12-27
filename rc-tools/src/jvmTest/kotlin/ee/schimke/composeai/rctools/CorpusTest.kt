package ee.schimke.composeai.rctools

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.rcplayer.protocol.RcDocumentCodec
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** The catalog's 700 documents, which hold nearly every operation there is. */
private val CORPUS: List<File> by lazy {
  File("../scripts/rc-catalog-corpus/corpus")
    .listFiles { file -> file.extension == "rc" }!!
    .sorted()
}

/** Checks every document, and names all that fail rather than the first. */
private fun everyDocument(check: (ByteArray) -> Unit) {
  assertEquals(true, CORPUS.size > 500)
  val failures = CORPUS.mapNotNull { file ->
    runCatching { check(file.readBytes()) }
      .exceptionOrNull()
      ?.let { "${file.name}: ${it.message?.take(200)}" }
  }
  assertEquals("", failures.joinToString("\n"))
}

val CorpusTest by testSuite {
  test("the fields an edit works on lose nothing") {
    everyDocument {
      val document = RcDocumentCodec.decode(it)
      assertContentEquals(it, encode(documentOf(fieldsOf(document))))
    }
  }

  test("rccat's text makes the same document again") {
    everyDocument { bytes ->
      val text = ok("rccat", "-qa", input = bytes).bytes
      assertContentEquals(bytes, ok("rccat", "-r", input = text).bytes)
    }
  }

  test("nothing in the catalog is damaged, or reads an id that is not defined") {
    everyDocument { ok("rclint", "-p", "experimental", input = it) }
  }

  test("rcinfo has something to say of each") {
    everyDocument { assertEquals(true, ok("rcinfo", input = it).lines.size > 10) }
  }
}
