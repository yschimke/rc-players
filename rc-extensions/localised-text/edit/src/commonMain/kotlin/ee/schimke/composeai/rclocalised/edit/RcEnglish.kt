package ee.schimke.composeai.rclocalised.edit

import ee.schimke.composeai.rclocalised.ExperimentalRcLocalisedText
import ee.schimke.composeai.rclocalised.RcNumberFormat
import ee.schimke.composeai.rclocalised.RcTextWidth
import ee.schimke.composeai.rclocalised.RcTimeFields
import ee.schimke.composeai.rclocalised.RcTimePattern
import ee.schimke.composeai.rclocalised.RcTimeUnit
import ee.schimke.composeai.rclocalised.RcUnits
import kotlin.math.abs
import kotlin.math.floor

/**
 * American English as CLDR has it, on every platform, with the 12-hour clock or the 24-hour one. A
 * test on the JVM holds it to ICU's.
 */
@ExperimentalRcLocalisedText
public open class RcEnglish(private val hour24: Boolean = false) : RcLanguage {
  /** With the 12-hour clock. */
  public companion object : RcEnglish()

  override val digits: String
    get() = "0123456789"

  override fun pattern(fields: RcTimeFields): RcTimePattern {
    val symbols = RcTimeFields.split(fields.skeleton).associateBy { it[0] }
    val date = datePattern(symbols)
    val time = timePattern(symbols)
    val hour = symbols['j']
    val separator =
      when {
        date.isEmpty() || time.isEmpty() -> ""
        hour != null && symbols['M']?.length == 4 -> " 'at' "
        // `Mon 2:05 PM`, but `20 Mon, 2:05 PM`.
        hour != null && symbols.keys.none { it in "GyMd" } -> " "
        else -> ", "
      }
    return RcTimePattern(date + separator + time)
  }

  override fun range(
    fields: RcTimeFields,
    span: RcRangeSpan,
  ): Pair<RcTimePattern, RcTimePattern?> {
    val symbols = RcTimeFields.split(fields.skeleton).associateBy { it[0] }
    val date = symbols.filterKeys { it in "GyMEd" }
    val time = symbols.filterKeys { it !in "GyMEd" }.values.joinToString("")
    fun ends(start: String, end: String) =
      RcTimePattern("$start\u2009–\u2009") to RcTimePattern(end)
    // Which days and which years they are, when they aren't the same and nothing else says so.
    val missing =
      when {
        date.isEmpty() && span > RcRangeSpan.Day -> RcTimeFields.NumericDate
        'M' in date && span == RcRangeSpan.Apart -> RcTimeFields("y")
        else -> null
      }
    val all = missing?.plus(fields) ?: fields
    val full = pattern(all).pattern
    if (time.isNotEmpty()) {
      if (span > RcRangeSpan.Day) return ends(full, full)
      val clock = pattern(RcTimeFields(time)).pattern
      val isOnce = span == RcRangeSpan.Half && 's' !in symbols
      val start = if (isOnce) full.replace("\u202Fa", "") else full
      return ends(start, clock)
    }
    val isSame =
      when (span) {
        RcRangeSpan.Apart -> false
        RcRangeSpan.Year -> date.keys.none { it in "MEd" }
        else -> date.keys.none { it in "Ed" }
      }
    if (isSame) return RcTimePattern(full) to null
    val isText = (date['M']?.length ?: 0) > 2
    if (span == RcRangeSpan.Apart)
      return ends(pattern(RcTimeFields(all.skeleton.trimStart('G'))).pattern, full)
    if (!isText) return ends(full, full)
    val withoutYear = pattern(RcTimeFields(fields.skeleton.trimStart('G', 'y'))).pattern
    if (span == RcRangeSpan.Year || 'E' in date) return ends(withoutYear, full)
    return ends(withoutYear, full.substringAfter(' '))
  }

  private fun datePattern(symbols: Map<Char, String>): String {
    val month = symbols['M']
    val day = symbols['d']
    val era = if ('G' in symbols) " G" else ""
    val year = symbols['y']?.plus(era)
    val weekday = symbols['E']
    val rest =
      if (month != null && month.length <= 2) listOfNotNull(month, day, year).joinToString("/")
      else {
        val monthDay = listOfNotNull(month, day).joinToString(" ")
        listOf(monthDay, year.orEmpty())
          .filter { it.isNotEmpty() }
          .joinToString(if (day != null) ", " else " ")
      }
    return when {
      weekday == null -> rest
      rest.isEmpty() -> weekday
      rest == day || day == null -> "$rest $weekday"
      else -> "$weekday, $rest"
    }
  }

  private fun timePattern(symbols: Map<Char, String>): String {
    val zone = symbols.entries.firstOrNull { it.key in "zOv" }?.value
    val hour = symbols['j'] ?: return zone.orEmpty()
    val decimals = symbols['S']?.let { ".$it" }.orEmpty()
    val rest =
      listOfNotNull("mm".takeIf { 'm' in symbols }, ("ss$decimals").takeIf { 's' in symbols })
    val letter = if (hour24) "H" else "h"
    val hours = if (hour24) "HH" else letter.repeat(hour.length)
    val clock = (listOf(hours) + rest).joinToString(":") + if (hour24) "" else "\u202Fa"
    return listOfNotNull(clock, zone).joinToString(" ")
  }

