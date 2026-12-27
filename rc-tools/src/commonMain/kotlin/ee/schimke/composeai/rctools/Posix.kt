package ee.schimke.composeai.rctools

/**
 * The character that a number after a backslash at [at] in [source] stands for, and where it ends:
 * `\x41`, and in sed `\d065` and `\o101`, or in awk `\101`.
 */
internal fun numbered(source: String, at: Int, awk: Boolean = false): Pair<Char, Int>? {
  val kind = source.getOrNull(at) ?: return null
  val (radix, most) =
    when {
      kind == 'x' -> 16 to 2
      kind == 'd' && !awk -> 10 to 3
      kind == 'o' && !awk -> 8 to 3
      kind in '0'..'7' && awk -> 8 to 3
      else -> return null
    }
  val from = if (kind.isDigit()) at else at + 1
  val digits = source.drop(from).take(most).takeWhile { it.digitToIntOrNull(radix) != null }
  val code = digits.toIntOrNull(radix) ?: return null
  return code.toChar() to from + digits.length
}

/** The patterns sed and awk take, which differ in what a backslash is for. */
internal enum class Syntax {
  /** POSIX basic, with GNU's `\+`, `\?` and `\|`: what sed takes. */
  BASIC,
  /** POSIX extended: what `sed -E` takes. */
  EXTENDED,
  /** Extended, with awk's escapes inside brackets too. */
  AWK,
}

private data class PatternKey(
  val pattern: String,
  val syntax: Syntax,
  val ignoreCase: Boolean,
  val lines: Boolean,
)

private val compiled = HashMap<PatternKey, Regex>()

/**
 * [pattern] as Kotlin's regular expression. With [lines], `^` and `$` match at each line within the
 * text. Of alternatives that match at one place Kotlin takes the first, where POSIX takes the
 * longest.
 */
internal fun posixRegex(
  pattern: String,
  syntax: Syntax,
  ignoreCase: Boolean = false,
  lines: Boolean = false,
): Regex =
  compiled.getOrPut(PatternKey(pattern, syntax, ignoreCase, lines)) {
    regex(PosixPattern(pattern, syntax, lines).translated(), ignoreCase)
  }

