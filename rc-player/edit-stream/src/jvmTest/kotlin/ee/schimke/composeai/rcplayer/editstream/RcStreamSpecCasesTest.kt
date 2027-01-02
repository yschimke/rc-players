package ee.schimke.composeai.rcplayer.editstream

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Ack
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Changeset
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Document
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Downstream
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.End
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Hello
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Resync
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Start
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage.Upstream
import ee.schimke.composeai.rcplayer.protocol.RcColumnLayout
import ee.schimke.composeai.rcplayer.protocol.RcDocument
import ee.schimke.composeai.rcplayer.protocol.RcDocumentCodec
import ee.schimke.composeai.rcplayer.protocol.RcFloatWord
import ee.schimke.composeai.rcplayer.protocol.RcHeader
import ee.schimke.composeai.rcplayer.protocol.RcNoArg
import ee.schimke.composeai.rcplayer.protocol.RcOpcodes
import ee.schimke.composeai.rcplayer.protocol.RcOperation
import ee.schimke.composeai.rcplayer.protocol.RcRemark
import ee.schimke.composeai.rcplayer.protocol.RcTextData
import ee.schimke.composeai.rcplayer.protocol.RcVersion
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The cases of docs/design/RC_STREAM_SPEC.md that another platform replays
 * (docs/design/rc-stream-cases.json), written from this implementation and checked to be what it
 * still does. After a deliberate change, write them again with `RC_STREAM_CASES=write` in the
 * environment and review the difference: it is a change to the spec.
 */
val RcStreamSpecCasesTest by testSuite {
  if (System.getenv("RC_STREAM_CASES") == "write") {
    test("write the cases again") { SpecCases.file.writeText(SpecCases.json()) }
  } else {
    for ((section, cases) in SpecCases.sections) for (case in cases) test(
      "$section: ${case.name}",
    ) {
      val text = case.text()
      val committed = SpecCases.committed
      val start = committed.indexOf(text.lineSequence().first().substringBefore(", \"rules\""))
      assertTrue(start >= 0, "docs/design/rc-stream-cases.json does not have this case")
      assertEquals(text, committed.drop(start).take(text.length))
    }
    test("the file has these cases and no others, and the same documents") {
      assertEquals(SpecCases.committed, SpecCases.json())
    }
  }
  test("every rule a case names is in the spec, and every rule is in a case or says why not") {
    val spec = File(SpecCases.file.parentFile, "RC_STREAM_SPEC.md").readText()
    val rules = Regex("""(?m)^- \*\*([A-Z]\d+)\*\*((?:.*\n)(?: .*\n)*)""").findAll(spec).toList()
    val named = SpecCases.rules()
    assertEquals(emptySet(), named - rules.map { it.groupValues[1] }.toSet(), "not in the spec")
    val uncovered = rules.filter {
      it.groupValues[1] !in named && "*(no case)*" !in it.groupValues[2]
    }
    assertTrue(uncovered.isEmpty(), "no case for ${uncovered.map { it.groupValues[1] }}")
  }
}

/** Written by hand: this module has no JSON library, and the file is a list of short lines. */
private object SpecCases {
  val file: File by lazy {
    generateSequence(File("").absoluteFile) { it.parentFile }
      .map { File(it, "docs/design/rc-stream-cases.json") }
      .first { it.parentFile.isDirectory }
  }

  /**
   * [text] runs the case. It is not run while tests are discovered, where a failure hides them all.
   */
  class Case(val name: String, val rules: List<String>, val text: () -> String)

  val committed: String by lazy { file.readText() }

  val sections: Map<String, List<Case>> by lazy {
    linkedMapOf(
      "changesets" to changesets(),
      "player" to players(),
      "creator" to creators(),
      "recordings" to recordings(),
    )
  }

  private const val STREAM = 0x0102030405060708L