  override fun names(symbol: Char, length: Int): List<String> {
    val names =
      when (symbol) {
        'G' ->
          return if (length == 4) listOf("Before Christ", "Anno Domini") else listOf("BC", "AD")
        'a' -> return listOf("AM", "PM")
        'M',
        'L' -> MONTHS
        else -> DAYS
      }
    return when (length) {
      4 -> names
      5 -> names.map { it.take(1) }
      else -> names.map { it.take(3) }
    }
  }

  override fun relativeTime(amount: Long, unit: RcTimeUnit, width: RcTextWidth): String {
    if (amount == 0L) return "now"
    val many = abs(amount)
    val name = unit.name.lowercase()
    val words =
      when (width) {
        RcTextWidth.Long -> " " + plural(many, name)
        RcTextWidth.Short ->
          " " + if (unit == RcTimeUnit.Day) plural(many, name) else SHORT.getValue(unit) + "."
        RcTextWidth.Narrow -> if (unit == RcTimeUnit.Month) "mo" else name.take(1)
      }
    val text = grouped(many) + words
    return if (amount < 0) "$text ago" else "in $text"
  }

  override fun duration(parts: List<Pair<Long, RcTimeUnit>>, width: RcTextWidth): String =
    parts.joinToString(if (width == RcTextWidth.Narrow) " " else ", ") { (amount, unit) ->
      val name = unit.name.lowercase()
      grouped(amount) +
        when (width) {
          RcTextWidth.Long -> " " + plural(amount, name)
          RcTextWidth.Short ->
            " " + if (unit == RcTimeUnit.Day) plural(amount, name) else SHORT.getValue(unit)
          RcTextWidth.Narrow -> name.take(1)
        }
    }

  private fun plural(amount: Long, name: String) = if (amount == 1L) name else name + "s"

  private fun grouped(value: Long) =
    number(value.toDouble(), RcNumberFormat(), null, RcTextWidth.Short)

  override fun number(
    value: Double,
    format: RcNumberFormat,
    unit: String?,
    width: RcTextWidth,
  ): String {
    val number = digits(value, format)
    if (unit == null) return number
    val symbol = RcUnits.SYMBOLS.getValue(unit)
    return when {
      unit == RcUnits.PERCENT -> "$number%"
      width == RcTextWidth.Long -> "$number ${if (isOne(number)) singular(unit) else plural(unit)}"
      width == RcTextWidth.Narrow -> number + NARROW.getOrElse(unit) { symbol }
      unit == "celsius" || unit == "fahrenheit" -> number + symbol
      unit == "degree" -> "$number deg"
      unit == "byte" -> "$number byte"
      else -> "$number $symbol"
    }
  }

  /** Whether [number] counts one thing, whatever its sign and padding: `1.0` doesn't. */
  private fun isOne(number: String) = number.trimStart('-', '0', ',') == "1"

  private fun singular(unit: String) =
    when (unit) {
      "celsius" -> "degree Celsius"
      "fahrenheit" -> "degree Fahrenheit"
      else -> unit.replace('-', ' ')
    }

  private fun plural(unit: String): String =
    when (unit) {
      "celsius" -> "degrees Celsius"
      "fahrenheit" -> "degrees Fahrenheit"
      "inch" -> "inches"
      "foot" -> "feet"
      "lux" -> "lux"
      "kilowatt-hour" -> "kilowatt-hours"
      else -> {
        val words = unit.split('-')
        (listOf(words.first() + "s") + words.drop(1)).joinToString(" ")
      }
    }

  /** [value] rounded to the decimals [format] has, halves to the even digit. */
  private fun digits(value: Double, format: RcNumberFormat): String {
    var power = 1L
    repeat(format.maximumFraction) { power *= 10 }
    val exact = abs(value) * power
    val below = floor(exact)
    val left = exact - below
    val isHalf = abs(left - 0.5) < 1e-6
    val up = if (isHalf) below % 2 == 1.0 else left > 0.5
    val scaled = below.toLong() + if (up) 1 else 0
    val whole = (scaled / power).toString().padStart(format.minimumInteger, '0')
    val fraction =
      (scaled % power)
        .toString()
        .padStart(format.maximumFraction, '0')
        .take(format.maximumFraction)
        .trimEnd('0')
        .padEnd(format.minimumFraction, '0')
    val groups =
      if (!format.grouping.appliesTo(value)) whole
      else whole.reversed().chunked(3).joinToString(",").reversed()
    val sign = if (value < 0) "-" else ""
    return sign + groups + if (fraction.isEmpty()) "" else ".$fraction"
  }
}

private val NARROW = mapOf("fahrenheit" to "°", "inch" to "″", "foot" to "′", "pound" to "#")

private val SHORT =
  mapOf(
    RcTimeUnit.Second to "sec",
    RcTimeUnit.Minute to "min",
    RcTimeUnit.Hour to "hr",
    RcTimeUnit.Week to "wk",
    RcTimeUnit.Month to "mo",
    RcTimeUnit.Year to "yr",
  )

private val MONTHS =
  "January February March April May June July August September October November December".split(' ')

private val DAYS = "Monday Tuesday Wednesday Thursday Friday Saturday Sunday".split(' ')