private class PosixPattern(
  private val source: String,
  private val syntax: Syntax,
  private val lines: Boolean,
) {
  private val out = StringBuilder()
  private var at = 0
  /** Where the atom a `*` would repeat starts in [out], or -1 where there is none. */
  private var atom = -1
  private var repeated = false
  private val groups = ArrayList<Int>()

  private val basic = syntax == Syntax.BASIC

  fun translated(): String {
    while (at < source.length) {
      val c = source[at++]
      when {
        c == '\\' && number(at) != null -> literal(numberHere())
        c == '\\' -> escape(source.getOrNull(at++) ?: fail("bad pattern $source: it ends in \\"))
        c == '[' -> bracket()
        c == '.' -> atom(if (lines) "[^\\n]" else "[\\s\\S]")
        c == '*' -> if (atom < 0) atom("\\*") else repeat("*")
        c == '^' -> if (!basic || startsHere()) start() else atom("\\^")
        c == '$' -> if (!basic || endsHere()) end() else atom("\\$")
        basic -> literal(c)
        c == '+' || c == '?' -> if (atom < 0) atom("\\$c") else repeat(c.toString())
        c == '(' -> open()
        c == ')' -> if (groups.isEmpty()) atom("\\)") else close()
        c == '|' -> or()
        c == '{' -> interval("}")
        else -> literal(c)
      }
    }
    if (groups.isNotEmpty()) fail("bad pattern $source: a group is not closed")
    return out.toString()
  }

  private fun number(at: Int) = numbered(source, at, awk = syntax == Syntax.AWK)

  private fun numberHere(): Char {
    val (c, end) = number(at)!!
    at = end
    return c
  }

  private fun escape(c: Char) {
    when {
      basic && c == '(' -> open()
      basic && c == ')' -> close()
      basic && c == '{' -> interval("\\}")
      basic && c == '|' -> or()
      basic && (c == '+' || c == '?') -> if (atom < 0) atom("\\$c") else repeat(c.toString())
      syntax != Syntax.AWK && c in '1'..'9' -> atom("(?:\\$c)")
      c == 'n' -> atom("\\n")
      c == 't' -> atom("\\t")
      c == 'r' -> atom("\\r")
      c == 'f' -> atom("\\f")
      c == 'v' -> atom("\\x0B")
      c in "wWsSdD" -> atom("\\$c")
      c == 'b' || c == 'B' || (c == 'y' && syntax == Syntax.AWK) -> {
        out.append(if (c == 'B') "\\B" else "\\b")
        atom = -1
      }
      c == '<' -> place("\\b(?=\\w)")
      c == '>' -> place("\\b(?<=\\w)")
      c == '`' -> place("\\A")
      c == '\'' -> place("\\z")
      else -> literal(c)
    }
  }

  private fun place(text: String) {
    out.append(text)
    atom = -1
  }

  private fun start() = place(if (lines) "(?:\\A|(?<=\\n))" else "\\A")

  private fun end() = place(if (lines) "(?=\\n|\\z)" else "\\z")

  /** Whether a basic pattern's `^`, just read, is where one anchors. */
  private fun startsHere(): Boolean {
    val before = source.substring(0, at - 1)
    return before.isEmpty() || before.endsWith("\\(") || before.endsWith("\\|")
  }

  private fun endsHere(): Boolean =
    at == source.length || source.startsWith("\\)", at) || source.startsWith("\\|", at)

  private fun atom(text: String) {
    atom = out.length
    repeated = false
    out.append(text)
  }

  private fun literal(c: Char) = atom(if (c in "\\^$.|?*+()[]{}") "\\$c" else c.toString())

  /** Repeats the atom; a second `*` or `?` repeats the first, where Kotlin's would change it. */
  private fun repeat(times: String) {
    if (repeated) {
      out.insert(atom, "(?:").append(')')
    }
    out.append(times)
    repeated = true
  }

  private fun open() {
    groups += out.length
    out.append('(')
    atom = -1
  }

  private fun close() {
    val from = groups.removeLastOrNull() ?: fail("bad pattern $source: a group closes unopened")
    out.append(')')
    atom = from
    repeated = false
  }

  private fun or() {
    out.append('|')
    atom = -1
  }

  private fun interval(close: String) {
    val end = source.indexOf(close, at)
    val match = if (end < 0) null else COUNTS.matchEntire(source.substring(at, end))
    if (match == null || atom < 0) {
      if (basic) fail("bad pattern $source: bad \\{")
      return literal('{')
    }
    at = end + close.length
    val (from, comma, to) = match.destructured
    if (from.isEmpty() && to.isEmpty() && comma.isEmpty()) fail("bad pattern $source: bad {}")
    repeat("{${from.ifEmpty { "0" }}$comma$to}")
  }

  private fun bracket() {
    val text = StringBuilder("[")
    if (source.getOrNull(at) == '^') {
      text.append('^')
      at++
    }
    val first = at
    while (true) {
      val c = source.getOrNull(at++) ?: fail("bad pattern $source: [ is not closed")
      when {
        c == ']' && at - 1 > first -> break
        c == '[' && source.getOrNull(at)?.let { it in ":.=" } == true -> {
          val kind = source[at]
          val end = source.indexOf("$kind]", at + 1)
          if (end < 0) fail("bad pattern $source: [$kind is not closed")
          val name = source.substring(at + 1, end)
          at = end + 2
          if (kind == ':') {
            text.append(CLASSES[name] ?: fail("bad pattern $source: no class is called $name"))
          } else name.forEach { text.append(member(it)) }
        }
        c == '\\' && number(at) != null -> text.append(member(numberHere()))
        c == '\\' && at < source.length -> {
          val next = source[at]
          val control = "ntrfv".indexOf(next)
          when {
            control >= 0 -> {
              at++
              text.append(listOf("\\n", "\\t", "\\r", "\\f", "\\x0B")[control])
            }
            syntax == Syntax.AWK -> {
              at++
              text.append(member(next))
            }
            else -> text.append("\\\\")
          }
        }
        // A range's dash, rather than one that is first or last and so itself.
        c == '-' && at - 1 > first && source.getOrNull(at) != ']' -> text.append('-')
        else -> text.append(member(c))
      }
    }
    atom(text.append(']').toString())
  }

  private fun member(c: Char): String = if (c in "\\[]^-&") "\\$c" else c.toString()

  private companion object {
    val COUNTS = Regex("""(\d*)(,?)(\d*)""")
    const val PUNCT = "!-/:-@\\[-`{-~"
    val CLASSES =
      mapOf(
        "alpha" to "\\p{L}",
        "digit" to "0-9",
        "alnum" to "\\p{L}\\p{N}",
        "upper" to "\\p{Lu}",
        "lower" to "\\p{Ll}",
        "space" to "\\s",
        "blank" to " \\t",
        "punct" to PUNCT,
        "print" to "\\x20-\\x7E\\u00A0-\\uFFFF",
        "graph" to "\\x21-\\x7E\\u00A1-\\uFFFF",
        "cntrl" to "\\x00-\\x1F\\x7F",
        "xdigit" to "0-9A-Fa-f",
      )
  }
}

/** Where a group's text is: common Kotlin knows only what it is. */
internal expect val MatchGroup.start: Int

/** Every match in [text], leaving out an empty one right after another, as sed and awk do. */
internal fun Regex.matchesIn(text: String): Sequence<MatchResult> = sequence {
  var end = -1
  for (match in findAll(text)) {
    if (match.value.isEmpty() && match.range.first == end) continue
    end = match.range.last + 1
    yield(match)
  }
}

/** [text] with each match from the [from]th on, or only that one, replaced by [with]. */
internal inline fun Regex.replaced(
  text: String,
  from: Int,
  all: Boolean,
  with: (MatchResult) -> String,
): Pair<String, Int> {
  val out = StringBuilder()
  var end = 0
  var seen = 0
  var count = 0
  for (match in matchesIn(text)) {
    if (++seen < from) continue
    out.append(text, end, match.range.first).append(with(match))
    end = match.range.last + 1
    count++
    if (!all) break
  }
  return if (count == 0) text to 0 else out.append(text, end, text.length).toString() to count
}