  private val documents: Map<String, RcWireIndex> by lazy {
    linkedMapOf(
        "clock-1" to listOf(RcTextData(42, "10:41"), RcRemark("end")),
        "clock-2" to listOf(RcTextData(42, "10:42"), RcRemark("end")),
        "clock-3" to listOf(RcTextData(42, "10:43"), RcRemark("end")),
        "note" to listOf(RcTextData(42, "noon"), RcRemark("end")),
        "list-ab" to column(60, text(50, "a"), text(51, "b")),
        "list-ba" to column(60, text(51, "b"), text(50, "a")),
        "list-aXb" to column(60, text(50, "a"), text(52, "X"), text(51, "b")),
        "list-b" to column(60, text(51, "b")),
        "list-ab-end" to
          listOf(RcColumnLayout(60, -1, 3, 1, RcFloatWord.literal(0f))) +
            column(60, text(50, "a"), text(51, "b")).drop(1),
        "nested" to column(60, text(50, "a"), *column(61, text(51, "b")).toTypedArray()),
        "moved-ids" to listOf(RcTextData(42, "Row"), RcTextData(43, "10:42"), RcRemark("end")),
      )
      .mapValues { (_, operations) ->
        RcWireIndex.of(RcDocumentCodec.encode(RcDocument(RcHeader(RcVersion(1, 1, 0)), operations)))
      }
  }

  private fun text(id: Int, value: String): RcOperation = RcTextData(id, value)

  private fun column(id: Int, vararg children: RcOperation): List<RcOperation> =
    listOf(RcColumnLayout(id, -1, 1, 1, RcFloatWord.literal(0f))) +
      children +
      RcNoArg(RcOpcodes.CONTAINER_END)

  private fun doc(name: String) = documents.getValue(name)

  private fun nameOf(version: RcWireIndex?): String? = version?.let { v ->
    documents.entries.first { it.value.bytes.contentEquals(v.bytes) }.key
  }

  private fun nameOf(hash: Long): String =
    if (hash == 0L) "nothing" else documents.entries.first { it.value.contentHash64 == hash }.key

  fun rules(): Set<String> = sections.values.flatten().flatMap { it.rules }.toSet()

  fun json(): String = buildString {
    appendLine("{")
    appendLine("""  "format": "rc-stream-cases/1",""")
    appendLine("""  "stream": "${hex(STREAM)}",""")
    appendLine("""  "documents": {""")
    appendLine(
      documents.entries.joinToString(",\n") { (name, d) ->
        val spans = (0 until d.operationCount).joinToString { (d.end(it) - d.start(it)).toString() }
        """    "$name": {"version": "${hex(d.contentHash64)}", "operations": [$spans], """ +
          """"bytes": "${hex(d.bytes)}"}"""
      },
    )
    appendLine("  },")
    val last = sections.keys.last()
    for ((name, cases) in sections) {
      appendLine("""  "$name": [""")
      appendLine(cases.joinToString(",\n") { it.text() })
      appendLine(if (name == last) "  ]" else "  ],")
    }
    appendLine("}")
  }

  /** The case [name], written with what [rest] says follows its rules. */
  private fun case(name: String, rules: Array<out String>, rest: () -> String) =
    Case(name, rules.toList()) {
      val names = rules.joinToString { "\"$it\"" }
      """    {"name": "$name", "rules": [$names], ${rest()}"""
    }

  // Changesets.

