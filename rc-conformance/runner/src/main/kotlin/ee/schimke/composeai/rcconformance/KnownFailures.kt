package ee.schimke.composeai.rcconformance

import ee.schimke.composeai.rcconformance.runner.GoldResult

/**
 * The checks a player is known to fail.
 *
 * This is what turns a score into a gate. A player fails some checks for years (gaps, accepted
 * platform differences, golds it disputes), so a suite that is red on any failure is always red.
 * With a record only a change is red: a new failure, or a recorded check that passes, which must be
 * taken off the record so it can't quietly come back.
 *
 * It is kept outside the corpus, which stays byte for byte what upstream published. The file names
 * a gold, with an optional reason, then its failing checks by
 * [checkId][ee.schimke.composeai.rcconformance.corpus.Check.id]:
 * ```
 * expr_integer_bitwise_ops  # pushback §4
 *   initial float 101
 *   initial float 102
 * ```
 */
public class KnownFailures(public val golds: Map<String, Entry>) {
  public data class Entry(public val checks: Set<String>, public val reason: String? = null)

  public operator fun contains(check: Pair<String, String>): Boolean =
    check.second in golds[check.first]?.checks.orEmpty()

  public fun reason(gold: String): String? = golds[gold]?.reason

  /**
   * This record brought up to date with [results]: reasons are kept, and so are golds that didn't
   * run, unless they are no longer among [names].
   */
  public fun updated(results: List<GoldResult>, names: Set<String>): KnownFailures {
    val ran = results.associateBy { it.gold.name }
    val kept = golds.filterKeys { it !in ran && it in names }
    val failing =
      ran
        .mapValues { (name, result) -> Entry(result.failedChecks(), reason(name)) }
        .filterValues { it.checks.isNotEmpty() }
    return KnownFailures(kept + failing)
  }

  public fun render(): String = buildString {
    for ((name, entry) in golds.toSortedMap()) {
      appendLine(name + entry.reason?.let { "  # $it" }.orEmpty())
      entry.checks.sortedWith(NaturalOrder).forEach { appendLine("  $it") }
    }
  }

  public companion object {
    public val None: KnownFailures = KnownFailures(emptyMap())

    /** The check every gold has besides upstream's: the document loads and its timeline runs. */
    public const val PLAYS: String = "plays"

    public fun parse(text: String): KnownFailures {
      val golds = linkedMapOf<String, Entry>()
      var current: String? = null
      text.lines().forEachIndexed { index, line ->
        when {
          line.isBlank() || line.startsWith("#") -> Unit
          line.first().isWhitespace() -> {
            val gold =
              requireNotNull(current) { "line ${index + 1}: a check without a gold: $line" }
            golds[gold] = golds.getValue(gold).let { it.copy(checks = it.checks + line.trim()) }
          }
          else -> {
            val name = line.substringBefore('#').trim()
            require(name !in golds) { "line ${index + 1}: $name is recorded twice" }
            val reason = line.substringAfter('#', "").trim().takeIf(String::isNotEmpty)
            golds[name] = Entry(emptySet(), reason)
            current = name
          }
        }
      }
      return KnownFailures(golds)
    }

    // `frame_60` before `frame_120`, so a diff of the file reads in timeline order.
    private val NaturalOrder =
      compareBy<String> { id -> Regex("\\d+").replace(id) { it.value.padStart(12, '0') } }
  }
}