  private fun changesets(): List<Case> {
    fun makes(
      name: String,
      from: String,
      to: String,
      remap: Boolean,
      vararg rules: String,
      changeset: () -> ByteArray = { RcChangeset.derive(doc(from), doc(to), remap) },
    ) =
      case(name, rules) {
        val edit = changeset()
        val table = RcSlotTable.of(doc(from))
        val result = table.apply(edit)
        check(table.bytes().contentEquals(doc(to).bytes)) { "$name does not make $to" }
        val groups = result.changedGroups.joinToString { "${rcComponentIdOfKey(it)}" }
        """"from": "$from", "to": "$to", """ +
          """"changeset": "${hex(edit)}",""" +
          "\n     " +
          """"says": ${says(edit)},""" +
          "\n     " +
          """"changed": {"top": ${result.topLevelChanged}, "components": [$groups]}}"""
      }
    fun refuses(
      name: String,
      from: String,
      changeset: () -> ByteArray,
      vararg rules: String,
    ) =
      case(name, rules) {
        val edit = changeset()
        val refused = runCatching { RcSlotTable.of(doc(from)).apply(edit) }.isFailure
        check(refused) { "$name is not refused" }
        """"from": "$from", "to": null, "changeset": "${hex(edit)}"}"""
      }
    val edit by lazy { RcChangeset.derive(doc("clock-1"), doc("clock-2")) }
    return listOf(
      makes("nothing changes", "clock-1", "clock-1", true, "C1", "C3"),
      makes("a text is patched", "clock-1", "clock-2", true, "C1", "C3", "C9"),
      makes(
        "a text is replaced whole",
        "clock-1",
        "clock-2",
        true,
        "C8",
        // The derived header, past the header operation, then UPDATE with the whole next text.
        changeset = {
          edit.copyOf(9) +
            ((14 shl 3) or 6).toByte() +
            doc("clock-2").run {
              bytes.copyOfRange(start(1), end(1))
            }
        },
      ),
      makes("a group is changed and keeps its rows", "list-ab", "list-ab-end", true, "C8", "C10"),
      makes("a row is inserted in a group", "list-ab", "list-aXb", true, "C4", "C7", "C10"),
      makes("a row is removed from a group", "list-ab", "list-b", true, "C4", "C5", "C10"),
      makes("a row is moved in a group", "list-ab", "list-ba", true, "C6", "C10"),
      makes("a row becomes a group of its own", "list-ab", "nested", true, "C4", "C7", "C10"),
      makes("every id moves, by a remap", "clock-2", "moved-ids", true, "C2", "C7"),
      makes("every id moves, for a player without REMAP", "clock-2", "moved-ids", false, "C2"),
      refuses("it is for another version", "note", { edit }, "C11"),
      refuses("it is cut short", "clock-1", { edit.copyOf(edit.size - 1) }, "C12"),
      refuses(
        "its first byte is not the tag",
        "clock-1",
        { edit.copyOf().also { it[0] = 3 } },
        "C1",
      ),
      refuses("it is for another number of operations", "list-ab", { edit }, "C1"),
      refuses(
        "it skips past the end",
        "clock-1",
        { edit.copyOf(edit.size + 1).also { it[edit.size] = (9 shl 3).toByte() } },
        "C3",
        "C12",
      ),
      refuses(
        "it patches with more than is there",
        "clock-1",
        { edit.copyOf().also { it[10] = 15 } },
        "C9",
      ),
      refuses(
        "it ends inside a group",
        "list-ab",
        { RcChangeset.derive(doc("list-ab"), doc("list-ba")).let { it.copyOf(it.size - 1) } },
        "C4",
      ),
    )
  }

  private fun says(changeset: ByteArray): String =
    RcChangeset.describe(changeset).trim().lines().joinToString(prefix = "[", postfix = "]") {
      "\"${it.trim().replace("\\", "\\\\").replace("\"", "\\\"")}\""
    }

  // The player's end.

  private class Player(oneWay: Boolean = false) {
    val receiver = RcStreamReceiver()
    val steps = ArrayList<String>()

    init {
      take(Start(STREAM, oneWay))
    }

    fun take(message: Downstream): Player {
      val update = receiver.receive(message)
      step(
        """"take": "${hex(message.encode())}", "is": "${say(message)}"""",
        update.upstream + listOfNotNull(receiver.ack(update)),
      )
      return this
    }

    fun forget(): Player {
      step("\"forget\": true", receiver.forget())
      return this
    }

    private fun step(what: String, sends: List<Upstream>) {
      val said = sends.joinToString { "\"${say(it)}\"" }
      val bytes = sends.joinToString { "\"${hex(it.encode())}\"" }
      val shows = nameOf(receiver.current)?.let { "\"$it\"" }
      steps += """      {$what, "sends": [$bytes], "sent": [$said], "shows": $shows}"""
    }
  }

  private fun whole(seq: Long, name: String) =
    Document(seq, doc(name).contentHash64, doc(name).bytes)

  private fun edit(seq: Long, from: String, to: String) =
    Changeset(
      seq,
      doc(from).contentHash64,
      doc(to).contentHash64,
      RcChangeset.derive(doc(from), doc(to)),
    )

  private fun damaged(message: Changeset) =
    Changeset(
      message.seq,
      message.from,
      message.to,
      message.changeset.copyOf(message.changeset.size - 1),
    )

  private fun damaged(message: Document) =
    Document(message.seq, message.to, message.bytes.copyOf(message.bytes.size - 1))

  private fun players(): List<Case> {
    fun case(name: String, player: () -> Player, vararg rules: String) =
      case(name, rules) {
        """"steps": [""" + "\n${player().steps.joinToString(",\n")}\n    ]}"
      }
    return listOf(
      case(
        "a document, then an edit",
        { Player().take(whole(1, "clock-1")).take(edit(2, "clock-1", "clock-2")) },
        "M1",
        "V1",
        "P1",
        "P3",
        "P4",
        "P9",
      ),
      case(
        "a message that comes twice is ignored",
        {
          Player()
            .take(whole(1, "clock-1"))
            .take(edit(2, "clock-1", "clock-2"))
            .take(edit(2, "clock-1", "clock-2"))
            .take(whole(1, "clock-1"))
        },
        "P2",
      ),
      case(
        "a gap in seq is no miss when from is what is held",
        { Player().take(whole(1, "clock-1")).take(edit(5, "clock-1", "clock-2")) },
        "P4",
      ),
      case(
        "a miss is asked about once",
        {
          Player()
            .take(whole(1, "clock-1"))
            .take(edit(3, "clock-2", "clock-3"))
            .take(edit(4, "clock-3", "clock-1"))
            .take(edit(5, "clock-1", "clock-3"))
        },
        "P5",
        "P7",
      ),
      case(
        "a changeset that does not apply asks for a whole document",
        {
          Player()
            .take(whole(1, "clock-1"))
            .take(damaged(edit(2, "clock-1", "clock-2")))
            .take(whole(3, "clock-2"))
        },
        "P6",
      ),
      case(
        "a recovery that does not apply either asks again, for a whole document",
        {
          Player()
            .take(whole(1, "clock-1"))
            .take(edit(3, "clock-2", "clock-3"))
            .take(damaged(edit(4, "clock-1", "clock-3")))
            .take(damaged(edit(5, "clock-1", "clock-3")))
        },
        "P6",
        "P7",
      ),
      case(
        "a version refused twice is asked about again once the creator moves on",
        {
          Player()
            .take(whole(1, "clock-1"))
            .take(damaged(whole(2, "clock-2")))
            .take(damaged(whole(3, "clock-2")))
            .take(edit(4, "clock-2", "clock-3"))
            .take(whole(5, "clock-3"))
        },
        "P6",
        "P8",
      ),
      case(
        "a player that lost what it held says so",
        { Player().take(whole(1, "clock-1")).forget().take(whole(2, "clock-1")) },
        "P10",
      ),
      case(
        "the same stream again is picked up from what is held",
        {
          Player().take(whole(1, "clock-1")).take(Start(STREAM)).take(edit(1, "clock-1", "clock-2"))
        },
        "P1",
      ),
      case(
        "another stream starts from nothing, and the old document stays until it is replaced",
        {
          Player()
            .take(whole(1, "clock-1"))
            .take(Start(STREAM + 1))
            .take(edit(1, "clock-1", "clock-2"))
            .take(whole(2, "clock-2"))
        },
        "P1",
        "P5",
      ),
      case(
        "nothing after the end is applied, and the stream is not resumed",
        {
          Player()
            .take(whole(1, "clock-1"))
            .take(End())
            .take(edit(2, "clock-1", "clock-2"))
            .take(Start(STREAM))
        },
        "P11",
      ),
      case(
        "a one way player sends nothing and waits for a whole document",
        {
          Player(oneWay = true)
            .take(whole(1, "clock-1"))
            .take(edit(3, "clock-2", "clock-3"))
            .take(whole(4, "clock-3"))
        },
        "P12",
      ),
    )
  }

  // The creator's end.

  private class Creator(options: RcStreamOptions = RcStreamOptions(), oneWay: Boolean = false) {
    private val source = RcStreamSource(options, STREAM)
    private val sender = source.connect(oneWay)
    val steps = ArrayList<String>()

    fun start(): Creator = step("\"start\": true", sender.start())

    fun publish(name: String): Creator =
      step("\"publish\": \"$name\"", source.publish(doc(name))[sender].orEmpty())

    fun take(message: Upstream): Creator =
      step(
        """"take": "${hex(message.encode())}", "is": "${say(message)}"""",
        sender.onUpstream(message),
      )

    fun close(reason: Int): Creator =
      step("\"close\": $reason", source.close(reason)[sender].orEmpty())

    fun forgetHistory(): Creator {
      source.forgetHistory()
      return step("\"forgetHistory\": true", emptyList())
    }

    private fun step(what: String, sends: List<Downstream>): Creator {
      steps += "      {$what, \"sent\": [${sends.joinToString { "\"${say(it)}\"" }}]}"
      return this
    }
  }

  private fun hello(held: String? = null) = Hello(STREAM, held?.let(::hash) ?: 0)

  private fun hash(name: String) = doc(name).contentHash64

  private fun creators(): List<Case> {
    fun case(name: String, options: String, creator: () -> Creator, vararg rules: String) =
      case(name, rules) {
        """"options": {$options}, "steps": [""" + "\n${creator().steps.joinToString(",\n")}\n    ]}"
      }
    val two = "\"maxInFlight\": 2"
    return listOf(
      case(
        "a player joins, and then gets edits",
        two,
        {
          Creator()
            .publish("clock-1")
            .start()
            .take(hello())
            .take(Ack(1, hash("clock-1")))
            .publish("clock-2")
        },
        "S1",
        "S2",
        "S3",
      ),
      case(
        "a slow player skips the versions between",
        two,
        {
          Creator()
            .publish("clock-1")
            .start()
            .take(hello())
            .publish("clock-2")
            .publish("clock-3")
            .publish("list-ab")
            .publish("clock-1")
            .take(Ack(1, hash("clock-1")))
            .take(Ack(2, hash("clock-2")))
        },
        "S4",
      ),
      case(
        "a player comes back with a version still kept",
        two,
        {
          Creator()
            .publish("clock-1")
            .publish("clock-2")
            .publish("clock-3")
            .start()
            .take(hello("clock-1"))
        },
        "S5",
      ),
      case(
        "a player comes back with a version no longer kept",
        two,
        {
          Creator()
            .publish("clock-1")
            .publish("clock-2")
            .forgetHistory()
            .start()
            .take(hello("clock-1"))
        },
        "S5",
      ),
      case(
        "a changeset that failed is answered with a whole document",
        two,
        {
          Creator()
            .publish("clock-1")
            .start()
            .take(hello())
            .take(Ack(1, hash("clock-1")))
            .publish("clock-2")
            .take(Resync(hash("clock-1"), RcStreamMessage.RESYNC_REPLAY_FAILED))
            .publish("clock-3")
        },
        "S6",
        "S7",
      ),
      case(
        "a miss is answered from what the player holds",
        two,
        {
          Creator()
            .publish("clock-1")
            .start()
            .take(hello())
            .publish("clock-2")
            .take(Resync(hash("clock-1"), RcStreamMessage.RESYNC_UNKNOWN_FROM))
        },
        "S6",
      ),
      case(
        "a resync that crossed the last message does not outlive its ack",
        two,
        {
          Creator()
            .publish("clock-1")
            .start()
            .take(hello())
            .take(Ack(1, hash("clock-1")))
            .publish("clock-2")
            .take(Resync(0, RcStreamMessage.RESYNC_LOST_STATE))
            .take(Ack(3, hash("clock-2")))
            .publish("clock-3")
        },
        "S8",
      ),
      case(
        "a finished stream ends on the final version",
        two,
        {
          Creator()
            .publish("clock-1")
            .start()
            .take(hello())
            .publish("clock-2")
            .close(RcStreamMessage.END_DONE)
        },
        "S9",
      ),
      case(
        "a stream that failed ends where the player is",
        two,
        { Creator().publish("clock-1").start().take(hello()).close(RcStreamMessage.END_ERROR) },
        "S9",
      ),
      case(
        "one way, a whole document comes at least every keyframeEvery versions",
        "\"oneWay\": true, \"keyframeEvery\": 3",
        {
          Creator(RcStreamOptions(keyframeEvery = 3), oneWay = true)
            .publish("clock-1")
            .start()
            .publish("clock-2")
            .publish("clock-3")
            .publish("clock-1")
            .publish("clock-2")
        },
        "S10",
      ),
    )
  }

  // Recordings.

  private fun recordings(): List<Case> {
    val one by lazy {
      record {
        val clock = track(0)
        clock.version(0, doc("clock-1").bytes)
        val dialog = track(1_000)
        dialog.version(1_000, doc("list-ab").bytes)
        clock.version(2_000, doc("clock-2").bytes)
        dialog.end(3_000)
        clock.version(4_000, doc("clock-3").bytes)
        finish(5_000)
      }
    }
    val other by lazy {
      record {
        track(0).version(0, doc("list-b").bytes)
        finish(1_000)
      }
    }
    fun case(
      name: String,
      edit: () -> String,
      edited: () -> ByteArray,
      vararg rules: String,
    ) =
      case(name, rules) {
        val result = RcStreamRecording.read(edited())
        val shows =
          (0..result.durationMicros step 500).joinToString(",\n       ") { at ->
            val names =
              result.versionsAt(at).joinToString { "\"${nameOf(RcWireIndex.of(it.second))}\"" }
            "[$at, [$names]]"
          }
        """"edit": ${edit()}, """ +
          """"duration": ${result.durationMicros}, "shows": [""" +
          "\n       $shows]}"
      }
    val source by lazy { RcStreamRecording.read(one) }
    return listOf(
      case("the recording the edits below start from", arrayOf("R1")) {
        """"bytes": "${hex(one)}"}"""
      },
      case("unedited", { "null" }, { one }, "R1", "R2"),
      case(
        "trimmed to a window",
        { """{"trim": [1500, 3500]}""" },
        { source.edit { trim(1_500, 3_500) } },
        "R3",
      ),
      case(
        "trimmed where a document ends",
        { """{"trim": [0, 3000]}""" },
        { source.edit { trim(0, 3_000) } },
        "R3",
        "R4",
      ),
      case(
        "slowed to half its speed for a while",
        { """{"speed": [1000, 3000, 0.5]}""" },
        { source.edit { speed(1_000, 3_000, 0.5) } },
        "R5",
      ),
      case(
        "with its waits cut to half a millisecond",
        { """{"squeezeIdle": 500}""" },
        { source.edit { squeezeIdle(500) } },
        "R6",
      ),
      case(
        "joined to another after a gap",
        { """{"concat": ["${hex(other)}"], "gap": 1000}""" },
        {
          RcStreamRecording.concat(listOf(source, RcStreamRecording.read(other)), gapMicros = 1_000)
        },
        "R7",
      ),
    )
  }

  /** A recorder names its streams at random: this numbers them, so the file is always the same. */
  private fun record(block: RcStreamRecorder.() -> Unit): ByteArray {
    val chunks = ArrayList<ByteArray>()
    RcStreamRecorder(sink = { chunks += it }).block()
    var streams = 0L
    return hex(chunks.fold(ByteArray(0), ByteArray::plus))
      .replace(Regex("(?<=0b0101)[0-9a-f]{16}(?=01)")) { hex(STREAM + streams++) }
      .hexToByteArray()
  }

  // Words.

  private fun say(message: RcStreamMessage): String =
    when (message) {
      is Start -> "Start stream ${hex(message.stream)}${if (message.oneWay) ", one way" else ""}"
      is Document -> "Document ${message.seq}: ${nameOf(message.to)}"
      is Changeset -> "Changeset ${message.seq}: ${nameOf(message.from)} to ${nameOf(message.to)}"
      is End -> "End ${message.reason}"
      is Hello -> "Hello stream ${hex(message.stream)}, holding ${nameOf(message.held)}"
      is Ack -> "Ack ${message.seq}: ${nameOf(message.version)}"
      is Resync -> "Resync ${message.reason}, holding ${nameOf(message.held)}"
      else -> error("No case has a $message")
    }

  private fun hex(value: Long) = value.toULong().toString(16).padStart(16, '0')

  private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
}
